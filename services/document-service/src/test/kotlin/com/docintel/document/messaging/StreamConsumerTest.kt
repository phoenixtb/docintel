package com.docintel.document.messaging

import com.docintel.document.dto.DocumentResponse
import com.docintel.document.dto.FromPathRequest
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.service.DocumentService
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.*
import io.mockk.impl.annotations.MockK
import io.mockk.junit5.MockKExtension
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Unit tests for stream consumers using MockK — no Spring context required.
 *
 * Tests cover:
 *  - FilesAvailableConsumer: new document, dedup, unreadable payload (dead-lettered), service error (no ack)
 *  - IngestionCompleteConsumer: COMPLETED, FAILED status, unreadable payload (dead-lettered), service error
 */
@ExtendWith(MockKExtension::class)
class StreamConsumerTest {

    @MockK private lateinit var documentService: DocumentService
    @MockK private lateinit var redisTemplate: StringRedisTemplate
    @MockK private lateinit var streamOps: StreamOperations<String, String, String>
    @MockK(relaxed = true) private lateinit var deadLetters: DeadLetters
    @MockK private lateinit var inbox: StreamInbox

    private val objectMapper = jacksonObjectMapper()

    private lateinit var filesConsumer: FilesAvailableConsumer
    private lateinit var ingestionConsumer: IngestionCompleteConsumer

    @BeforeEach
    fun setUp() {
        every { redisTemplate.opsForStream<String, String>() } returns streamOps
        every { streamOps.acknowledge(any(), any(), any<RecordId>()) } returns 1L
        // First delivery unless a test says otherwise: the inbox runs the effect.
        every { inbox.once(any(), any(), any()) } answers { thirdArg<() -> Unit>().invoke(); true }

        filesConsumer = FilesAvailableConsumer(
            documentService = documentService,
            redisTemplate = redisTemplate,
            deadLetters = deadLetters,
            inbox = inbox,
            objectMapper = objectMapper,
            eventSpans = EventSpans(null),
        )
        ingestionConsumer = IngestionCompleteConsumer(
            documentService = documentService,
            redisTemplate = redisTemplate,
            deadLetters = deadLetters,
            inbox = inbox,
            objectMapper = objectMapper,
            eventSpans = EventSpans(null),
        )
    }

    // =========================================================================
    // FilesAvailableConsumer
    // =========================================================================

