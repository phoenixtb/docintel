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

    @BeforeEach
    fun setUp() {
        every { tasks.claimDue(now, DeletionTaskWorker.BATCH_SIZE) } returns listOf(task)
        every { tasks.saveAll(any<List<DeletionTask>>()) } answers { firstArg() }
        every { tasks.save(any<DeletionTask>()) } answers { firstArg() }
        every { tasks.findById(task.id) } returns Optional.of(task)
        every { tasks.countByTaskStatus(any()) } returns 0
        every { documents.findByIdAndTenantId(documentId, "tenant-a") } returns document(ProcessingStatus.DELETING)
        coEvery { vectors.deleteDocumentVectors("tenant-a", documentId) } returns true
        justRun { storage.deleteDocumentFiles("tenant-a", task.filePath) }
        every { documents.deleteIfDeleting(documentId, "tenant-a") } returns 1
        every { chunks.deleteByDocumentId(documentId) } returns 0
    }

    @Test
    fun `holds a claimed task for the lease, then removes vectors, file and row and releases it`() {
        var leaseWhileWorking: Instant? = null
        coEvery { vectors.deleteDocumentVectors("tenant-a", documentId) } answers {
            leaseWhileWorking = task.claimedUntil
            true
        }

        worker.process()

        assertEquals(now.plus(DeletionTaskWorker.LEASE), leaseWhileWorking)
        verify { storage.deleteDocumentFiles("tenant-a", task.filePath) }
        verify { documents.deleteIfDeleting(documentId, "tenant-a") }
        assertEquals(DeletionTaskStatus.DONE, task.taskStatus)
        assertNull(task.claimedUntil)
    }

    @Test
    fun `a store that fails costs an attempt, keeps what succeeded and frees the task for the back-off`() {
        every { storage.deleteDocumentFiles(any(), any()) } throws IllegalStateException("store down")

        worker.process()

        assertEquals(listOf(true, false), listOf(task.qdrantDone, task.objectStoreDone))
        assertEquals(1, task.attempts)
        assertEquals(now, task.lastAttemptAt)
        assertNull(task.claimedUntil)
        assertEquals(DeletionTaskStatus.PENDING, task.taskStatus)
        verify(exactly = 0) { documents.deleteIfDeleting(any(), any()) }
    }

    @Test
    fun `the tenth failure marks the task dead`() {
        task.attempts = DeletionTaskWorker.MAX_ATTEMPTS - 1
        coEvery { vectors.deleteDocumentVectors(any(), any()) } returns false

        worker.process()

        assertEquals(DeletionTaskStatus.DEAD, task.taskStatus)
    }

    @Test
    fun `a document uploaded again before the task ran is left alone and the task cancelled`() {
        every { documents.findByIdAndTenantId(documentId, "tenant-a") } returns document(ProcessingStatus.PENDING)

        worker.process()

        assertEquals(DeletionTaskStatus.CANCELLED, task.taskStatus)
        coVerify(exactly = 0) { vectors.deleteDocumentVectors(any(), any()) }
        verify(exactly = 0) { storage.deleteDocumentFiles(any(), any()) }
    }

    @Test
    fun `a document uploaded again while its stores were cleaned keeps its row and chunks`() {
        // DELETING when the task started, PENDING again by the time the row would be removed.
        every { documents.deleteIfDeleting(documentId, "tenant-a") } returns 0
        every { documents.findByIdAndTenantId(documentId, "tenant-a") } returnsMany
            listOf(document(ProcessingStatus.DELETING), document(ProcessingStatus.PENDING))

        worker.process()

        assertEquals(DeletionTaskStatus.CANCELLED, task.taskStatus)
        verify(exactly = 0) { chunks.deleteByDocumentId(any()) }
    }

    @Test
    fun `a task cancelled after it was claimed is skipped`() {
        every { tasks.findById(task.id) } returns Optional.of(
            DeletionTask(id = task.id, tenantId = "tenant-a", documentId = documentId, filePath = task.filePath,
                taskStatus = DeletionTaskStatus.CANCELLED, createdAt = task.createdAt)
        )

        worker.process()

        coVerify(exactly = 0) { vectors.deleteDocumentVectors(any(), any()) }
        verify(exactly = 0) { documents.deleteIfDeleting(any(), any()) }
    }
}
