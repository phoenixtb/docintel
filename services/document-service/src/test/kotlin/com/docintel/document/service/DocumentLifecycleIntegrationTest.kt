package com.docintel.document.service

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.domain.ChunkWrite
import com.docintel.document.dto.ChunkPersistRequest
import com.docintel.document.dto.FromPathRequest
import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.DeletionTaskStatus
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.messaging.DocumentStreamPublisher
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.scheduler.DeletionTaskWorker
import com.docintel.document.scheduler.PendingDocumentSweeper
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The document status against a real PostgreSQL: late writers lose, read-modify-write does not
 * overwrite, and two workers never claim the same row.
 */
class DocumentLifecycleIntegrationTest : BaseIntegrationTest() {

    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var deletionTaskRepository: DeletionTaskRepository
    @Autowired private lateinit var chunkRepository: ChunkRepository
    @Autowired private lateinit var transactions: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var documentStreamPublisher: DocumentStreamPublisher
    // The scheduled jobs would race the assertions; their own logic has unit tests.
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker
    @MockkBean(relaxed = true) private lateinit var pendingDocumentSweeper: PendingDocumentSweeper

    private val tenant = "lifecycle-tenant"
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)

    @BeforeEach
    fun clean() {
        deletionTaskRepository.deleteAllInBatch()
        chunkRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        coEvery { vectorStoreClient.deleteTenantVectors(any()) } returns true
    }

    private fun document(
        status: ProcessingStatus,
        updatedAt: Instant = now,
        tenantId: String = tenant,
        id: UUID = UUID.randomUUID(),
    ): Document = documentRepository.saveAndFlush(
        Document(
            id = id,
            tenantId = tenantId,
            filename = "$id.txt",
            filePath = "docs/$id/original.txt",
            status = status,
            createdAt = updatedAt,
            updatedAt = updatedAt,
        )
    )

    private fun reloaded(id: UUID): Document = documentRepository.findById(id).orElseThrow()

    // ---- Paths into ingestion -----------------------------------------------------------------

    @Test
    fun `a document registered from the object store is queued as PROCESSING, so its ingestion result is accepted`() {
        val hash = "c7".repeat(32)
        val (registered, duplicate) = documentService.registerFromPath(
            FromPathRequest(contentHash = hash, objectPath = "docs/$hash/original.txt", filename = "loaded.txt"), tenant,
        )
        assertFalse(duplicate)

        assertEquals(ProcessingStatus.PROCESSING, reloaded(registered.id).status)
        assertEquals(1, reloaded(registered.id).ingestAttempts)
        assertTrue(documentService.markDocumentCompleted(registered.id, tenant, chunkCount = 4))
        assertEquals(ProcessingStatus.COMPLETED, reloaded(registered.id).status)
    }

    @Test
    fun `a reprocess starts a finished document over, and leaves one being deleted alone`() {
        val finished = documentRepository.saveAndFlush(document(ProcessingStatus.COMPLETED).apply { ingestAttempts = 3 })
        val deleting = document(ProcessingStatus.DELETING)

        assertEquals(ProcessingStatus.PROCESSING, documentService.reprocessDocument(finished.id, tenant).status)
        assertEquals(ProcessingStatus.DELETING, documentService.reprocessDocument(deleting.id, tenant).status)

        val after = reloaded(finished.id)
        assertEquals(ProcessingStatus.PROCESSING, after.status)
        assertEquals(1, after.ingestAttempts)  // reset by the reprocess, then counted once
        assertEquals(ProcessingStatus.DELETING, reloaded(deleting.id).status)
    }

    @Test
    fun `an ingestion that failed and then succeeded on redelivery leaves the document completed`() {
        val doc = document(ProcessingStatus.PROCESSING)

        assertTrue(documentService.markDocumentFailed(doc.id, tenant, "object store unavailable"))
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 9))
        // The failure report of yet another delivery arrives last: it does not undo the result.
        assertFalse(documentService.markDocumentFailed(doc.id, tenant, "late failure"))

        val after = reloaded(doc.id)
        assertEquals(ProcessingStatus.COMPLETED, after.status)
        assertEquals(9, after.chunkCount)
        assertNull(after.errorMessage)
    }

    // ---- Late writers -------------------------------------------------------------------------

    @Test
    fun `an ingestion that completes after the document was deleted does not bring it back`() {
        val doc = document(ProcessingStatus.PROCESSING)
        assertTrue(documentService.markForDeletion(doc.id, tenant))

        assertFalse(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 12))
        assertFalse(documentService.markDocumentFailed(doc.id, tenant, "late failure"))
        assertFalse(documentService.markDocumentProcessing(doc.id, tenant))

        val after = reloaded(doc.id)
        assertEquals(ProcessingStatus.DELETING, after.status)
        assertEquals(0, after.chunkCount)
        assertNull(after.errorMessage)
        assertEquals(DeletionTaskStatus.PENDING, deletionTaskRepository.findAll().single().taskStatus)
    }

    @Test
    fun `a completion moves a document being processed, once, and counts as a change of the row`() {
        val doc = document(ProcessingStatus.PROCESSING)

        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 3))
        assertFalse(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 99), "a duplicate event")
        assertFalse(documentService.markDocumentFailed(doc.id, tenant, "after the fact"))

        val after = reloaded(doc.id)
        assertEquals(ProcessingStatus.COMPLETED, after.status)
        assertEquals(3, after.chunkCount)
        assertEquals(doc.version + 1, after.version)
    }

    @Test
    fun `a transition for another tenant's document changes nothing`() {
        val doc = document(ProcessingStatus.PROCESSING)

        assertFalse(documentService.markDocumentCompleted(doc.id, "another-tenant", chunkCount = 3))

        assertEquals(ProcessingStatus.PROCESSING, reloaded(doc.id).status)
    }

    @Test
    fun `each time a document is queued the attempt is counted and its stale window restarts`() {
        val doc = document(ProcessingStatus.PENDING, updatedAt = now.minus(Duration.ofHours(1)))

        assertTrue(documentService.markDocumentProcessing(doc.id, tenant))
        assertTrue(documentService.markDocumentProcessing(doc.id, tenant))

        val after = reloaded(doc.id)
        assertEquals(2, after.ingestAttempts)
        assertTrue(after.updatedAt.isAfter(now.minus(Duration.ofMinutes(1))))
    }

    // ---- Attempt identity ---------------------------------------------------------------------

    private fun started(): Pair<Document, UUID> {
        val doc = document(ProcessingStatus.PENDING)
        assertTrue(documentService.markDocumentProcessing(doc.id, tenant))
        return doc to reloaded(doc.id).ingestAttemptId!!
    }

    @Test
    fun `a run queued again keeps its attempt, so the result of either queueing completes the document`() {
        val (doc, attempt) = started()

        assertTrue(documentService.markDocumentProcessing(doc.id, tenant), "the sweeper, while the run was silent")

        assertEquals(attempt, reloaded(doc.id).ingestAttemptId)
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 4, attemptId = attempt))
        assertEquals(ProcessingStatus.COMPLETED, reloaded(doc.id).status)
    }

    @Test
    fun `reprocessing starts a new run and the result of the earlier one changes nothing, whatever it says`() {
        val (doc, earlier) = started()
        assertTrue(documentService.markDocumentFailed(doc.id, tenant, "gave up"))

        documentService.reprocessDocument(doc.id, tenant)
        val current = reloaded(doc.id).ingestAttemptId!!

        assertTrue(current != earlier)
        assertFalse(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 1, attemptId = earlier))
        assertFalse(documentService.markDocumentFailed(doc.id, tenant, "the earlier run crashed", attemptId = earlier))
        assertEquals(ProcessingStatus.PROCESSING, reloaded(doc.id).status)
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 6, attemptId = current))
        assertEquals(6, reloaded(doc.id).chunkCount)
    }

    @Test
    fun `reprocessing a document that is still being ingested starts a new run with its attempts reset`() {
        val (doc, earlier) = started()
        assertTrue(documentService.markDocumentProcessing(doc.id, tenant), "queued twice already")

        assertEquals(ProcessingStatus.PROCESSING, documentService.reprocessDocument(doc.id, tenant, "hr_policy").status)

        val after = reloaded(doc.id)
        val current = after.ingestAttemptId!!
        assertTrue(current != earlier)
        assertEquals(1, after.ingestAttempts)
        assertFalse(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 1, attemptId = earlier))
        assertFalse(documentService.markDocumentFailed(doc.id, tenant, "the earlier run crashed", attemptId = earlier))
        assertEquals(ProcessingStatus.PROCESSING, reloaded(doc.id).status)
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 6, attemptId = current))
        assertEquals(6, reloaded(doc.id).chunkCount)
    }

    @Test
    fun `reprocessing a document that waits to be queued starts a new run with its attempts reset`() {
        val earlier = UUID.randomUUID()
        val doc = documentRepository.saveAndFlush(
            document(ProcessingStatus.PENDING).apply { ingestAttempts = 2; ingestAttemptId = earlier }
        )

        assertEquals(ProcessingStatus.PROCESSING, documentService.reprocessDocument(doc.id, tenant).status)

        val after = reloaded(doc.id)
        assertEquals(1, after.ingestAttempts)
        assertTrue(after.ingestAttemptId != earlier)
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 2, attemptId = after.ingestAttemptId))
    }

    // ---- Chunk writes belong to a run ---------------------------------------------------------

    /** Chunks as ingestion-service sends them: the run is in each chunk's metadata. */
    private fun chunks(run: UUID?, vararg indexes: Int): List<ChunkPersistRequest> = indexes.map {
        ChunkPersistRequest(
            chunkId = UUID.nameUUIDFromBytes("$run:$it".toByteArray()), chunkIndex = it, content = "chunk $it of $run",
            metadata = if (run == null) emptyMap() else mapOf("attempt_id" to run.toString()),
        )
    }

    private fun chunkContents(id: UUID): List<String> =
        chunkRepository.findAll().filter { it.documentId == id }.sortedBy { it.chunkIndex }.map { it.content }

    @Test
    fun `the run a document waits for writes its chunks, shard by shard or at once`() {
        val (doc, run) = started()

        assertEquals(ChunkWrite.Saved(2), documentService.appendChunks(doc.id, tenant, run, chunks(run, 0, 1)))
        assertEquals(ChunkWrite.Saved(1), documentService.appendChunks(doc.id, tenant, run, chunks(run, 2)))
        assertEquals(3, chunkContents(doc.id).size)

        assertEquals(ChunkWrite.Saved(1), documentService.bulkPersistChunks(doc.id, tenant, run, chunks(run, 0)))
        assertEquals(listOf("chunk 0 of $run"), chunkContents(doc.id))
        assertTrue(documentService.isCurrentIngestRun(doc.id, tenant, run))
    }

    @Test
    fun `a shard delivered twice is stored once`() {
        val (doc, run) = started()

        repeat(2) { documentService.appendChunks(doc.id, tenant, run, chunks(run, 0, 1)) }

        assertEquals(2, chunkContents(doc.id).size)
    }

    @Test
    fun `a second delivery of a run starting over does not remove the shards the first one wrote`() {
        // The sweeper queued the run again while it was silent in a long shard: another
        // instance starts it at page one while the first is still at work.
        val (doc, run) = started()
        documentService.appendChunks(doc.id, tenant, run, chunks(run, 0, 1))
        documentService.appendChunks(doc.id, tenant, run, chunks(run, 2, 3))

        documentService.appendChunks(doc.id, tenant, run, chunks(run, 0, 1))

        assertEquals(4, chunkContents(doc.id).size)
    }

    @Test
    fun `every shard of a run removes what other runs and the time before runs left, an empty shard too`() {
        val (doc, earlier) = started()
        documentService.appendChunks(doc.id, tenant, earlier, chunks(earlier, 0, 1))
        transactions.execute {
            chunkRepository.saveAll(chunks(null, 7).map {
                com.docintel.document.entity.Chunk(
                    id = it.chunkId, documentId = doc.id, tenantId = tenant, content = it.content,
                    chunkIndex = it.chunkIndex, metadata = it.metadata, createdAt = now,
                )
            })
        }
        documentService.reprocessDocument(doc.id, tenant)
        val current = reloaded(doc.id).ingestAttemptId!!

        // The run's first shard yielded no chunk; whichever shard comes first clears.
        assertEquals(ChunkWrite.Saved(0), documentService.appendChunks(doc.id, tenant, current, emptyList()))
        assertEquals(emptyList<String>(), chunkContents(doc.id))

        documentService.appendChunks(doc.id, tenant, current, chunks(current, 0))
        assertEquals(listOf("chunk 0 of $current"), chunkContents(doc.id))
    }

    @Test
    fun `the chunks of a run the document was reprocessed away from are refused, and the new run removes what it left`() {
        val (doc, earlier) = started()
        documentService.appendChunks(doc.id, tenant, earlier, chunks(earlier, 0, 1))

        documentService.reprocessDocument(doc.id, tenant)
        val current = reloaded(doc.id).ingestAttemptId!!

        assertEquals(ChunkWrite.Superseded, documentService.appendChunks(doc.id, tenant, earlier, chunks(earlier, 2)))
        assertEquals(ChunkWrite.Superseded, documentService.bulkPersistChunks(doc.id, tenant, earlier, chunks(earlier, 0)))
        assertFalse(documentService.isCurrentIngestRun(doc.id, tenant, earlier))
        assertEquals(2, chunkContents(doc.id).size, "a refused write removes nothing either")

        documentService.appendChunks(doc.id, tenant, current, chunks(current, 0))
        assertEquals(listOf("chunk 0 of $current"), chunkContents(doc.id))
    }

    @Test
    fun `a second delivery of the run that finished a document may still write its chunks`() {
        val (doc, run) = started()
        documentService.bulkPersistChunks(doc.id, tenant, run, chunks(run, 0))
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 1, attemptId = run))

        assertEquals(ChunkWrite.Saved(1), documentService.bulkPersistChunks(doc.id, tenant, run, chunks(run, 0)))
        assertTrue(documentService.isCurrentIngestRun(doc.id, tenant, run))
    }

    @Test
    fun `chunks are refused for a document being deleted, one that is gone and another tenant's`() {
        val (doc, run) = started()
        assertTrue(documentService.markForDeletion(doc.id, tenant))
        assertEquals(ProcessingStatus.DELETING, reloaded(doc.id).status)

        assertEquals(ChunkWrite.Superseded, documentService.bulkPersistChunks(doc.id, tenant, run, chunks(run, 0)))
        assertEquals(ChunkWrite.Superseded, documentService.bulkPersistChunks(UUID.randomUUID(), tenant, run, chunks(run, 0)))
        assertFalse(documentService.isCurrentIngestRun(doc.id, tenant, run))

        val (other, otherRun) = started()
        assertEquals(ChunkWrite.Superseded, documentService.bulkPersistChunks(other.id, "another-tenant", otherRun, chunks(otherRun, 0)))
        assertFalse(documentService.isCurrentIngestRun(other.id, "another-tenant", otherRun))
        assertEquals(0, chunkRepository.count())
    }

    @Test
    fun `a chunk write that meets a reprocess in progress waits for it and is then refused`() {
        val (doc, earlier) = started()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // What a reprocess does to the row, held open: the lock, and no run to wait for.
            val reprocess = pool.submit {
                transactions.execute {
                    val row = documentRepository.findForUpdate(doc.id, tenant)!!
                    row.ingestAttemptId = null
                    documentRepository.save(row)
                    holding.countDown()
                    assertTrue(release.await(30, TimeUnit.SECONDS))
                }
            }
            assertTrue(holding.await(30, TimeUnit.SECONDS))
            val write = pool.submit<ChunkWrite> { documentService.appendChunks(doc.id, tenant, earlier, chunks(earlier, 0)) }
            awaitSessionWaitingForLock()
            release.countDown()
            reprocess.get(30, TimeUnit.SECONDS)

            assertEquals(ChunkWrite.Superseded, write.get(30, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(0, chunkRepository.count())
    }

    /** Until PostgreSQL reports a session blocked on a lock: the write has reached the row. */
    private fun awaitSessionWaitingForLock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java) == 0) {
            check(System.nanoTime() < deadline) { "no session waited for the row lock" }
            Thread.onSpinWait()
        }
    }

    @Test
    fun `a give-up for the run the sweeper claimed changes nothing once the document was reprocessed`() {
        val (doc, claimed) = started()
        documentService.reprocessDocument(doc.id, tenant)

        assertFalse(documentService.markDocumentFailed(doc.id, tenant, "Ingestion did not finish after 3 attempts.", claimed))

        assertEquals(ProcessingStatus.PROCESSING, reloaded(doc.id).status)
    }

    @Test
    fun `a failure naming the current run is applied`() {
        val (doc, attempt) = started()

        assertTrue(documentService.markDocumentFailed(doc.id, tenant, "parser crashed", attemptId = attempt))

        val after = reloaded(doc.id)
        assertEquals(ProcessingStatus.FAILED, after.status)
        assertEquals("parser crashed", after.errorMessage)
    }

    @Test
    fun `a document the sweeper gave up on is still completed by the run it was waiting for`() {
        val (doc, attempt) = started()

        assertTrue(documentService.markDocumentFailed(doc.id, tenant, "Ingestion did not finish after 3 attempts."))
        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 2, attemptId = attempt))
        assertEquals(ProcessingStatus.COMPLETED, reloaded(doc.id).status)
    }

    @Test
    fun `a result without an attempt is judged by the status alone`() {
        val (doc, _) = started()

        assertTrue(documentService.markDocumentCompleted(doc.id, tenant, chunkCount = 5))
        assertEquals(ProcessingStatus.COMPLETED, reloaded(doc.id).status)
    }

    // ---- Read-modify-write --------------------------------------------------------------------

    @Test
    fun `a save from a stale read fails instead of overwriting a status that moved meanwhile`() {
        val stale = document(ProcessingStatus.PROCESSING)
        assertTrue(documentService.markDocumentCompleted(stale.id, tenant, chunkCount = 4))

        stale.status = ProcessingStatus.FAILED
        assertThrows(ObjectOptimisticLockingFailureException::class.java) { documentRepository.saveAndFlush(stale) }

        assertEquals(ProcessingStatus.COMPLETED, reloaded(stale.id).status)
    }

    @Test
    fun `uploading a document again while its deletion is queued cancels the deletion and starts it over`() {
        val hash = "a1".repeat(32)
        val id = DocumentService.uuidFromContentHash(hash)
        document(ProcessingStatus.COMPLETED, id = id)
        documentService.markForDeletion(id, tenant)

        val (response, deduplicated) = documentService.registerFromPath(
            FromPathRequest(objectPath = "docs/$hash/original.txt", contentHash = hash, filename = "again.txt", fileSize = 5),
            tenant,
        )

        assertFalse(deduplicated)
        assertEquals(ProcessingStatus.PROCESSING, response.status)  // registered and queued in one go
        val after = reloaded(id)
        assertEquals(listOf(ProcessingStatus.PROCESSING, "again.txt", 1), listOf(after.status, after.filename, after.ingestAttempts))
        assertEquals(DeletionTaskStatus.CANCELLED, deletionTaskRepository.findAll().single().taskStatus)
    }

    @Test
    fun `the worker's final delete spares a document that was uploaded again`() {
        val uploadedAgain = document(ProcessingStatus.PENDING)
        val deleting = document(ProcessingStatus.DELETING)

        assertEquals(0, documentRepository.deleteIfDeleting(uploadedAgain.id, tenant))
        assertEquals(1, documentRepository.deleteIfDeleting(deleting.id, tenant))

        assertEquals(listOf(uploadedAgain.id), documentRepository.findAll().map { it.id })
    }

    // ---- Delete all ---------------------------------------------------------------------------

    @Test
    fun `deleting all documents of a tenant marks every one, across pages, and no other tenant's`() {
        val count = DocumentService.DELETE_ALL_PAGE_SIZE * 2 + 37
        repeat(count) { document(if (it % 2 == 0) ProcessingStatus.COMPLETED else ProcessingStatus.PROCESSING) }
        val alreadyDeleting = document(ProcessingStatus.DELETING)
        val foreign = document(ProcessingStatus.COMPLETED, tenantId = "other-tenant")

        assertEquals(count, documentService.deleteAllDocuments(tenant))

        val mine = documentRepository.findByTenantId(tenant)
        assertEquals(count + 1, mine.size)
        assertTrue(mine.all { it.status == ProcessingStatus.DELETING })
        assertEquals(ProcessingStatus.COMPLETED, reloaded(foreign.id).status)
        val tasks = deletionTaskRepository.findAll()
        assertEquals(count, tasks.size)
        assertTrue(tasks.all { it.qdrantDone && it.tenantId == tenant && it.documentId != alreadyDeleting.id })
    }

    // ---- Heartbeat ----------------------------------------------------------------------------

    @Test
    fun `progress restarts the stale window of a running ingestion, and of nothing else`() {
        val longAgo = now.minus(Duration.ofMinutes(30))
        val running = document(ProcessingStatus.PROCESSING, updatedAt = longAgo)
        val finished = document(ProcessingStatus.COMPLETED, updatedAt = longAgo)

        documentService.recordIngestionProgress(running.id, tenant)
        documentService.recordIngestionProgress(finished.id, tenant)

        val touched = reloaded(running.id)
        assertTrue(touched.updatedAt.isAfter(now.minus(Duration.ofMinutes(1))))
        assertEquals(running.version, touched.version, "a heartbeat is not a change another writer must notice")
        assertEquals(longAgo, reloaded(finished.id).updatedAt)
    }

    @Test
    fun `a burst of progress events writes once`() {
        val running = document(ProcessingStatus.PROCESSING, updatedAt = now.minus(Duration.ofMinutes(30)))

        assertEquals(1, documentRepository.touchProcessing(running.id, tenant, now, now.minus(DocumentService.HEARTBEAT_INTERVAL)))
        assertEquals(0, documentRepository.touchProcessing(running.id, tenant, now.plusSeconds(5), now.plusSeconds(5).minus(DocumentService.HEARTBEAT_INTERVAL)))
        assertEquals(1, documentRepository.touchProcessing(running.id, tenant, now.plusSeconds(31), now.plusSeconds(31).minus(DocumentService.HEARTBEAT_INTERVAL)))
    }

    // ---- Claims -------------------------------------------------------------------------------

    @Test
    fun `the sweeper's claim takes only unfinished documents past the stale window, oldest first`() {
        val old = now.minus(Duration.ofMinutes(30))
        val stuckPending = document(ProcessingStatus.PENDING, updatedAt = old.minusSeconds(60))
        val stuckProcessing = document(ProcessingStatus.PROCESSING, updatedAt = old)
        document(ProcessingStatus.PROCESSING, updatedAt = now)
        document(ProcessingStatus.COMPLETED, updatedAt = old)
        document(ProcessingStatus.FAILED, updatedAt = old)
        document(ProcessingStatus.DELETING, updatedAt = old)

        val claimed = transactions.execute { documentRepository.claimStale(now.minus(Duration.ofMinutes(10)), 10).map { it.id } }

        assertEquals(listOf(stuckPending.id, stuckProcessing.id), claimed)
    }

    @Test
    fun `two workers claiming at the same moment get different rows, and neither waits`() {
        val old = now.minus(Duration.ofMinutes(30))
        val stuck = (1..6).map { document(ProcessingStatus.PROCESSING, updatedAt = old.plusSeconds(it.toLong())).id }
        val tasks = (1..6).map {
            deletionTaskRepository.saveAndFlush(
                DeletionTask(tenantId = tenant, documentId = UUID.randomUUID(), filePath = "p$it", createdAt = old.plusSeconds(it.toLong()))
            ).id
        }
        val firstHolds = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<Pair<List<UUID>, List<UUID>>> {
                transactions.execute {
                    val documents = documentRepository.claimStale(now, 4).map { it.id }
                    val deletions = deletionTaskRepository.claimDue(now, 4).map { it.id }
                    firstHolds.countDown()
                    // Hold the row locks until the second worker has made its claim.
                    check(secondDone.await(20, TimeUnit.SECONDS)) { "the second claim waited for the first" }
                    documents to deletions
                }
            }
            val second = pool.submit<Pair<List<UUID>, List<UUID>>> {
                check(firstHolds.await(20, TimeUnit.SECONDS))
                transactions.execute {
                    (documentRepository.claimStale(now, 4).map { it.id } to deletionTaskRepository.claimDue(now, 4).map { it.id })
                }.also { secondDone.countDown() }
            }
            val (firstDocuments, firstDeletions) = first.get(30, TimeUnit.SECONDS)
            val (secondDocuments, secondDeletions) = second.get(30, TimeUnit.SECONDS)

            assertEquals(stuck.take(4), firstDocuments)
            assertEquals(stuck.drop(4), secondDocuments)
            assertEquals(tasks.take(4), firstDeletions)
            assertEquals(tasks.drop(4), secondDeletions)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a deletion task is due after its back-off and once no worker holds it`() {
        fun task(attempts: Int = 0, lastAttempt: Instant? = null, claimedUntil: Instant? = null, status: DeletionTaskStatus = DeletionTaskStatus.PENDING) =
            deletionTaskRepository.saveAndFlush(
                DeletionTask(
                    tenantId = tenant, documentId = UUID.randomUUID(), filePath = "p", attempts = attempts,
                    lastAttemptAt = lastAttempt, claimedUntil = claimedUntil, taskStatus = status, createdAt = now.minusSeconds(600),
                )
            ).id

        val fresh = task()
        val backedOffLongEnough = task(attempts = 3, lastAttempt = now.minus(Duration.ofMinutes(8)).minusSeconds(1))
        val cappedAtAnHour = task(attempts = 9, lastAttempt = now.minus(Duration.ofMinutes(61)))
        val leaseRanOut = task(claimedUntil = now.minusSeconds(1))
        task(attempts = 3, lastAttempt = now.minus(Duration.ofMinutes(7)))   // back-off is 8 minutes
        task(attempts = 9, lastAttempt = now.minus(Duration.ofMinutes(59)))  // capped at 60, not 512
        task(claimedUntil = now.plusSeconds(60))                             // another worker holds it
        task(status = DeletionTaskStatus.DONE)
        task(status = DeletionTaskStatus.CANCELLED)
        task(status = DeletionTaskStatus.DEAD)

        val due = transactions.execute { deletionTaskRepository.claimDue(now, 50).map { it.id }.toSet() }

        assertEquals(setOf(fresh, backedOffLongEnough, cappedAtAnHour, leaseRanOut), due)
    }

    @Test
    fun `a worker writes its outcome only while it holds the task and the task is still pending`() {
        val held = now.plusSeconds(900)
        fun task(status: DeletionTaskStatus = DeletionTaskStatus.PENDING, claimedUntil: Instant? = held) =
            deletionTaskRepository.saveAndFlush(
                DeletionTask(tenantId = tenant, documentId = UUID.randomUUID(), filePath = "docs/x/original.txt",
                    taskStatus = status, claimedUntil = claimedUntil, createdAt = now)
            )
        fun release(t: DeletionTask) = deletionTaskRepository.release(t.id, held, DeletionTaskStatus.PENDING, true, false, 1, now)

        val mine = task()
        val cancelled = task(status = DeletionTaskStatus.CANCELLED)       // the document was uploaded again
        val takenOver = task(claimedUntil = held.plusSeconds(60))        // another worker's lease

        assertEquals(1, release(mine))
        assertEquals(0, release(cancelled))
        assertEquals(0, release(takenOver))
        assertEquals(0, deletionTaskRepository.renewLease(cancelled.id, held, held.plusSeconds(900)))
        assertEquals(1, deletionTaskRepository.renewLease(takenOver.id, held.plusSeconds(60), held.plusSeconds(900)))

        val after = deletionTaskRepository.findById(mine.id).orElseThrow()
        assertEquals(listOf(true, false), listOf(after.qdrantDone, after.objectStoreDone))
        assertEquals(1, after.attempts)
        assertNull(after.claimedUntil)
        assertEquals(DeletionTaskStatus.CANCELLED, deletionTaskRepository.findById(cancelled.id).orElseThrow().taskStatus)
    }
}
