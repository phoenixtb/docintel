package com.docintel.document.service

import com.docintel.document.domain.DocumentLifecycle
import com.docintel.document.entity.IngestCheckpoint
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.IngestCheckpointRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/** How far a run got, as ingestion-service reports it after each shard. */
data class CheckpointState(val lastCompletedPage: Int, val chunkCount: Int, val totalPages: Int, val domain: String?)

sealed interface CheckpointRead {
    data class Found(val state: CheckpointState) : CheckpointRead
    /** The run owns the document but has saved no checkpoint (or the run's checkpoint is gone). */
    data object None : CheckpointRead
    data object Superseded : CheckpointRead
}

/**
 * Checkpoints of sharded PDF runs (docs/contracts/document-lifecycle.md). Only the run the
 * document waits for reads or writes one, as for chunk writes; a run's checkpoint is removed
 * with its outcome ([DocumentService.markDocumentCompleted], [DocumentService.markDocumentFailed]).
 */
@Service
class IngestCheckpointService(
    private val documents: DocumentRepository,
    private val checkpoints: IngestCheckpointRepository,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Records [state] for run [attemptId]; false when the run no longer owns the document.
     * Under the row lock a reprocess or an upload takes, like a chunk write: a save that passed
     * the check commits before the document moves to another run. A finished document keeps no
     * checkpoint: a second delivery of its run saves nothing and goes on.
     */
    @Transactional
    fun save(documentId: UUID, tenantId: String, attemptId: UUID, state: CheckpointState): Boolean {
        val doc = documents.findForUpdate(documentId, tenantId)
        if (!DocumentLifecycle.ownsWrites(doc?.status, doc?.ingestAttemptId, attemptId)) return false
        if (doc!!.status != ProcessingStatus.PROCESSING) return true
        val row = checkpoints.findByDocumentIdAndTenantId(documentId, tenantId)
        if (row == null) {
            checkpoints.save(
                IngestCheckpoint(
                    documentId, tenantId, attemptId, state.lastCompletedPage, state.chunkCount,
                    state.totalPages, state.domain, clock.instant(),
                )
            )
        } else {
            row.attemptId = attemptId
            row.lastCompletedPage = state.lastCompletedPage
            row.chunkCount = state.chunkCount
            row.totalPages = state.totalPages
            row.domain = state.domain
            row.updatedAt = clock.instant()
        }
        log.debug("Checkpoint of run {} of document {}: page {}/{}", attemptId, documentId, state.lastCompletedPage + 1, state.totalPages)
        return true
    }

    /** Run [attemptId]'s checkpoint; another run's is not this run's to continue. */
    @Transactional(readOnly = true)
    fun find(documentId: UUID, tenantId: String, attemptId: UUID): CheckpointRead {
        val doc = documents.findByIdAndTenantId(documentId, tenantId)
        if (!DocumentLifecycle.ownsWrites(doc?.status, doc?.ingestAttemptId, attemptId)) return CheckpointRead.Superseded
        val row = checkpoints.findByDocumentIdAndTenantId(documentId, tenantId)
            ?.takeIf { it.attemptId == attemptId }
            ?: return CheckpointRead.None
        return CheckpointRead.Found(CheckpointState(row.lastCompletedPage, row.chunkCount, row.totalPages, row.domain))
    }
}
