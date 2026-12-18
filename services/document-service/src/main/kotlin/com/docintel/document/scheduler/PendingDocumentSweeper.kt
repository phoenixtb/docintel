package com.docintel.document.scheduler

import com.docintel.document.config.IngestionProperties
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.service.DocumentService
import com.docintel.document.tenant.TenantContextHolder
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID

/**
 * Queues documents again whose ingestion went silent: PENDING or PROCESSING and untouched for
 * [IngestionProperties.staleAfter] (the service stopped between saving and queueing, or the
 * ingestion worker died). A running ingestion keeps its document fresh through progress events
 * ([DocumentService.recordIngestionProgress]), so it is not queued a second time.
 *
 * A document that has been queued [IngestionProperties.maxAttempts] times is failed instead:
 * one that kills its worker would otherwise be retried for ever.
 *
 * Safe with several replicas: a sweep claims its documents with `FOR UPDATE SKIP LOCKED` and
 * restarts their stale window in the same transaction, so another replica neither waits for
 * them nor sees them as stuck. Queueing happens after that transaction has committed.
 */
@Component
class PendingDocumentSweeper(
    private val documentRepository: DocumentRepository,
    private val documentService: DocumentService,
    private val properties: IngestionProperties,
    private val transactions: TransactionTemplate,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** What a sweep needs of a claimed document once the claiming transaction is over. */
    private data class Stuck(val id: UUID, val tenantId: String, val attempts: Int, val attemptId: UUID?)

    @Scheduled(fixedDelay = 5 * 60 * 1_000L, initialDelay = 60_000L)
    fun sweep() {
        val stuck = claim()
        if (stuck.isEmpty()) return
        log.info("PendingDocumentSweeper: {} stuck document(s)", stuck.size)

        stuck.forEach { doc ->
            try {
                TenantContextHolder.setTenantId(doc.tenantId)
                TenantContextHolder.setUserRole("platform_admin")
                if (doc.attempts >= properties.maxAttempts) {
                    // Names the run that was claimed: one started since (re-upload, reprocess)
                    // has its own attempts and is not failed for this one's.
                    val failed = documentService.markDocumentFailed(
                        doc.id, doc.tenantId, "Ingestion did not finish after ${doc.attempts} attempts.", doc.attemptId
                    )
                    if (failed) {
                        log.warn("Sweeper: gave up on document {} (tenant={}) after {} attempts", doc.id, doc.tenantId, doc.attempts)
                    }
                } else {
                    // No hint: the one stored with the document, read when it is queued. A
                    // reprocess since the claim may have changed it.
                    documentService.processDocument(doc.id, doc.tenantId)
                    log.info("Sweeper: queued document {} again (tenant={}, attempt {})", doc.id, doc.tenantId, doc.attempts + 1)
                }
            } catch (e: Exception) {
                log.error("Sweeper: failed to handle document {}: {}", doc.id, e.message)
            } finally {
                TenantContextHolder.clear()
            }
        }
    }

    /**
     * Take up to a batch of stuck documents and restart their stale window. Scheduled threads
     * carry no request, so row-level security would hide every row: the claim runs as
     * platform_admin, the work on each document under its own tenant.
     */
    private fun claim(): List<Stuck> {
        TenantContextHolder.setUserRole("platform_admin")
        try {
            return transactions.execute {
                val now = clock.instant()
                val claimed = documentRepository.claimStale(now.minus(properties.staleAfter), properties.sweepBatchSize)
                if (claimed.isEmpty()) return@execute emptyList()
                claimed.forEach { it.updatedAt = now }
                documentRepository.saveAll(claimed)
                claimed.map { Stuck(it.id, it.tenantId, it.ingestAttempts, it.ingestAttemptId) }
            }!!
        } finally {
            TenantContextHolder.clear()
        }
    }
}