    @Test
    fun `FilesAvailableConsumer registers a new document, which queues it, and publishes nothing itself`() {
        val docId = UUID.randomUUID()
        val event = FilesAvailableEvent(
            objectPath   = "docs/abc/original.txt",
            contentHash  = "a".repeat(64),
            tenantId     = "test-tenant",
            filename     = "test.txt",
            contentType  = "text/plain",
            fileSize     = 100L
        )
        val message = mockMessage(StreamTopics.FILES_AVAILABLE, event)
        val docResponse = docResponse(docId)

        every { documentService.registerFromPath(any(), any()) } returns Pair(docResponse, false)

        filesConsumer.onMessage(message)

        verify { documentService.registerFromPath(any<FromPathRequest>(), "test-tenant") }
        // Registration moves the document to PROCESSING and stores its event in the same
        // transaction; a second queueing from here would count a second attempt.
        verify(exactly = 0) { documentService.processDocument(any(), any(), any()) }
        verify { streamOps.acknowledge(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    /** Byte-for-byte the shape data-loader publishes (services/data-loader/src/api/main.py). */
    private val dataLoaderPayload = """
        {"objectPath": "docs/abc/original.txt", "contentHash": "${"a".repeat(64)}",
         "tenantId": "alpha", "filename": "hr-1.txt", "contentType": "text/plain",
         "fileSize": 12, "dataSourceId": "${UUID.randomUUID()}", "domainHint": "hr_policy",
         "metadata": {"source_dataset": "hr_policies"}}
    """.trimIndent()

    @Test
    fun `FilesAvailableConsumer carries the data-loader objectPath and domain hint into registration`() {
        val request = slot<FromPathRequest>()
        val docId = UUID.randomUUID()
        every { documentService.registerFromPath(capture(request), any()) } returns Pair(docResponse(docId), false)

        filesConsumer.onMessage(mockRawMessage(StreamTopics.FILES_AVAILABLE, dataLoaderPayload))

        assertEquals("docs/abc/original.txt", request.captured.objectPath)
        assertEquals("hr_policy", request.captured.domainHint)
    }

    @Test
    fun `FilesAvailableConsumer dead-letters a payload still using the retired minioPath field`() {
        val legacy = dataLoaderPayload.replace("\"objectPath\"", "\"minioPath\"")

        val message = mockRawMessage(StreamTopics.FILES_AVAILABLE, legacy)

        filesConsumer.onMessage(message)

        verify(exactly = 0) { documentService.registerFromPath(any(), any()) }
        // DeadLetters copies the entry and acknowledges it; the consumer does neither itself.
        verify { deadLetters.deadLetter(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, message, match { it.startsWith("malformed payload") }) }
        verify(exactly = 0) { streamOps.acknowledge(any(), any(), any<RecordId>()) }
    }

    @Test
    fun `FilesAvailableConsumer acks a document it already knows`() {
        val docId = UUID.randomUUID()
        val event = FilesAvailableEvent(
            objectPath   = "docs/dup/original.txt",
            contentHash = "b".repeat(64),
            tenantId    = "tenant-x",
            filename    = "dup.txt"
        )
        val message = mockMessage(StreamTopics.FILES_AVAILABLE, event)

        every { documentService.registerFromPath(any(), any()) } returns Pair(docResponse(docId), true)

        filesConsumer.onMessage(message)

        verify(exactly = 0) { documentService.processDocument(any(), any(), any()) }
        verify { streamOps.acknowledge(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    @Test
    fun `FilesAvailableConsumer dead-letters an entry without a payload`() {
        val message: MapRecord<String, String, String> = mockk()
        every { message.value } returns emptyMap()
        every { message.id } returns RecordId.of("1-1")

        filesConsumer.onMessage(message)

        verify(exactly = 0) { documentService.registerFromPath(any(), any()) }
        // DeadLetters copies the entry and acknowledges it; the consumer does neither itself.
        verify { deadLetters.deadLetter(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, message, "no payload") }
        verify(exactly = 0) { streamOps.acknowledge(any(), any(), any<RecordId>()) }
    }

    @Test
    fun `FilesAvailableConsumer dead-letters a payload that is not JSON`() {
        val message = mockRawMessage(StreamTopics.FILES_AVAILABLE, "{not-valid-json}")

        filesConsumer.onMessage(message)

        verify(exactly = 0) { documentService.registerFromPath(any(), any()) }
        // DeadLetters copies the entry and acknowledges it; the consumer does neither itself.
        verify { deadLetters.deadLetter(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, message, match { it.startsWith("malformed payload") }) }
        verify(exactly = 0) { streamOps.acknowledge(any(), any(), any<RecordId>()) }
    }

    @Test
    fun `FilesAvailableConsumer should NOT ack when registerFromPath throws`() {
        val event = FilesAvailableEvent(
            objectPath   = "docs/err/original.txt",
            contentHash = "c".repeat(64),
            tenantId    = "tenant-err",
            filename    = "err.txt"
        )
        val message = mockMessage(StreamTopics.FILES_AVAILABLE, event)

        every { documentService.registerFromPath(any(), any()) } throws RuntimeException("DB down")

        filesConsumer.onMessage(message)

        verify(exactly = 0) { streamOps.acknowledge(any(), any(), any<RecordId>()) }
        // A failure that may pass is retried, not dead-lettered.
        verify(exactly = 0) { deadLetters.deadLetter(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `FilesAvailableConsumer acknowledges an entry it processed before without registering again`() {
        every { inbox.once(StreamTopics.FILES_AVAILABLE, any(), any()) } returns false

        filesConsumer.onMessage(mockRawMessage(StreamTopics.FILES_AVAILABLE, dataLoaderPayload))

        verify(exactly = 0) { documentService.registerFromPath(any(), any()) }
        verify { streamOps.acknowledge(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    // =========================================================================
    // IngestionCompleteConsumer
    // =========================================================================

    @Test
    fun `IngestionCompleteConsumer should call markDocumentCompleted on COMPLETED status`() {
        val docId = UUID.randomUUID()
        val event = IngestionCompleteEvent(
            documentId  = docId.toString(),
            tenantId    = "tenant-a",
            chunkCount  = 15,
            domain      = "contracts",
            status      = "COMPLETED"
        )
        val message = mockMessage(StreamTopics.INGESTION_COMPLETE, event)

        every { documentService.markDocumentCompleted(docId, "tenant-a", 15) } returns true

        ingestionConsumer.onMessage(message)

        verify { documentService.markDocumentCompleted(docId, "tenant-a", 15) }
        verify { streamOps.acknowledge(StreamTopics.INGESTION_COMPLETE, IngestionCompleteConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    @Test
    fun `IngestionCompleteConsumer should call markDocumentFailed on FAILED status`() {
        val docId = UUID.randomUUID()
        val event = IngestionCompleteEvent(
            documentId   = docId.toString(),
            tenantId     = "tenant-b",
            chunkCount   = 0,
            domain       = "general",
            status       = "FAILED",
            errorMessage = "pipeline error"
        )
        val message = mockMessage(StreamTopics.INGESTION_COMPLETE, event)

        every { documentService.markDocumentFailed(docId, "tenant-b", "pipeline error") } returns true

        ingestionConsumer.onMessage(message)

        verify { documentService.markDocumentFailed(docId, "tenant-b", "pipeline error") }
        verify { streamOps.acknowledge(StreamTopics.INGESTION_COMPLETE, IngestionCompleteConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    @Test
    fun `IngestionCompleteConsumer dead-letters a payload that is not JSON`() {
        val message = mockRawMessage(StreamTopics.INGESTION_COMPLETE, "{{bad")

        ingestionConsumer.onMessage(message)

        verify(exactly = 0) { documentService.markDocumentCompleted(any(), any(), any()) }
        // DeadLetters copies the entry and acknowledges it; the consumer does neither itself.
        verify { deadLetters.deadLetter(StreamTopics.INGESTION_COMPLETE, IngestionCompleteConsumer.CONSUMER_GROUP, message, match { it.startsWith("malformed payload") }) }
        verify(exactly = 0) { streamOps.acknowledge(any(), any(), any<RecordId>()) }
    }

    @Test
    fun `IngestionCompleteConsumer should NOT ack when markDocumentCompleted throws`() {
        val docId = UUID.randomUUID()
        val event = IngestionCompleteEvent(
            documentId = docId.toString(),
            tenantId   = "tenant-err",
            chunkCount = 5,
            domain     = "general",
            status     = "COMPLETED"
        )
        val message = mockMessage(StreamTopics.INGESTION_COMPLETE, event)

        every { documentService.markDocumentCompleted(any(), any(), any()) } throws RuntimeException("tx error")

        ingestionConsumer.onMessage(message)

        verify(exactly = 0) { streamOps.acknowledge(any(), any(), any<RecordId>()) }
        // A failure that may pass is retried, not dead-lettered.
        verify(exactly = 0) { deadLetters.deadLetter(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `IngestionCompleteConsumer acknowledges an entry it processed before without touching the document`() {
        every { inbox.once(StreamTopics.INGESTION_COMPLETE, any(), any()) } returns false
        val event = IngestionCompleteEvent(
            documentId = UUID.randomUUID().toString(), tenantId = "tenant-a", chunkCount = 3,
            domain = "general", status = "COMPLETED",
        )

        ingestionConsumer.onMessage(mockMessage(StreamTopics.INGESTION_COMPLETE, event))

        verify(exactly = 0) { documentService.markDocumentCompleted(any(), any(), any()) }
        verify { streamOps.acknowledge(StreamTopics.INGESTION_COMPLETE, IngestionCompleteConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun <T : Any> mockMessage(stream: String, event: T): MapRecord<String, String, String> {
        val record: MapRecord<String, String, String> = mockk()
        every { record.value } returns mapOf("payload" to objectMapper.writeValueAsString(event))
        every { record.id } returns RecordId.of("1-1")
        every { record.stream } returns stream
        return record
    }

    // =========================================================================
    // Envelope
    // =========================================================================

    private val trace = "00-${"ab".repeat(16)}-${"cd".repeat(8)}-01"

    @Test
    fun `an entry of a version the consumer does not know is dead-lettered unread, on both streams`() {
        val files = mockRawMessage(StreamTopics.FILES_AVAILABLE, dataLoaderPayload, mapOf("v" to "2"))
        val result = mockRawMessage(StreamTopics.INGESTION_COMPLETE, "{}", mapOf("v" to "next"))

        filesConsumer.onMessage(files)
        ingestionConsumer.onMessage(result)

        verify { deadLetters.deadLetter(StreamTopics.FILES_AVAILABLE, FilesAvailableConsumer.CONSUMER_GROUP, files, "unsupported version: 2") }
        verify { deadLetters.deadLetter(StreamTopics.INGESTION_COMPLETE, IngestionCompleteConsumer.CONSUMER_GROUP, result, "unsupported version: next") }
        verify(exactly = 0) { documentService.registerFromPath(any(), any()) }
        verify(exactly = 0) { inbox.once(any(), any(), any()) }
    }

    @Test
    fun `the event id is what the inbox remembers, the entry id when the entry has none`() {
        every { documentService.registerFromPath(any(), any()) } returns Pair(docResponse(UUID.randomUUID()), false)

        filesConsumer.onMessage(mockRawMessage(StreamTopics.FILES_AVAILABLE, dataLoaderPayload, mapOf("v" to "1", "id" to "event-7")))
        filesConsumer.onMessage(mockRawMessage(StreamTopics.FILES_AVAILABLE, dataLoaderPayload))

        verifyOrder {
            inbox.once(StreamTopics.FILES_AVAILABLE, "event-7", any())
            inbox.once(StreamTopics.FILES_AVAILABLE, "1-2", any())
        }
    }

    @Test
    fun `a registration runs under the trace of its entry and the thread is left without one`() {
        var during: String? = null
        every { documentService.registerFromPath(any(), any()) } answers {
            during = EventTrace.current()
            Pair(docResponse(UUID.randomUUID()), false)
        }

        filesConsumer.onMessage(mockRawMessage(StreamTopics.FILES_AVAILABLE, dataLoaderPayload, mapOf("traceparent" to trace)))

        assertEquals(trace, during)
        assertEquals(null, EventTrace.current())
    }

    @Test
    fun `IngestionCompleteConsumer passes the attempt the result names`() {
        val docId = UUID.randomUUID()
        val attemptId = UUID.randomUUID()
        val raw = """{"documentId":"$docId","tenantId":"tenant-a","chunkCount":3,"domain":"hr","status":"COMPLETED","attemptId":"$attemptId"}"""
        every { documentService.markDocumentCompleted(docId, "tenant-a", 3, attemptId) } returns false

        ingestionConsumer.onMessage(mockRawMessage(StreamTopics.INGESTION_COMPLETE, raw))

        verify { documentService.markDocumentCompleted(docId, "tenant-a", 3, attemptId) }
        // Out of date is an answer, not a failure: acknowledged.
        verify { streamOps.acknowledge(StreamTopics.INGESTION_COMPLETE, IngestionCompleteConsumer.CONSUMER_GROUP, any<RecordId>()) }
    }

    private fun mockRawMessage(
        stream: String,
        raw: String,
        envelope: Map<String, String> = emptyMap(),
    ): MapRecord<String, String, String> {
        val record: MapRecord<String, String, String> = mockk()
        every { record.value } returns envelope + ("payload" to raw)
        every { record.id } returns RecordId.of("1-2")
        every { record.stream } returns stream
        return record
    }

    private fun docResponse(id: UUID) = DocumentResponse(
        id          = id,
        filename    = "test.txt",
        contentType = "text/plain",
        fileSize    = 100L,
        chunkCount  = 0,
        status      = ProcessingStatus.PENDING,
        metadata    = emptyMap(),
        acl         = com.docintel.document.dto.DocumentAclDto("internal", emptyList(), emptyList()),
        createdAt   = Instant.now(),
        updatedAt   = Instant.now()
    )
}
