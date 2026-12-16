package com.docintel.document.scheduler

import com.docintel.document.config.IngestionProperties
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.service.DocumentService
import com.docintel.document.dto.ProcessingResult
import com.docintel.document.tenant.TenantContextHolder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class PendingDocumentSweeperTest {

    private val now: Instant = Instant.parse("2026-01-15T10:00:00Z")
    private val properties = IngestionProperties(staleAfter = Duration.ofMinutes(10), maxAttempts = 3, sweepBatchSize = 20)
    private val documentRepository = mockk<DocumentRepository>()
    private val documentService = mockk<DocumentService>()
    private val sweeper = PendingDocumentSweeper(
        documentRepository, documentService, properties, noTransactions(), Clock.fixed(now, ZoneOffset.UTC),
    )

    private fun stuck(attempts: Int, tenantId: String = "tenant-a", metadata: Map<String, String> = emptyMap()) = Document(
        id = UUID.randomUUID(),
        tenantId = tenantId,
        filename = "f.txt",
        filePath = "docs/x/original.txt",
        status = ProcessingStatus.PROCESSING,
        metadata = metadata,
        createdAt = now.minus(Duration.ofHours(2)),
        updatedAt = now.minus(Duration.ofHours(1)),
        ingestAttempts = attempts,
        ingestAttemptId = UUID.randomUUID(),
    )

    private fun claimReturns(vararg documents: Document) {
        every { documentRepository.claimStale(now.minus(Duration.ofMinutes(10)), 20) } returns documents.toList()
        every { documentRepository.saveAll(any<List<Document>>()) } answers { firstArg<List<Document>>().toMutableList() }
    }

    @Test
    fun `queues a stuck document again, under its own tenant and with its domain hint`() {
        val doc = stuck(attempts = 1, tenantId = "tenant-b", metadata = mapOf("domain_hint" to "contracts"))
        claimReturns(doc)
        val tenantDuringCall = slot<String>()
        every { documentService.processDocument(doc.id, capture(tenantDuringCall), "contracts") } answers {
            assertEquals("tenant-b", TenantContextHolder.getTenantId())
            ProcessingResult(documentId = doc.id, chunkCount = 0, status = ProcessingStatus.PROCESSING)
        }

        sweeper.sweep()

        assertEquals("tenant-b", tenantDuringCall.captured)
        verify(exactly = 0) { documentService.markDocumentFailed(any(), any(), any(), any()) }
    }

    @Test
    fun `fails a document that has used up its attempts instead of queueing it once more`() {
        val poison = stuck(attempts = 3)
        val retryable = stuck(attempts = 2)
        claimReturns(poison, retryable)
        every { documentService.markDocumentFailed(poison.id, "tenant-a", any(), any()) } returns true
        every { documentService.processDocument(retryable.id, "tenant-a", "auto") } returns
            ProcessingResult(documentId = retryable.id, chunkCount = 0, status = ProcessingStatus.PROCESSING)

        sweeper.sweep()

        // For the run it claimed, so a run started meanwhile is not failed in its place.
        verify { documentService.markDocumentFailed(poison.id, "tenant-a", "Ingestion did not finish after 3 attempts.", poison.ingestAttemptId) }
        verify(exactly = 0) { documentService.processDocument(poison.id, any(), any()) }
        verify(exactly = 1) { documentService.processDocument(retryable.id, "tenant-a", "auto") }
    }

    @Test
    fun `restarts the stale window of what it claims, so another replica does not see it as stuck`() {
        val doc = stuck(attempts = 0)
        claimReturns(doc)
        every { documentService.processDocument(any(), any(), any()) } returns
            ProcessingResult(documentId = doc.id, chunkCount = 0, status = ProcessingStatus.PROCESSING)

        sweeper.sweep()

        assertEquals(now, doc.updatedAt)
        verify { documentRepository.saveAll(listOf(doc)) }
    }

    @Test
    fun `one document that cannot be handled does not stop the others, and no tenant is left on the thread`() {
        val broken = stuck(attempts = 0)
        val fine = stuck(attempts = 0)
        claimReturns(broken, fine)
        every { documentService.processDocument(broken.id, any(), any()) } throws IllegalStateException("redis down")
        every { documentService.processDocument(fine.id, any(), any()) } returns
            ProcessingResult(documentId = fine.id, chunkCount = 0, status = ProcessingStatus.PROCESSING)

        sweeper.sweep()

        verify { documentService.processDocument(fine.id, "tenant-a", "auto") }
        assertEquals(TenantContextHolder.NO_REQUEST, TenantContextHolder.get())
    }

    @Test
    fun `does nothing when nothing is stuck`() {
        claimReturns()

        sweeper.sweep()

        verify(exactly = 0) { documentService.processDocument(any(), any(), any()) }
    }

    @Test
    fun `refuses settings that would queue running ingestions or never give up`() {
        assertThrows(IllegalArgumentException::class.java) { IngestionProperties(staleAfter = Duration.ofSeconds(30)) }
        assertEquals(3, IngestionProperties().maxAttempts)
        assertEquals(Duration.ofMinutes(10), IngestionProperties().staleAfter)
    }
}
