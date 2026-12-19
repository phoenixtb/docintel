package com.docintel.document.domain

import java.util.UUID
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
        FAILED to COMPLETED,
        PENDING to FAILED,
        PROCESSING to FAILED,
        FAILED to PENDING,
        DELETING to PENDING,
        COMPLETED to PENDING,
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
    }

    @Test
    fun `a retry that succeeds completes a document reported failed, and a late failure never undoes a completion`() {
        assertTrue(DocumentLifecycle.canMove(FAILED, COMPLETED))
        assertFalse(DocumentLifecycle.canMove(COMPLETED, FAILED))
    }

    @Test
    fun `an upload restarts a failed or deleting document and treats a finished or running one as a duplicate`() {
        assertEquals(setOf(FAILED, DELETING), DocumentLifecycle.RESTARTED_BY_UPLOAD)
        assertTrue(DocumentLifecycle.RESTARTED_BY_UPLOAD.all { DocumentLifecycle.canMove(it, PENDING) })
    }

    @Test
    fun `a reprocess restarts a finished or failed document and never one being deleted`() {
        assertEquals(setOf(COMPLETED, FAILED), DocumentLifecycle.REPROCESSABLE)
        assertTrue(DocumentLifecycle.REPROCESSABLE.all { DocumentLifecycle.canMove(it, PENDING) })
        assertFalse(DELETING in DocumentLifecycle.REPROCESSABLE)
    }

    @Test
    fun `a reprocess starts a new run for every document except one being deleted`() {
        assertEquals(setOf(PENDING, PROCESSING, COMPLETED, FAILED), DocumentLifecycle.STARTED_BY_REPROCESS)
        assertFalse(DELETING in DocumentLifecycle.STARTED_BY_REPROCESS)
    }

    @Test
    fun `a run owns a document's chunk writes while the document waits for it or was finished by it`() {
        val run = UUID.randomUUID()
        setOf(PENDING, PROCESSING, COMPLETED, FAILED).forEach {
            assertTrue(DocumentLifecycle.ownsWrites(it, run, run), "$it")
        }
    }

    @Test
    fun `a run does not own the writes of a document that waits for another run, for none, is being deleted or is gone`() {
        val run = UUID.randomUUID()
        assertFalse(DocumentLifecycle.ownsWrites(PROCESSING, UUID.randomUUID(), run), "reprocessed and started")
        assertFalse(DocumentLifecycle.ownsWrites(PENDING, null, run), "reprocessed, not yet started")
        assertFalse(DocumentLifecycle.ownsWrites(DELETING, run, run), "being deleted")
        assertFalse(DocumentLifecycle.ownsWrites(null, null, run), "no such document")
    }

    @Test
    fun `the sweeper watches exactly the statuses that can still be queued`() {
        assertEquals(DocumentLifecycle.allowedFrom(PROCESSING), DocumentLifecycle.UNFINISHED)
        assertTrue(DocumentLifecycle.UNFINISHED.all { DocumentLifecycle.canMove(it, FAILED) })
    }
}
