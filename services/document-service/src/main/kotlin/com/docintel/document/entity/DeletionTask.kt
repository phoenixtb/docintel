package com.docintel.document.entity

import jakarta.persistence.*
import java.time.Instant
import java.util.UUID

/**
 * CANCELLED: the document was re-uploaded (same content hash → same deterministic
 * document id) while this deletion was still queued. Executing the stale task would
 * destroy the resurrected document's vectors/rows, so it is voided instead.
 */
enum class DeletionTaskStatus { PENDING, DONE, DEAD, CANCELLED }

/**
 * Outbox record created when a document is marked for deletion.
 *
 * The document row is set to [ProcessingStatus.DELETING] and hidden from user
 * queries atomically with this row being inserted. [DeletionTaskWorker] polls
 * PENDING tasks and drives Qdrant + object-store cleanup, then removes the document
 * row and marks this task DONE.
 *
 * Failure semantics: each failed attempt increments [attempts] and records
 * [lastAttemptAt] for exponential back-off. After [DeletionTaskWorker.MAX_ATTEMPTS]
 * failures the task moves to DEAD and requires operator attention.
 */
@Entity
@Table(name = "deletion_tasks")
data class DeletionTask(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(name = "tenant_id", nullable = false)
    val tenantId: String,

    @Column(name = "document_id", nullable = false)
    val documentId: UUID,

    @Column(name = "file_path", nullable = false)
    val filePath: String,

    @Column(name = "qdrant_done", nullable = false)
    var qdrantDone: Boolean = false,

    @Column(name = "object_store_done", nullable = false)
    var objectStoreDone: Boolean = false,

    @Column(name = "attempts", nullable = false)
    var attempts: Int = 0,

    @Column(name = "last_attempt_at")
    var lastAttemptAt: Instant? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "task_status", nullable = false)
    var taskStatus: DeletionTaskStatus = DeletionTaskStatus.PENDING,

    /**
     * Until when the worker that picked this task holds it. The remote deletes run outside any
     * transaction, so a row lock cannot keep a second replica away; this lease does. Null or in
     * the past: free to pick.
     */
    @Column(name = "claimed_until")
    var claimedUntil: Instant? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant,
)
