package com.docintel.document.scheduler

import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.DeletionTaskStatus
import com.docintel.document.entity.ProcessingStatus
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
import java.time.Instant
import java.time.temporal.ChronoUnit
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

        /**
         * How long a task is kept from other workers, counted from the moment its own work
         * starts. Above what one task can take: two object-store calls of up to 5 minutes each
         * and the vector delete. A worker that still overruns loses the task and writes nothing.
         */
        val LEASE: Duration = Duration.ofMinutes(15)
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
        claimed.forEach { it.claimedUntil = leaseFrom(now) }
        deletionTaskRepository.saveAll(claimed)
    }!!

    /** Whole milliseconds: the lease is compared for equality with what the database stored. */
    private fun leaseFrom(now: Instant): Instant = now.plus(LEASE).truncatedTo(ChronoUnit.MILLIS)

    private fun processTask(task: DeletionTask) {
        try {
            TenantContextHolder.setTenantId(task.tenantId)
            TenantContextHolder.setUserRole("platform_admin")

            // The batch was claimed together but is worked through one task at a time: start
            // this task's lease now. Refused when the task was cancelled (the document was
            // uploaded again) or when the batch took so long that another worker has it.
            val lease = leaseFrom(clock.instant())
            if (deletionTaskRepository.renewLease(task.id, task.claimedUntil!!, lease) == 0) {
                logger.debug("Task {} is no longer this worker's to run, skipping", task.id)
                return
            }
            task.claimedUntil = lease

            // Guard: if the document row exists and is NOT in DELETING state, it has been
            // resurrected by a re-upload that raced ahead of cancelPendingForDocument.
            // Executing this task would destroy the live document — cancel it instead.
            val doc = documentRepository.findByIdAndTenantId(task.documentId, task.tenantId)
            if (doc != null && doc.status != ProcessingStatus.DELETING) {
                logger.info(
                    "Task {}: document {} resurrected (status={}) — cancelling stale deletion",
                    task.id, task.documentId, doc.status
                )
                release(task, DeletionTaskStatus.CANCELLED)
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
     * Both stores are clean: remove chunks and document from PG, mark the task DONE. Only a row
     * still DELETING is removed: a re-upload has made it PENDING again, and its row must
     * survive this task.
     *
     * Chunks first, in their own statement. Deleting the document first would hold its row
     * lock while the cascade waits for chunk rows, the reverse of the order an ingestion that
     * is replacing those chunks takes them in.
     */
    private fun completeTask(task: DeletionTask) {
        val current = documentRepository.findByIdAndTenantId(task.documentId, task.tenantId)
        if (current != null && current.status != ProcessingStatus.DELETING) {
            keepReuploaded(task)
            return
        }
        chunkRepository.deleteByDocumentId(task.documentId)
        val removed = documentRepository.deleteIfDeleting(task.documentId, task.tenantId)
        if (removed == 0 && documentRepository.findByIdAndTenantId(task.documentId, task.tenantId) != null) {
            // Uploaded again between the two statements; its chunks are replaced by the
            // ingestion that upload queued.
            keepReuploaded(task)
            return
        }
        if (release(task, DeletionTaskStatus.DONE)) {
            logger.info("DeletionTaskWorker: document {} (tenant={}) fully deleted", task.documentId, task.tenantId)
        }
    }

    private fun keepReuploaded(task: DeletionTask) {
        logger.info("Task {}: document {} was uploaded again while its stores were cleaned; keeping the row", task.id, task.documentId)
        release(task, DeletionTaskStatus.CANCELLED)
    }

    private fun recordAttempt(task: DeletionTask) {
        task.attempts++
        task.lastAttemptAt = clock.instant()
        val dead = task.attempts >= MAX_ATTEMPTS
        if (release(task, if (dead) DeletionTaskStatus.DEAD else DeletionTaskStatus.PENDING) && dead) {
            logger.error(
                "DeletionTaskWorker: task {} DEAD after {} attempts — document={} tenant={} qdrantDone={} objectStoreDone={}",
                task.id, task.attempts, task.documentId, task.tenantId, task.qdrantDone, task.objectStoreDone
            )
        }
    }

    /**
     * Write what this attempt achieved and give the task up. Returns false, having written
     * nothing, when the task is no longer this worker's: cancelled, or taken over after the
     * lease ran out.
     */
    private fun release(task: DeletionTask, status: DeletionTaskStatus): Boolean {
        val held = task.claimedUntil ?: return false
        val written = deletionTaskRepository.release(
            task.id, held, status, task.qdrantDone, task.objectStoreDone, task.attempts, task.lastAttemptAt,
        )
        task.taskStatus = status
        task.claimedUntil = null
        if (written == 0) {
            logger.info("Task {}: outcome {} not written, the task was cancelled or taken over", task.id, status)
        }
        return written > 0
    }
}
