package com.docintel.document.messaging

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.config.StreamProperties
import com.docintel.document.dto.FromPathRequest
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.StreamInboxRepository
import com.docintel.document.service.DocumentService
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * The inbox against a real PostgreSQL: the effect of a stream entry happens once however often
 * the entry is delivered, and a failed effect leaves the entry free to be tried again.
 */
class StreamInboxIntegrationTest : BaseIntegrationTest() {

    @Autowired private lateinit var inbox: StreamInbox
    @Autowired private lateinit var repository: StreamInboxRepository
    @Autowired private lateinit var transactions: TransactionTemplate
    @Autowired private lateinit var filesConsumer: FilesAvailableConsumer
    @Autowired private lateinit var ingestionConsumer: IngestionCompleteConsumer
    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var objectMapper: ObjectMapper

    private val stream = "test.inbox.${UUID.randomUUID()}"
    private val tenant = "inbox-${UUID.randomUUID().toString().take(8)}"

    companion object {
        private val sequence = AtomicLong(System.currentTimeMillis())
        fun entryId(): String = "${sequence.incrementAndGet()}-0"
    }

    @Test
    fun `two entries carrying one event id are one event, two without an id are two`() {
        fun entry(entryId: String, vararg fields: Pair<String, String>) =
            StreamRecords.newRecord().`in`(stream).withId(RecordId.of(entryId)).ofMap(mapOf(*fields, "payload" to "{}"))
        val eventId = "event-${entryId()}"
        val first = entry(entryId(), "id" to eventId)
        val republished = entry(entryId(), "id" to eventId)
        val plain = entry(entryId())
        val alsoPlain = entry(entryId())
        var runs = 0

        for (record in listOf(first, republished, plain, alsoPlain)) {
            inbox.once(stream, StreamInbox.keyOf(record, EventEnvelope.of(record))) { runs++ }
        }

        assertEquals(3, runs)
    }

    @Test
    fun `the effect of an entry runs on its first delivery only`() {
        val id = entryId()
        var runs = 0

        assertTrue(inbox.once(stream, id) { runs++ })
        assertFalse(inbox.once(stream, id) { runs++ })

        assertEquals(1, runs)
    }

    @Test
    fun `the same entry id on another stream is another entry`() {
        val id = entryId()

        assertTrue(inbox.once(stream, id) {})
        assertTrue(inbox.once("$stream.other", id) {})
    }

    @Test
    fun `an effect that fails leaves the entry unrecorded, so its redelivery runs`() {
        val id = entryId()

        assertThrows(IllegalStateException::class.java) { inbox.once(stream, id) { throw IllegalStateException("database blip") } }

        var ran = false
        assertTrue(inbox.once(stream, id) { ran = true })
        assertTrue(ran)
    }

    @Test
    fun `an effect that wrote and then failed leaves neither its rows nor the inbox record`() {
        val id = entryId()
        val hash = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val request = FromPathRequest(objectPath = "docs/$hash/original.txt", contentHash = hash, filename = "loaded.txt")

        assertThrows(IllegalStateException::class.java) {
            inbox.once(stream, id) {
                documentService.registerFromPath(request, tenant)
                throw IllegalStateException("failed after writing")
            }
        }

        assertTrue(documentRepository.findAll().none { it.tenantId == tenant }, "the registration rolled back with the record")
        assertTrue(inbox.once(stream, id) { documentService.registerFromPath(request, tenant) })
        assertEquals(1, documentRepository.findAll().count { it.tenantId == tenant })
    }

    @Test
    fun `an entry cannot be recorded outside a transaction`() {
        assertThrows(IllegalTransactionStateException::class.java) { repository.record(stream, entryId(), Instant.now()) }
    }

    @Test
    fun `entries processed before the retention are forgotten, later ones kept`() {
        val now = Instant.parse("2026-12-16T10:00:00Z")
        val old = entryId()
        val recent = entryId()
        transactions.executeWithoutResult {
            repository.record(stream, old, now.minus(Duration.ofDays(8)))
            repository.record(stream, recent, now.minus(Duration.ofDays(6)))
        }
        val purging = StreamInbox(repository, transactions, StreamProperties(), Clock.fixed(now, ZoneOffset.UTC))

        purging.purge()

        assertTrue(inbox.once(stream, old) {}, "forgotten: would run again")
        assertFalse(inbox.once(stream, recent) {}, "still remembered")
    }

    @Test
    fun `a redelivered files-available entry does not register again a document that failed meanwhile`() {
        val hash = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val entry = record(
            StreamTopics.FILES_AVAILABLE,
            FilesAvailableEvent(objectPath = "docs/$hash/original.txt", contentHash = hash, tenantId = tenant, filename = "loaded.txt"),
        )

        filesConsumer.onMessage(entry)
        val document = documentRepository.findAll().single { it.tenantId == tenant }
        assertEquals(ProcessingStatus.PROCESSING, document.status)
        assertTrue(documentService.markDocumentFailed(document.id, tenant, "parser crashed"))

        filesConsumer.onMessage(entry) // the acknowledgement was lost: the same entry again

        assertEquals(ProcessingStatus.FAILED, documentRepository.findById(document.id).get().status)
    }

    @Test
    fun `a redelivered completion does not complete a document that was queued again meanwhile`() {
        val hash = UUID.randomUUID().toString().replace("-", "").repeat(2)
        filesConsumer.onMessage(
            record(
                StreamTopics.FILES_AVAILABLE,
                FilesAvailableEvent(objectPath = "docs/$hash/original.txt", contentHash = hash, tenantId = tenant, filename = "loaded.txt"),
            )
        )
        val document = documentRepository.findAll().single { it.tenantId == tenant }
        val completion = record(
            StreamTopics.INGESTION_COMPLETE,
            IngestionCompleteEvent(documentId = document.id.toString(), tenantId = tenant, chunkCount = 4, domain = "general", status = "COMPLETED"),
        )
        ingestionConsumer.onMessage(completion)
        assertEquals(ProcessingStatus.COMPLETED, documentRepository.findById(document.id).get().status)
        documentService.reprocessDocument(document.id, tenant)
        val queuedAgain = documentRepository.findById(document.id).get().status

        ingestionConsumer.onMessage(completion) // the first attempt's completion, delivered again

        assertEquals(queuedAgain, documentRepository.findById(document.id).get().status)
        assertTrue(queuedAgain != ProcessingStatus.COMPLETED)
    }

    private fun <T : Any> record(topic: String, event: T): MapRecord<String, String, String> =
        StreamRecords.newRecord().`in`(topic).withId(entryId())
            .ofMap(mapOf("payload" to objectMapper.writeValueAsString(event)))
}
