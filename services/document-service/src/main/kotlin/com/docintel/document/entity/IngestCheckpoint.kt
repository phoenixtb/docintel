package com.docintel.document.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

/**
 * How far run [attemptId] of a document's sharded PDF ingestion got (table
 * `processing_checkpoints`): pages up to [lastCompletedPage] (0-based) are converted and their
 * [chunkCount] chunks written. One row per document; a new run's first save replaces it.
 */
@Entity
@Table(name = "processing_checkpoints")
class IngestCheckpoint(
    @Id
    @Column(name = "document_id", nullable = false)
    val documentId: UUID,

    @Column(name = "tenant_id", nullable = false, length = 64)
    val tenantId: String,

    @Column(name = "attempt_id", nullable = false)
    var attemptId: UUID,

    @Column(name = "last_completed_page", nullable = false)
    var lastCompletedPage: Int,

    @Column(name = "chunk_count_so_far", nullable = false)
    var chunkCount: Int,

    @Column(name = "total_pages", nullable = false)
    var totalPages: Int,

    @Column(name = "domain", length = 64)
    var domain: String?,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant,
)
