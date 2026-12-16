package com.docintel.document.scheduler

import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.DeletionTaskStatus
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.service.VectorStoreClient
import com.docintel.document.service.StorageService
import com.docintel.document.tenant.TenantContextHolder
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import org.springframework.transaction.support.TransactionTemplate

/**
 * Polls [DeletionTask] outbox records and drives async cleanup of Qdrant vectors and
 * object-store files for documents that have been marked [ProcessingStatus.DELETING].
 *
 * Each task tracks per-store completion flags ([DeletionTask.qdrantDone],
 * [DeletionTask.objectStoreDone]) so partial failures are retried cheaply. Once both
 * stores are clean the document and chunk rows are removed from PG and the task is
 * marked [DeletionTaskStatus.DONE].
 *
 * After [MAX_ATTEMPTS] failures the task is moved to [DeletionTaskStatus.DEAD] and
 * surfaced via the `docintel.deletion_tasks.dead` metric gauge.
 */
@Component
class DeletionTaskWorker(
    private val deletionTaskRepository: DeletionTaskRepository,
    private val documentRepository: DocumentRepository,
    private val chunkRepository: ChunkRepository,
    private val vectorStoreClient: VectorStoreClient,
    private val storageService: StorageService,
    private val meterRegistry: MeterRegistry,
    private val transactions: TransactionTemplate,
    private val clock: Clock,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        const val BATCH_SIZE = 50
        const val MAX_ATTEMPTS = 10

        /** How long a claimed task is kept from other workers; well above one task's timeouts. */
        val LEASE: Duration = Duration.ofMinutes(5)
    }

    @Scheduled(fixedDelay = 30_000L, initialDelay = 15_000L)
    fun process() {
        // Scheduled threads have no HTTP request context, so TenantContextHolder is empty
        // and RLS would hide every cross-tenant row. Elevate to platform_admin for the
        // claim + counting queries; per-task work below sets the real tenant.
        TenantContextHolder.setUserRole("platform_admin")
        try {
            val tasks = claim()
            if (tasks.isEmpty()) return

            logger.debug("DeletionTaskWorker: claimed {} due tasks", tasks.size)
            for (task in tasks) {
                processTask(task)
            }

            meterRegistry.gauge("docintel.deletion_tasks.pending",
                deletionTaskRepository.countByTaskStatus(DeletionTaskStatus.PENDING).toDouble())
            meterRegistry.gauge("docintel.deletion_tasks.dead",
                deletionTaskRepository.countByTaskStatus(DeletionTaskStatus.DEAD).toDouble())
        } finally {
            TenantContextHolder.clear()
        }
    }

    /**
     * Take a batch of due tasks for this worker. `FOR UPDATE SKIP LOCKED` keeps two replicas
     * from claiming the same task at the same moment; the lease written before the commit keeps
     * the second away afterwards, while the remote deletes run with no transaction open. A
     * worker that dies mid-task leaves a lease that runs out after [LEASE].
     */
    private fun claim(): List<DeletionTask> = transactions.execute {
        val now = clock.instant()
        val claimed = deletionTaskRepository.claimDue(now, BATCH_SIZE)
        claimed.forEach { it.claimedUntil = now.plus(LEASE) }
        deletionTaskRepository.saveAll(claimed)
    }!!

    private fun processTask(task: DeletionTask) {
        try {
            TenantContextHolder.setTenantId(task.tenantId)
            TenantContextHolder.setUserRole("platform_admin")

            // Re-read: the task may have been CANCELLED (document re-uploaded — same
            // content hash resurrects the same id) between batch load and now.
            val fresh = deletionTaskRepository.findById(task.id).orElse(null) ?: return
            if (fresh.taskStatus != DeletionTaskStatus.PENDING) {
                logger.debug("Task {} no longer PENDING ({}), skipping", task.id, fresh.taskStatus)
                return
            }

            // Guard: if the document row exists and is NOT in DELETING state, it has been
            // resurrected by a re-upload that raced ahead of cancelPendingForDocument.
            // Executing this task would destroy the live document — cancel it instead.
            val doc = documentRepository.findByIdAndTenantId(task.documentId, task.tenantId)
            if (doc != null && doc.status != com.docintel.document.entity.ProcessingStatus.DELETING) {
                logger.info(
                    "Task {}: document {} resurrected (status={}) — cancelling stale deletion",
                    task.id, task.documentId, doc.status
                )
                fresh.taskStatus = DeletionTaskStatus.CANCELLED
                fresh.claimedUntil = null
                deletionTaskRepository.save(fresh)
                return
            }

            if (!task.qdrantDone) {
                val deleted = runBlocking {
                    vectorStoreClient.deleteDocumentVectors(task.tenantId, task.documentId)
                }
                if (deleted) {
                    task.qdrantDone = true
                } else {
                    logger.warn("Task {}: Qdrant delete returned false for document {} — will retry", task.id, task.documentId)
                }
            }

            if (!task.objectStoreDone) {
                try {
                    storageService.deleteDocumentFiles(task.tenantId, task.filePath)
                    task.objectStoreDone = true
                } catch (e: Exception) {
                    logger.warn("Task {}: object-store delete failed for document {}: {}", task.id, task.documentId, e.message)
                }
            }

            if (task.qdrantDone && task.objectStoreDone) {
                completeTask(task)
            } else {
                recordAttempt(task)
            }
        } catch (e: Exception) {
            logger.error("DeletionTaskWorker: unexpected error for task {}: {}", task.id, e.message, e)
            recordAttempt(task)
        } finally {
            TenantContextHolder.clear()
        }
    }

    /**
     * Both stores are clean: remove chunks + document from PG, mark task DONE.
     * Each repository call has its own [Transactional]; all are idempotent —
     * if the worker crashes after chunk delete the next run safely re-runs the
     * already-no-op delete and proceeds to mark DONE.
     */
    private fun completeTask(task: DeletionTask) {
        // Only a row still DELETING is removed: a re-upload that slipped in after the check in
        // processTask has made it PENDING again, and its row must survive this task.
        val removed = documentRepository.deleteIfDeleting(task.documentId, task.tenantId)
        if (removed == 0 && documentRepository.findByIdAndTenantId(task.documentId, task.tenantId) != null) {
            logger.info("Task {}: document {} was uploaded again while its stores were cleaned; keeping the row", task.id, task.documentId)
            task.taskStatus = DeletionTaskStatus.CANCELLED
            task.claimedUntil = null
            deletionTaskRepository.save(task)
            return
        }
        chunkRepository.deleteByDocumentId(task.documentId)
        task.taskStatus = DeletionTaskStatus.DONE
        task.claimedUntil = null
        deletionTaskRepository.save(task)
        logger.info("DeletionTaskWorker: document {} (tenant={}) fully deleted", task.documentId, task.tenantId)
    }

    private fun recordAttempt(task: DeletionTask) {
        task.attempts++
        task.lastAttemptAt = clock.instant()
        task.claimedUntil = null
        if (task.attempts >= MAX_ATTEMPTS) {
            task.taskStatus = DeletionTaskStatus.DEAD
            logger.error(
                "DeletionTaskWorker: task {} DEAD after {} attempts — document={} tenant={} qdrantDone={} objectStoreDone={}",
                task.id, task.attempts, task.documentId, task.tenantId, task.qdrantDone, task.objectStoreDone
            )
        }
        deletionTaskRepository.save(task)
    }
}
