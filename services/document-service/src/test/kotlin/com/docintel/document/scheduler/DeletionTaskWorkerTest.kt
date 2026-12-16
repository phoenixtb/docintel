package com.docintel.document.scheduler

import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.DeletionTaskStatus
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.service.StorageService
import com.docintel.document.service.VectorStoreClient
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

class DeletionTaskWorkerTest {

    private val now: Instant = Instant.parse("2026-01-15T10:00:00Z")
    private val tasks = mockk<DeletionTaskRepository>()
    private val documents = mockk<DocumentRepository>()
    private val chunks = mockk<ChunkRepository>()
    private val vectors = mockk<VectorStoreClient>()
    private val storage = mockk<StorageService>()
    private val worker = DeletionTaskWorker(
        tasks, documents, chunks, vectors, storage, SimpleMeterRegistry(), noTransactions(), Clock.fixed(now, ZoneOffset.UTC),
    )

    private val documentId: UUID = UUID.randomUUID()
    private val task = DeletionTask(tenantId = "tenant-a", documentId = documentId, filePath = "docs/x/original.txt", createdAt = now.minusSeconds(60))

    private fun document(status: ProcessingStatus) = Document(
        id = documentId, tenantId = "tenant-a", filename = "f.txt", filePath = task.filePath, status = status,
        createdAt = now, updatedAt = now,
    )

    private val lease: Instant = now.plus(DeletionTaskWorker.LEASE)

    /** What the worker wrote when it gave a task up: status, vectors done, file done, attempts. */
    private data class Outcome(val status: DeletionTaskStatus, val qdrantDone: Boolean, val objectStoreDone: Boolean, val attempts: Int, val lastAttemptAt: Instant?)
    private val outcomes = mutableListOf<Outcome>()

    @BeforeEach
    fun setUp() {
        every { tasks.claimDue(now, DeletionTaskWorker.BATCH_SIZE) } returns listOf(task)
        every { tasks.saveAll(any<List<DeletionTask>>()) } answers { firstArg() }
        every { tasks.renewLease(task.id, lease, lease) } returns 1
        every { tasks.release(task.id, lease, any(), any(), any(), any(), any()) } answers {
            outcomes += Outcome(thirdArg(), arg(3), arg(4), arg(5), arg(6))
            1
        }
        every { tasks.countByTaskStatus(any()) } returns 0
        every { documents.findByIdAndTenantId(documentId, "tenant-a") } returns document(ProcessingStatus.DELETING)
        coEvery { vectors.deleteDocumentVectors("tenant-a", documentId) } returns true
        justRun { storage.deleteDocumentFiles("tenant-a", task.filePath) }
        every { documents.deleteIfDeleting(documentId, "tenant-a") } returns 1
        every { chunks.deleteByDocumentId(documentId) } returns 0
    }

    @Test
    fun `holds a claimed task for the lease, then removes vectors, file, chunks and row and releases it`() {
        var leaseWhileWorking: Instant? = null
        coEvery { vectors.deleteDocumentVectors("tenant-a", documentId) } answers {
            leaseWhileWorking = task.claimedUntil
            true
        }

        worker.process()

        assertEquals(lease, leaseWhileWorking)
        verify { storage.deleteDocumentFiles("tenant-a", task.filePath) }
        verifyOrder {
            chunks.deleteByDocumentId(documentId)
            documents.deleteIfDeleting(documentId, "tenant-a")
        }
        assertEquals(listOf(Outcome(DeletionTaskStatus.DONE, true, true, 0, null)), outcomes)
    }

    @Test
    fun `a store that fails costs an attempt, keeps what succeeded and frees the task for the back-off`() {
        every { storage.deleteDocumentFiles(any(), any()) } throws IllegalStateException("store down")

        worker.process()

        assertEquals(listOf(Outcome(DeletionTaskStatus.PENDING, true, false, 1, now)), outcomes)
        verify(exactly = 0) { documents.deleteIfDeleting(any(), any()) }
    }

    @Test
    fun `the tenth failure marks the task dead`() {
        task.attempts = DeletionTaskWorker.MAX_ATTEMPTS - 1
        coEvery { vectors.deleteDocumentVectors(any(), any()) } returns false

        worker.process()

        assertEquals(DeletionTaskStatus.DEAD, outcomes.single().status)
        assertEquals(DeletionTaskWorker.MAX_ATTEMPTS, outcomes.single().attempts)
    }

    @Test
    fun `a document uploaded again before the task ran is left alone and the task cancelled`() {
        every { documents.findByIdAndTenantId(documentId, "tenant-a") } returns document(ProcessingStatus.PENDING)

        worker.process()

        assertEquals(DeletionTaskStatus.CANCELLED, outcomes.single().status)
        coVerify(exactly = 0) { vectors.deleteDocumentVectors(any(), any()) }
        verify(exactly = 0) { storage.deleteDocumentFiles(any(), any()) }
    }

    @Test
    fun `a document uploaded again while its stores were cleaned keeps its row and chunks`() {
        // DELETING when the task started, PENDING again by the time the row would be removed.
        every { documents.findByIdAndTenantId(documentId, "tenant-a") } returnsMany
            listOf(document(ProcessingStatus.DELETING), document(ProcessingStatus.PENDING))

        worker.process()

        assertEquals(DeletionTaskStatus.CANCELLED, outcomes.single().status)
        verify(exactly = 0) { chunks.deleteByDocumentId(any()) }
        verify(exactly = 0) { documents.deleteIfDeleting(any(), any()) }
    }

    @Test
    fun `a task cancelled or taken over since it was claimed is not worked on and nothing is written`() {
        every { tasks.renewLease(task.id, lease, lease) } returns 0

        worker.process()

        coVerify(exactly = 0) { vectors.deleteDocumentVectors(any(), any()) }
        verify(exactly = 0) { documents.deleteIfDeleting(any(), any()) }
        assertEquals(emptyList<Outcome>(), outcomes)
    }

    @Test
    fun `each task of a batch gets its own lease, counted from when its work starts`() {
        val second = DeletionTask(tenantId = "tenant-a", documentId = UUID.randomUUID(), filePath = "docs/y/original.txt", createdAt = now)
        every { tasks.claimDue(now, DeletionTaskWorker.BATCH_SIZE) } returns listOf(task, second)
        every { tasks.renewLease(second.id, lease, lease) } returns 1
        every { documents.findByIdAndTenantId(second.documentId, "tenant-a") } returns null
        coEvery { vectors.deleteDocumentVectors("tenant-a", second.documentId) } returns true
        justRun { storage.deleteDocumentFiles("tenant-a", second.filePath) }
        every { chunks.deleteByDocumentId(second.documentId) } returns 0
        every { documents.deleteIfDeleting(second.documentId, "tenant-a") } returns 0
        every { tasks.release(second.id, lease, any(), any(), any(), any(), any()) } returns 1

        worker.process()

        verifyOrder {
            tasks.renewLease(task.id, lease, lease)
            tasks.release(task.id, lease, DeletionTaskStatus.DONE, true, true, 0, null)
            tasks.renewLease(second.id, lease, lease)
            tasks.release(second.id, lease, DeletionTaskStatus.DONE, true, true, 0, null)
        }
    }
}
