package com.docintel.document.domain

import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.entity.ProcessingStatus.COMPLETED
import com.docintel.document.entity.ProcessingStatus.DELETING
import com.docintel.document.entity.ProcessingStatus.FAILED
import com.docintel.document.entity.ProcessingStatus.PENDING
import com.docintel.document.entity.ProcessingStatus.PROCESSING
import java.util.UUID

/**
 * Which status a document may move to from which. Every status write is checked against this
 * table, in the `WHERE` clause of the update itself, so a late writer changes nothing:
 * an `ingestion.complete` that arrives after a delete does not bring the document back.
 *
 * ```
 * PENDING ──► PROCESSING ──► COMPLETED
 *    │         │  ▲  │           │
 *    │         │  └──┘ re-queue  │
 *    ▼         ▼                 ▼
 *  FAILED ◄────┘             DELETING ──► (row removed)
 *    │  ▲                       ▲  │
 *    │  └── PENDING/PROCESSING  │  │
 *    └──► PENDING (re-upload) ◄─┼──┘ re-upload cancels the deletion
 *    └──────────────────────────┘
 * COMPLETED ──► PENDING only by an explicit reprocess.
 * FAILED ──► COMPLETED when a retry of the failed ingestion succeeds after all.
 * ```
 */
object DocumentLifecycle {

    private val allowed: Map<ProcessingStatus, Set<ProcessingStatus>> = mapOf(
        // Queued for ingestion; PROCESSING → PROCESSING is the sweeper queueing it again.
        PROCESSING to setOf(PENDING, PROCESSING),
        // A completion says chunks and vectors are written, so it also overrules a failure
        // reported earlier: an attempt the sweeper gave up on may still finish. (ingestion-service
        // itself reports FAILED once, after its last delivery.) A duplicate completion is a no-op.
        COMPLETED to setOf(PROCESSING, FAILED),
        // Queueing failed, ingestion failed, or the sweeper gave up.
        FAILED to setOf(PENDING, PROCESSING),
        // Uploaded again after a failure or while its deletion was still queued, or reprocessed
        // on request. Which of the three a caller may use: RESTARTED_BY_UPLOAD, REPROCESSABLE.
        PENDING to setOf(FAILED, DELETING, COMPLETED),
        // Anything that exists can be deleted; deleting twice is a no-op.
        DELETING to setOf(PENDING, PROCESSING, COMPLETED, FAILED),
    )

    /** The statuses a document may be in for a move to [target] to happen. */
    fun allowedFrom(target: ProcessingStatus): Set<ProcessingStatus> = allowed.getValue(target)

    fun canMove(from: ProcessingStatus, to: ProcessingStatus): Boolean = from in allowedFrom(to)

    /** A document that ingestion has not finished with: what the sweeper watches. */
    val UNFINISHED: Set<ProcessingStatus> = setOf(PENDING, PROCESSING)

    /** Uploading the same content again starts these over; in any other status it is a duplicate. */
    val RESTARTED_BY_UPLOAD: Set<ProcessingStatus> = setOf(FAILED, DELETING)

    /** An explicit reprocess takes these back to PENDING, as an upload would. */
    val REPROCESSABLE: Set<ProcessingStatus> = setOf(COMPLETED, FAILED)

    /**
     * An explicit reprocess starts a new run for these: the finished ones and the unfinished
     * ones, whose run in progress it replaces. It never brings back a document being deleted.
     */
    val STARTED_BY_REPROCESS: Set<ProcessingStatus> = REPROCESSABLE + UNFINISHED

    /**
     * Whether run [attemptId] may write chunks for a document in [status] that waits for
     * [currentAttemptId] (both null: no such document). A document keeps its attempt id when
     * it finishes, so a second delivery of the run that finished it is still its owner; a
     * reprocess, a new upload and a delete end the ownership.
     */
    fun ownsWrites(status: ProcessingStatus?, currentAttemptId: UUID?, attemptId: UUID): Boolean =
        status != null && status != DELETING && currentAttemptId == attemptId
}
