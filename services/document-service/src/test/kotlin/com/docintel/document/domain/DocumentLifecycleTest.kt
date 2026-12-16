package com.docintel.document.domain

import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.entity.ProcessingStatus.COMPLETED
import com.docintel.document.entity.ProcessingStatus.DELETING
import com.docintel.document.entity.ProcessingStatus.FAILED
import com.docintel.document.entity.ProcessingStatus.PENDING
import com.docintel.document.entity.ProcessingStatus.PROCESSING
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DocumentLifecycleTest {

    /** Every move that may happen; every other pair of statuses must be refused. */
    private val moves = setOf(
        PENDING to PROCESSING,
        PROCESSING to PROCESSING,
        PROCESSING to COMPLETED,
        PENDING to FAILED,
        PROCESSING to FAILED,
        FAILED to PENDING,
        DELETING to PENDING,
        PENDING to DELETING,
        PROCESSING to DELETING,
        COMPLETED to DELETING,
        FAILED to DELETING,
    )

    @Test
    fun `allows exactly the moves of the table, for every pair of statuses`() {
        for (from in ProcessingStatus.entries) {
            for (to in ProcessingStatus.entries) {
                assertEquals((from to to) in moves, DocumentLifecycle.canMove(from, to), "$from -> $to")
            }
        }
    }

    @Test
    fun `a document being deleted is never completed, failed or queued by a late writer`() {
        assertFalse(DocumentLifecycle.canMove(DELETING, COMPLETED))
        assertFalse(DocumentLifecycle.canMove(DELETING, FAILED))
        assertFalse(DocumentLifecycle.canMove(DELETING, PROCESSING))
    }

    @Test
    fun `a finished document is not queued or finished again`() {
        assertFalse(DocumentLifecycle.canMove(COMPLETED, PROCESSING))
        assertFalse(DocumentLifecycle.canMove(COMPLETED, COMPLETED))
        assertFalse(DocumentLifecycle.canMove(COMPLETED, FAILED))
        assertFalse(DocumentLifecycle.canMove(FAILED, COMPLETED))
    }

    @Test
    fun `only a re-upload brings a failed or deleting document back to pending`() {
        assertEquals(setOf(FAILED, DELETING), DocumentLifecycle.allowedFrom(PENDING))
    }

    @Test
    fun `the sweeper watches exactly the statuses that can still be queued`() {
        assertEquals(DocumentLifecycle.allowedFrom(PROCESSING), DocumentLifecycle.UNFINISHED)
        assertTrue(DocumentLifecycle.UNFINISHED.all { DocumentLifecycle.canMove(it, FAILED) })
    }
}
