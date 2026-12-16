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
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import com.ninjasquad.springmockk.SpykBean
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.data.redis.RedisProperties
import org.springframework.data.domain.Range
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.scheduling.TaskScheduler
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The outbox against a real PostgreSQL, Redis and object store: an event exists exactly when
 * its state change committed, the relay delivers and removes it, and a failed publish waits.
 *
 * The scheduler is a mock, so nothing relays behind the test's back: the after-commit wake-up
 * is observed as a scheduled task, and the test runs the relay itself.
 */
class OutboxIntegrationTest : BaseIntegrationTest() {

    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var deletionTaskRepository: DeletionTaskRepository
    @Autowired private lateinit var outboxRepository: OutboxRepository
    @Autowired private lateinit var relay: OutboxRelay
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var transactions: TransactionTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var redisProperties: RedisProperties
    @Autowired private lateinit var outboxProperties: OutboxProperties

    @SpykBean private lateinit var streamPublisher: DocumentStreamPublisher
    @SpykBean private lateinit var storageService: StorageService
    @MockkBean(relaxed = true) private lateinit var taskScheduler: TaskScheduler
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker
    @MockkBean(relaxed = true) private lateinit var pendingDocumentSweeper: PendingDocumentSweeper

    private val tenant = "outbox-tenant"

    @BeforeEach
    fun clean() {
        clearMocks(streamPublisher, storageService, taskScheduler, answers = true, recordedCalls = true)
        outboxRepository.deleteAllInBatch()
        deletionTaskRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        redis.delete(StreamTopics.DOCUMENTS_READY)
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
        val wakeUp = slot<Runnable>()
        verify(exactly = 1) { taskScheduler.schedule(capture(wakeUp), any<Instant>()) }

        wakeUp.captured.run()

        assertEquals(listOf(document.id.toString()), published().map { it.documentId })

        clearMocks(taskScheduler, answers = false, recordedCalls = true)
        val hash = "ab".repeat(32)
        assertThrows(IllegalStateException::class.java) {
            transactions.execute {
                register(hash)
                error("the request fails after queueing")
            }
        }
        verify(exactly = 0) { taskScheduler.schedule(any<Runnable>(), any<Instant>()) }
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
            outboxRepository.add(UUID.randomUUID(), tenant, StreamTopics.DOCUMENTS_READY, UUID.randomUUID(), "{}", Instant.now())
        }
    }

    @Test
    fun `queueing a document again replaces its waiting event, and deleting it drops the event`() {
        val document = register("ef".repeat(32))
        val first = outboxRepository.findAll().single().id

        documentService.processDocument(document.id, tenant, "contracts")  // the sweeper, during a Redis outage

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
    fun `a publish that fails keeps the event and the document, and is due again after the back-off`() {
        val document = register("34".repeat(32))
        every { streamPublisher.publish(any(), any()) } throws IllegalStateException("Redis is down")

        relay.relay()

        val waiting = outboxRepository.findAll().single()
        assertEquals(1, waiting.attempts)
        assertNotNull(waiting.lastAttemptAt)
        assertNull(waiting.claimedUntil)
        assertEquals(ProcessingStatus.PROCESSING, documentRepository.findById(document.id).orElseThrow().status)
        val failedAt = waiting.lastAttemptAt!!
        transactions.execute {
            assertEquals(emptyList<UUID>(), outboxRepository.findDueForUpdate(failedAt.plusMillis(1500), 10).map { it.id })
            assertEquals(listOf(waiting.id), outboxRepository.findDueForUpdate(failedAt.plusMillis(2500), 10).map { it.id })
        }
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

        // Move the failed attempt into the past instead of waiting out its back-off.
        jdbc.update("UPDATE document_outbox SET last_attempt_at = last_attempt_at - interval '1 minute'")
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
        val mine = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MILLIS)
        transactions.execute { outboxRepository.lease(listOf(event.id), mine) }
        val another = mine.plusSeconds(60)

        assertEquals(0, outboxRepository.removePublished(event.id, another))
        assertEquals(0, outboxRepository.recordFailure(event.id, another, Instant.now()))
        transactions.execute {
            assertEquals(emptyList<UUID>(), outboxRepository.findDueForUpdate(Instant.now(), 10).map { it.id })  // held
        }
        assertEquals(1, outboxRepository.removePublished(event.id, mine))
    }

    @Test
    fun `two relays claiming at the same moment get different events, and neither waits`() {
        val ids = (1..6).map { i ->
            val id = UUID.randomUUID()
            transactions.execute {
                outboxRepository.add(id, tenant, StreamTopics.DOCUMENTS_READY, UUID.randomUUID(), "{}", Instant.now().minusSeconds(60L - i))
            }
            id
        }
        val now = Instant.now()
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
