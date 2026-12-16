package com.docintel.document.domain

import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.entity.ProcessingStatus.COMPLETED
import com.docintel.document.entity.ProcessingStatus.DELETING
import com.docintel.document.entity.ProcessingStatus.FAILED
import com.docintel.document.entity.ProcessingStatus.PENDING
import com.docintel.document.entity.ProcessingStatus.PROCESSING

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
 * ```
 */
object DocumentLifecycle {

    private val allowed: Map<ProcessingStatus, Set<ProcessingStatus>> = mapOf(
        // Queued for ingestion; PROCESSING → PROCESSING is the sweeper queueing it again.
        PROCESSING to setOf(PENDING, PROCESSING),
        // Only a document being ingested can finish; a duplicate completion is a no-op.
        COMPLETED to setOf(PROCESSING),
        // Queueing failed, ingestion failed, or the sweeper gave up.
        FAILED to setOf(PENDING, PROCESSING),
        // Uploaded again after a failure or while its deletion was still queued.
        PENDING to setOf(FAILED, DELETING),
        // Anything that exists can be deleted; deleting twice is a no-op.
        DELETING to setOf(PENDING, PROCESSING, COMPLETED, FAILED),
    )

    /** The statuses a document may be in for a move to [target] to happen. */
    fun allowedFrom(target: ProcessingStatus): Set<ProcessingStatus> = allowed.getValue(target)

    fun canMove(from: ProcessingStatus, to: ProcessingStatus): Boolean = from in allowedFrom(to)

    /** A document that ingestion has not finished with: what the sweeper watches. */
    val UNFINISHED: Set<ProcessingStatus> = setOf(PENDING, PROCESSING)
}
