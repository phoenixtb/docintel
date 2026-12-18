package com.docintel.document.messaging

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.config.OutboxProperties
import com.docintel.document.dto.FromPathRequest
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.OutboxRepository
import com.docintel.document.scheduler.DeletionTaskWorker
import com.docintel.document.scheduler.PendingDocumentSweeper
import com.docintel.document.service.DocumentService
import com.docintel.document.service.StorageService
import com.docintel.document.service.VectorStoreClient
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import com.ninjasquad.springmockk.SpykBean
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.data.redis.RedisProperties
import org.springframework.data.domain.Range
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The outbox against a real PostgreSQL, Redis and object store: an event exists exactly when
 * its state change committed, the relay delivers and removes it, and a failed publish waits.
 *
 * Scheduled jobs are off in tests and the relay's wake-up executor is a mock, so nothing relays
 * behind the test's back: the after-commit wake-up is observed as a submitted task, and the
 * test runs the relay itself. The clock is the test's
 * too: back-off and the relay's pause are passed by moving it, never by waiting.
 */
class OutboxIntegrationTest : BaseIntegrationTest() {

    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var deletionTaskRepository: DeletionTaskRepository
    @Autowired private lateinit var outboxRepository: OutboxRepository
    @Autowired private lateinit var relay: OutboxRelay
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var transactions: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var redisProperties: RedisProperties
    @Autowired private lateinit var outboxProperties: OutboxProperties

    @SpykBean private lateinit var streamPublisher: DocumentStreamPublisher
    @SpykBean private lateinit var storageService: StorageService
    @MockkBean(name = "outboxWakeUpExecutor", relaxed = true) private lateinit var wakeUpExecutor: ExecutorService
    @MockkBean private lateinit var clock: Clock
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker
    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var pendingDocumentSweeper: PendingDocumentSweeper

    private val tenant = "outbox-tenant"

    /** One clock for the whole class: the relay is a singleton and remembers its pause. */
    private companion object {
        var now: Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)
    }

    private fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    @BeforeEach
    fun clean() {
        clearMocks(streamPublisher, storageService, wakeUpExecutor, answers = true, recordedCalls = true)
        every { clock.instant() } answers { now }
        every { clock.zone } returns ZoneOffset.UTC
        advance(Duration.ofHours(1))  // past any pause or back-off an earlier test left behind
        outboxRepository.deleteAllInBatch()
        deletionTaskRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        redis.delete(StreamTopics.DOCUMENTS_READY)
    }

    /** The mock executor runs nothing: run what was queued, or the relay keeps waiting for it. */
    @AfterEach
    fun runQueuedWakeUps() {
        val queued = mutableListOf<Runnable>()
        verify(atLeast = 0) { wakeUpExecutor.execute(capture(queued)) }
        queued.forEach { it.run() }
    }

    private fun upload(content: String) = documentService.uploadDocument(
        MockMultipartFile("file", "note.txt", "text/plain", content.toByteArray()), tenant, emptyMap(), "hr_policy",
    ).first

    private fun register(hash: String) = documentService.registerFromPath(
        FromPathRequest(objectPath = "docs/$hash/original.txt", contentHash = hash, filename = "loaded.txt"), tenant,
    ).first

    private fun published(): List<DocumentReadyEvent> =
        redis.opsForStream<String, String>().range(StreamTopics.DOCUMENTS_READY, Range.unbounded<String>())!!
            .map { objectMapper.readValue(it.value.getValue("payload"), DocumentReadyEvent::class.java) }

    // ---- Envelope -------------------------------------------------------------------------------

    @Test
    fun `the published entry carries the outbox row's id, time and trace, and names the document's attempt`() {
        val doc = upload("envelope")
        val row = transactions.execute { outboxRepository.findAll().single() }!!
        assertTrue(EventTrace.traceIdOf(row.traceparent!!) != null, "an upload starts a trace")

        relay.relay()

        val entry = redis.opsForStream<String, String>().range(StreamTopics.DOCUMENTS_READY, Range.unbounded<String>())!!.single()
        assertEquals("1", entry.value["v"])
        assertEquals(row.id.toString(), entry.value["id"])
        assertEquals(row.createdAt, Instant.parse(entry.value.getValue("occurredAt")))
        assertEquals(row.traceparent, entry.value["traceparent"])
        val attempt = documentRepository.findById(doc.id).orElseThrow().ingestAttemptId
        assertEquals(attempt.toString(), published().single().attemptId)
    }

    @Test
    fun `queueing an unfinished document again publishes the same attempt, starting it over a new one`() {
        val doc = upload("same run")
        relay.relay()
        documentService.processDocument(doc.id, tenant)  // the sweeper
        relay.relay()
        val (first, again) = published().map { it.attemptId }
        assertEquals(first, again)

        assertTrue(documentService.markDocumentFailed(doc.id, tenant, "parser crashed", UUID.fromString(first)))
        upload("same run")  // the same content over a failed document
        relay.relay()

        assertTrue(published().last().attemptId != first)
    }

    @Test
    fun `a reprocess while the document is being ingested publishes a new attempt with the requested hint`() {
        val doc = upload("reprocessed early")  // its event says hr_policy
        relay.relay()
        val first = published().single().attemptId

        documentService.reprocessDocument(doc.id, tenant, "contracts")
        relay.relay()

        val again = published().last()
        assertTrue(again.attemptId != first)
        assertEquals("contracts", again.domainHint)
        assertEquals(again.attemptId, documentRepository.findById(doc.id).orElseThrow().ingestAttemptId.toString())
    }

    @Test
    fun `a reprocess before the first event was relayed replaces it, so only the new run is published`() {
        val doc = upload("reprocessed before relay")  // its event says hr_policy
        val first = documentRepository.findById(doc.id).orElseThrow().ingestAttemptId

        documentService.reprocessDocument(doc.id, tenant, "contracts")
        relay.relay()

        val only = published().single()
        assertEquals("contracts", only.domainHint)
        assertTrue(only.attemptId != first.toString())
        assertEquals(only.attemptId, documentRepository.findById(doc.id).orElseThrow().ingestAttemptId.toString())
    }

    @Test
    fun `the sweeper queues a reprocessed run again with the hint the reprocess asked for, and keeps the run`() {
        val doc = upload("swept after reprocess")  // its event says hr_policy; nothing is stored
        documentService.reprocessDocument(doc.id, tenant, "contracts")
        relay.relay()

        documentService.processDocument(doc.id, tenant)  // the sweeper: no hint of its own
        relay.relay()

        val (reprocessed, swept) = published().takeLast(2)
        assertEquals("contracts", swept.domainHint)
        assertEquals(reprocessed.attemptId, swept.attemptId)
    }

    @Test
    fun `a reprocess with no hint forgets the stored one, so a later sweep queues with auto`() {
        val doc = upload("hint dropped")
        documentService.reprocessDocument(doc.id, tenant, "contracts")
        documentService.reprocessDocument(doc.id, tenant)

        documentService.processDocument(doc.id, tenant)  // the sweeper
        relay.relay()

        assertEquals("auto", published().last().domainHint)
        assertTrue(DocumentService.DOMAIN_HINT_KEY !in documentRepository.findById(doc.id).orElseThrow().metadata)
    }

    @Test
    fun `a sweep that waited for a reprocess to commit queues with the hint and metadata it committed`() {
        val doc = upload("raced")
        relay.relay()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // What a reprocess does to the row, held open: the lock and the new hint.
            val reprocess = pool.submit {
                transactions.execute {
                    val row = documentRepository.findForUpdate(doc.id, tenant)!!
                    row.metadata = row.metadata + (DocumentService.DOMAIN_HINT_KEY to "contracts")
                    documentRepository.save(row)
                    holding.countDown()
                    assertTrue(release.await(30, TimeUnit.SECONDS))
                }
            }
            assertTrue(holding.await(30, TimeUnit.SECONDS))
            val sweep = pool.submit { documentService.processDocument(doc.id, tenant) }
            awaitSessionWaitingForLock()
            release.countDown()
            reprocess.get(30, TimeUnit.SECONDS)
            sweep.get(30, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        relay.relay()

        val swept = published().last()
        assertEquals("contracts", swept.domainHint)
        assertEquals("contracts", swept.metadata[DocumentService.DOMAIN_HINT_KEY])
    }

    /** Until PostgreSQL reports a session blocked on a lock: the sweep has reached its update. */
    private fun awaitSessionWaitingForLock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java) == 0) {
            check(System.nanoTime() < deadline) { "no session waited for the row lock" }
            Thread.onSpinWait()
        }
    }

    @Test
    fun `an event queued while a stream entry is handled continues that entry's trace`() {
        val trace = "00-${"12".repeat(16)}-${"34".repeat(8)}-01"
        val hash = "e4".repeat(32)

        EventTrace.under(trace) {
            documentService.registerFromPath(
                FromPathRequest(contentHash = hash, objectPath = "docs/$hash/original.txt", filename = "traced.txt"), tenant,
            )
        }

        assertEquals(trace, transactions.execute { outboxRepository.findAll().single() }!!.traceparent)
    }

    // ---- Upload ---------------------------------------------------------------------------------

    @Test
    fun `an upload stores the file with no transaction open, then registers and queues in one`() {
        var transactionDuringPut: Boolean? = null
        every { storageService.storeFile(any(), any(), any()) } answers {
            transactionDuringPut = TransactionSynchronizationManager.isActualTransactionActive()
            callOriginal()
        }

        val document = upload("stored outside the transaction")

        assertEquals(false, transactionDuringPut)
        assertEquals(ProcessingStatus.PROCESSING, document.status)
        val event = outboxRepository.findAll().single()
        assertEquals(listOf(StreamTopics.DOCUMENTS_READY, document.id, tenant), listOf(event.topic, event.aggregateId, event.tenantId))
        assertEquals(emptyList<DocumentReadyEvent>(), published())  // nothing on the stream before the relay ran
    }

    @Test
    fun `an upload whose file cannot be stored registers nothing and queues nothing`() {
        every { storageService.storeFile(any(), any(), any()) } throws IllegalStateException("object store down")

        assertThrows(IllegalStateException::class.java) { upload("never stored") }

        assertEquals(0, documentRepository.count())
        assertEquals(0, outboxRepository.count())
    }

    @Test
    fun `the relay is woken after the commit, and not for a change that rolled back`() {
        val document = upload("wakes the relay")
        val second = upload("commits while the first wake-up is still queued")
        val wakeUp = slot<Runnable>()
        // One wake-up for both commits: a burst of uploads does not flood the scheduler.
        verify(exactly = 1) { wakeUpExecutor.execute(capture(wakeUp)) }

        wakeUp.captured.run()

        assertEquals(setOf(document.id.toString(), second.id.toString()), published().map { it.documentId }.toSet())
        upload("after the wake-up ran")
        verify(exactly = 2) { wakeUpExecutor.execute(any()) }

        wakeUp.captured.run()
        clearMocks(wakeUpExecutor, answers = false, recordedCalls = true)
        val hash = "ab".repeat(32)
        assertThrows(IllegalStateException::class.java) {
            transactions.execute {
                register(hash)
                error("the request fails after queueing")
            }
        }
        verify(exactly = 0) { wakeUpExecutor.execute(any()) }
    }

    // ---- Atomicity ------------------------------------------------------------------------------

    @Test
    fun `a rolled back queueing leaves neither the status change nor the event`() {
        val hash = "cd".repeat(32)
        assertThrows(IllegalStateException::class.java) {
            transactions.execute {
                register(hash)
                error("the request fails after queueing")
            }
        }

        assertEquals(0, documentRepository.count())
        assertEquals(0, outboxRepository.count())
    }

    @Test
    fun `an event cannot be added outside a transaction`() {
        assertThrows(IllegalTransactionStateException::class.java) {
            outboxRepository.add(UUID.randomUUID(), tenant, StreamTopics.DOCUMENTS_READY, UUID.randomUUID(), "{}", now, null)
        }
    }

    @Test
    fun `queueing a document again replaces its waiting event, and deleting it drops the event`() {
        val document = register("ef".repeat(32))
        val first = outboxRepository.findAll().single().id

        documentService.processDocument(document.id, tenant, "contracts")  // queued again during a Redis outage; the hint tells the events apart

        val second = outboxRepository.findAll().single()
        assertTrue(second.id != first)
        assertEquals("contracts", objectMapper.readValue(second.payload, DocumentReadyEvent::class.java).domainHint)

        assertTrue(documentService.markForDeletion(document.id, tenant))

        assertEquals(0, outboxRepository.count())
    }

    // ---- Relay ----------------------------------------------------------------------------------

    @Test
    fun `every Redis command of the service is bounded, so a publish against a dead Redis fails within the lease`() {
        assertEquals(Duration.ofSeconds(5), redisProperties.timeout)
        assertEquals(Duration.ofSeconds(2), redisProperties.connectTimeout)
        assertTrue(redisProperties.timeout < outboxProperties.lease)
    }

    @Test
    fun `the relay puts a waiting event on the stream as it was stored and removes it`() {
        val document = register("12".repeat(32))

        relay.relay()

        val event = published().single()
        assertEquals(document.id.toString(), event.documentId)
        assertEquals(listOf(tenant, "docintel-$tenant", "docs/${"12".repeat(32)}/original.txt", "loaded.txt"),
            listOf(event.tenantId, event.bucket, event.objectPath, event.filename))
        assertEquals(0, outboxRepository.count())

        relay.relay()
        assertEquals(1, published().size)  // nothing left to publish twice
    }

    @Test
    fun `a publish that fails keeps the event and the document, and is retried after the back-off`() {
        val document = register("34".repeat(32))
        every { streamPublisher.publish(any(), any(), any()) } throws IllegalStateException("Redis is down")

        relay.relay()

        val waiting = outboxRepository.findAll().single()
        assertEquals(listOf(1, now, null), listOf(waiting.attempts, waiting.lastAttemptAt, waiting.claimedUntil))
        assertEquals(ProcessingStatus.PROCESSING, documentRepository.findById(document.id).orElseThrow().status)

        // Redis is back at once, but neither the row's back-off nor the relay's pause is over.
        clearMocks(streamPublisher, answers = true, recordedCalls = true)
        advance(Duration.ofMillis(1500))
        relay.relay()
        verify(exactly = 0) { streamPublisher.publish(any(), any(), any()) }

        advance(Duration.ofSeconds(1))
        relay.relay()

        assertEquals(listOf(document.id.toString()), published().map { it.documentId })
        assertEquals(0, outboxRepository.count())
    }

    @Test
    fun `a pass ends at its first failed publish and gives the rest of the batch back untouched`() {
        listOf("a1", "a2", "a3").forEach { register(it.repeat(32)); advance(Duration.ofMillis(10)) }
        every { streamPublisher.publish(any(), any(), any()) } throws IllegalStateException("Redis is down")

        relay.relay()

        // One timeout, not one per waiting event; nothing stays claimed.
        verify(exactly = 1) { streamPublisher.publish(any(), any(), any()) }
        val rows = outboxRepository.findAll().sortedBy { it.createdAt }
        assertEquals(listOf(1, 0, 0), rows.map { it.attempts })
        assertTrue(rows.all { it.claimedUntil == null })

        // The pause grows with consecutive failed passes: 2 s, then 4 s.
        advance(Duration.ofSeconds(2))
        relay.relay()
        verify(exactly = 2) { streamPublisher.publish(any(), any(), any()) }
        advance(Duration.ofSeconds(2))
        relay.relay()
        verify(exactly = 2) { streamPublisher.publish(any(), any(), any()) }

        clearMocks(streamPublisher, answers = true, recordedCalls = true)
        advance(Duration.ofMinutes(2))
        relay.relay()
        assertEquals(3, published().size)
        assertEquals(0, outboxRepository.count())
    }

    @Test
    fun `the sweeper leaves alone a document whose event has not left the outbox`() {
        val document = register("b1".repeat(32))
        advance(Duration.ofHours(2))  // a long Redis outage: untouched for far longer than the stale window

        val whileWaiting = transactions.execute { documentRepository.claimStale(now.minus(Duration.ofMinutes(10)), 10).map { it.id } }
        relay.relay()
        val oncePublished = transactions.execute { documentRepository.claimStale(now.minus(Duration.ofMinutes(10)), 10).map { it.id } }

        assertEquals(emptyList<UUID>(), whileWaiting)
        assertEquals(listOf(document.id), oncePublished)
        assertEquals(1, documentRepository.findById(document.id).orElseThrow().ingestAttempts)
    }

    @Test
    fun `a completed document and a tenant's deleted documents lose their waiting events`() {
        val finished = register("c1".repeat(32))
        register("c2".repeat(32))
        register("c3".repeat(32))
        coEvery { vectorStoreClient.deleteTenantVectors(tenant) } returns true

        assertTrue(documentService.markDocumentCompleted(finished.id, tenant, chunkCount = 3))
        assertEquals(2, outboxRepository.count())

        assertEquals(3, documentService.deleteAllDocuments(tenant))
        assertEquals(0, outboxRepository.count())
    }

    @Test
    fun `with Redis unreachable an upload still succeeds and its event is published once Redis answers again`() {
        val docker = BaseIntegrationTest.redis.dockerClient
        val redisId = BaseIntegrationTest.redis.containerId
        docker.pauseContainerCmd(redisId).exec()
        val document = try {
            val uploaded = upload("uploaded while Redis is away")
            relay.relay()  // times out against the paused Redis after the command timeout

            val waiting = outboxRepository.findAll().single()
            assertEquals(listOf(uploaded.id, 1), listOf(waiting.aggregateId, waiting.attempts))
            assertEquals(ProcessingStatus.PROCESSING, documentRepository.findById(uploaded.id).orElseThrow().status)
            uploaded
        } finally {
            docker.unpauseContainerCmd(redisId).exec()
        }

        advance(Duration.ofMinutes(1))  // past the back-off and the relay's pause
        relay.relay()

        assertEquals(0, outboxRepository.count())
        // At least once: the command that timed out may still have reached Redis when it woke.
        val delivered = published().map { it.documentId }
        assertTrue(delivered.isNotEmpty() && delivered.all { it == document.id.toString() }, "delivered: $delivered")
    }

    @Test
    fun `an event is removed or marked failed only by the relay that holds it`() {
        register("56".repeat(32))
        val event = outboxRepository.findAll().single()
        val mine = now.plusSeconds(60).truncatedTo(ChronoUnit.MILLIS)
        transactions.execute { outboxRepository.lease(listOf(event.id), mine) }
        val another = mine.plusSeconds(60)

        assertEquals(0, outboxRepository.removePublished(event.id, another))
        assertEquals(0, outboxRepository.recordFailure(event.id, another, now))
        transactions.execute {
            assertEquals(emptyList<UUID>(), outboxRepository.findDueForUpdate(now, 10).map { it.id })  // held
        }
        assertEquals(1, outboxRepository.removePublished(event.id, mine))
    }

    @Test
    fun `two relays claiming at the same moment get different events, and neither waits`() {
        val ids = (1..6).map { i ->
            val id = UUID.randomUUID()
            transactions.execute {
                outboxRepository.add(id, tenant, StreamTopics.DOCUMENTS_READY, UUID.randomUUID(), "{}", now.minusSeconds(60L - i), null)
            }
            id
        }
        val now = now
        val firstHolds = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<List<UUID>> {
                transactions.execute {
                    val claimed = outboxRepository.findDueForUpdate(now, 4).map { it.id }
                    firstHolds.countDown()
                    // Hold the row locks until the second relay has made its claim.
                    check(secondDone.await(20, TimeUnit.SECONDS)) { "the second claim waited for the first" }
                    claimed
                }
            }
            val second = pool.submit<List<UUID>> {
                check(firstHolds.await(20, TimeUnit.SECONDS))
                transactions.execute { outboxRepository.findDueForUpdate(now, 4).map { it.id } }.also { secondDone.countDown() }
            }

            assertEquals(ids.take(4), first.get(30, TimeUnit.SECONDS))
            assertEquals(ids.drop(4), second.get(30, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }
}
