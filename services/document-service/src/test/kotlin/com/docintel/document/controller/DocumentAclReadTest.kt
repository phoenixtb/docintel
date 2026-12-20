package com.docintel.document.controller

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.domain.AclSubject
import com.docintel.document.domain.Classification
import com.docintel.document.domain.DocumentAcl
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.messaging.DocumentProgressConsumer
import com.docintel.document.messaging.DocumentStreamPublisher
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.OutboxRepository
import com.docintel.document.scheduler.DeletionTaskWorker
import com.docintel.document.service.DocumentService
import com.docintel.document.service.StorageService
import com.docintel.document.service.VectorStoreClient
import com.docintel.document.sse.DocumentStatusEvent
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import com.ninjasquad.springmockk.SpykBean
import io.mockk.clearMocks
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A document its ACL does not let the caller read is, to that caller, not there: not in the
 * list or its total, not by id, not its chunks, not its status events, and not as the answer
 * to uploading the same bytes. [DocumentAcl.permits] is the rule and the oracle; the list is
 * the same rule as a query predicate and must agree with it for every reader.
 *
 * Filters are off, so the identity headers here stand for the verified ones.
 */
@AutoConfigureMockMvc(addFilters = false)
class DocumentAclReadTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var chunkRepository: ChunkRepository
    @Autowired private lateinit var outboxRepository: OutboxRepository
    @Autowired private lateinit var events: ApplicationEventPublisher
    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var progressConsumer: DocumentProgressConsumer

    @SpykBean private lateinit var storageService: StorageService

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var documentStreamPublisher: DocumentStreamPublisher
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker
    @MockkBean(name = "outboxWakeUpExecutor", relaxed = true) private lateinit var wakeUpExecutor: ExecutorService

    private val tenant = "acl-read-tenant"

    private data class Reader(val role: String?, val clearance: String?, val userId: String?) {
        val subject get() = AclSubject(role, Classification.ofWire(clearance), userId)
        override fun toString() = "${clearance ?: "none"}/${role ?: "-"}/${userId ?: "-"}"
    }

    private val platformAdmin = Reader("platform_admin", "restricted", "u-root")
    private val admin = Reader("tenant_admin", "confidential", "u-admin")
    private val user = Reader("tenant_user", "internal", "u-1")
    private val named = Reader("tenant_user", "internal", "u-7")
    private val lowest = Reader("tenant_user", "public", "u-2")
    private val service = Reader(null, null, null)
    private val unknownClearance = Reader("tenant_admin", "top", "u-admin")
    /** Headers present but empty: a clearance and nothing to match a list with. */
    private val nameless = Reader("", "internal", "")
    private val readers = listOf(platformAdmin, admin, user, named, lowest, service, unknownClearance, nameless)

    /** Every classification with every shape of the two lists, each uploaded by someone who may. */
    private val acls: List<DocumentAcl> =
        Classification.entries.flatMap { level ->
            listOf(
                emptyList<String>() to emptyList(),
                listOf("platform_admin", "tenant_admin") to emptyList(),
                emptyList<String>() to listOf("u-7", "u-admin", "u-root"),
                listOf("platform_admin") to listOf("u-7", "u-admin"),
                listOf("platform_admin", "tenant_admin", "tenant_user") to emptyList(),
            ).map { (roles, users) -> DocumentAcl(level, roles, users) }
        } + listOf(
            // Names the tenant admin and one user only: closed to the platform admin as well.
            DocumentAcl(Classification.INTERNAL, emptyList(), listOf("u-7", "u-admin")),
        )

    private lateinit var stored: Map<UUID, DocumentAcl>

    @BeforeEach
    fun setUp() {
        outboxRepository.deleteAllInBatch()
        chunkRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        stored = acls.mapIndexed { index, acl ->
            val uploader = if (acl.permits(admin.subject)) admin else platformAdmin
            idOf(upload("document $index", acl, uploader).andExpect(status().isCreated)) to acl
        }.toMap()
    }

    private fun MockHttpServletRequestBuilder.by(reader: Reader): MockHttpServletRequestBuilder {
        header("X-Tenant-Id", tenant)
        reader.role?.let { header("X-User-Role", it) }
        reader.clearance?.let { header("X-User-Clearance", it) }
        reader.userId?.let { header("X-User-Id", it) }
        return this
    }

    private fun upload(content: String, acl: DocumentAcl?, by: Reader): ResultActions {
        val request = multipart("/internal/documents")
            .file(MockMultipartFile("file", "doc.txt", "text/plain", content.toByteArray()))
        acl?.let {
            request.param(
                "acl",
                objectMapper.writeValueAsString(
                    mapOf(
                        "classification" to it.classification.wire,
                        "allowedRoles" to it.allowedRoles,
                        "allowedUsers" to it.allowedUsers,
                    )
                ),
            )
        }
        return mockMvc.perform(request.by(by))
    }

    private fun idOf(result: ResultActions): UUID =
        UUID.fromString(objectMapper.readTree(result.andReturn().response.contentAsString)["id"].asText())

    private fun readableBy(reader: Reader): Set<UUID> =
        stored.filterValues { it.permits(reader.subject) }.keys

    private fun listed(reader: Reader, query: String = "size=100"): Pair<Set<UUID>, Long> {
        val body = mockMvc.perform(get("/internal/documents?$query").by(reader))
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
        val page = objectMapper.readTree(body)
        return page["content"].map { UUID.fromString(it["id"].asText()) }.toSet() to page["totalElements"].asLong()
    }

    @Test
    fun `the matrix refuses every reader something and admits all with a clearance to something`() {
        for (reader in readers) {
            val readable = readableBy(reader)
            assertTrue(readable.size < stored.size, "$reader reads everything")
            assertEquals(reader.subject.clearance != null, readable.isNotEmpty(), "$reader")
        }
    }

    @Test
    fun `the list holds exactly the documents the rule lets the reader read, and counts no others`() {
        for (reader in readers) {
            val (ids, total) = listed(reader)
            assertEquals(readableBy(reader), ids, "list for $reader")
            assertEquals(ids.size.toLong(), total, "total for $reader")
        }
    }

    @Test
    fun `a sorted list is the same documents, whatever it is sorted by`() {
        for (reader in readers) {
            for (sort in listOf("createdAt,desc", "classification,asc", "filename,asc")) {
                val (ids, total) = listed(reader, "size=100&sort=$sort")
                assertEquals(readableBy(reader), ids, "list for $reader sorted by $sort")
                assertEquals(ids.size.toLong(), total, "total for $reader sorted by $sort")
            }
        }
    }

    @Test
    fun `pages and the status filter are over the readable documents only`() {
        val readable = readableBy(user)
        val completed = readable.first()
        documentRepository.findByIdAndTenantId(completed, tenant)!!.let {
            it.status = ProcessingStatus.COMPLETED
            documentRepository.saveAndFlush(it)
        }
        // One the user may not read is COMPLETED as well.
        (stored.keys - readable).first().let { id ->
            documentRepository.findByIdAndTenantId(id, tenant)!!.let {
                it.status = ProcessingStatus.COMPLETED
                documentRepository.saveAndFlush(it)
            }
        }

        assertEquals(setOf(completed) to 1L, listed(user, "status=COMPLETED"))
        val (firstPage, total) = listed(user, "size=2&page=0")
        assertEquals(2, firstPage.size)
        assertEquals(readable.size.toLong(), total)
        assertTrue(readable.containsAll(firstPage))
    }

    @Test
    fun `a document is found by id, with its chunks, only by a reader the rule admits`() {
        for (reader in readers) {
            val readable = readableBy(reader)
            for (id in stored.keys) {
                val expected = if (id in readable) status().isOk else status().isNotFound
                mockMvc.perform(get("/internal/documents/$id").by(reader)).andExpect(expected)
                mockMvc.perform(get("/internal/documents/$id?include_chunks=true").by(reader)).andExpect(expected)
                mockMvc.perform(get("/internal/documents/$id/chunks").by(reader)).andExpect(expected)
            }
        }
    }

    /** The body of a refusal without its request id, which differs by request. */
    private fun refusalOf(request: org.springframework.test.web.servlet.RequestBuilder): Map<String, Any?> {
        val body = mockMvc.perform(request).andExpect(status().isNotFound).andReturn().response.contentAsString
        @Suppress("UNCHECKED_CAST")
        val members = com.fasterxml.jackson.databind.ObjectMapper().readValue(body, Map::class.java) as Map<String, Any?>
        return members - "request_id"
    }

    @Test
    fun `a document the caller may not read is answered word for word as one that does not exist`() {
        val closed = stored.entries.first { !it.value.permits(user.subject) && it.value.permits(admin.subject) }.key
        val missing = java.util.UUID.randomUUID()

        assertEquals(refusalOf(get("/internal/documents/$missing").by(user)), refusalOf(get("/internal/documents/$closed").by(user)))
        assertEquals(
            refusalOf(get("/internal/documents/$missing/chunks").by(user)),
            refusalOf(get("/internal/documents/$closed/chunks").by(user)),
        )
        assertEquals(refusalOf(delete("/internal/documents/$missing").by(user)), refusalOf(delete("/internal/documents/$closed").by(user)))
        assertEquals(
            refusalOf(post("/internal/documents/$missing/reprocess").by(user)),
            refusalOf(post("/internal/documents/$closed/reprocess").by(user)),
        )
        assertEquals("DOCUMENT_NOT_FOUND", refusalOf(get("/internal/documents/$closed").by(user))["code"])
    }

    @Test
    fun `a document the caller may not read is not deleted or reprocessed by them`() {
        val closed = stored.entries.first { !it.value.permits(user.subject) && it.value.permits(admin.subject) }.key
        val before = documentRepository.findByIdAndTenantId(closed, tenant)!!
        outboxRepository.deleteAllInBatch()

        mockMvc.perform(delete("/internal/documents/$closed").by(user)).andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"))
        mockMvc.perform(post("/internal/documents/$closed/reprocess").by(user)).andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"))
        val row = documentRepository.findByIdAndTenantId(closed, tenant)!!
        assertEquals(before.status, row.status)
        assertEquals(before.updatedAt, row.updatedAt)
        assertEquals(0, outboxRepository.count())

        mockMvc.perform(post("/internal/documents/$closed/reprocess").by(admin)).andExpect(status().isOk)
        mockMvc.perform(delete("/internal/documents/$closed").by(admin)).andExpect(status().isAccepted)
        assertEquals(ProcessingStatus.DELETING, documentRepository.findByIdAndTenantId(closed, tenant)!!.status)
    }

    @Test
    fun `uploading the bytes of a document one may not read answers 409 without the document`() {
        val acl = DocumentAcl(Classification.CONFIDENTIAL, emptyList(), emptyList())
        val id = idOf(upload("board minutes", acl, admin).andExpect(status().isCreated))

        val refused = upload("board minutes", null, user)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("ACL_CONFLICT"))
            .andReturn().response.contentAsString

        assertFalse(refused.contains(id.toString()))
        assertFalse(refused.contains("confidential"))
        // A reader of it is still told it is there.
        upload("board minutes", null, admin).andExpect(status().isOk).andExpect(jsonPath("$.id").value(id.toString()))
    }

    @Test
    fun `a failed document is not started over by an uploader its ACL shuts out`() {
        val acl = DocumentAcl(Classification.CONFIDENTIAL, emptyList(), emptyList())
        val id = idOf(upload("failed minutes", acl, admin).andExpect(status().isCreated))
        documentRepository.findByIdAndTenantId(id, tenant)!!.let {
            it.status = ProcessingStatus.FAILED
            documentRepository.saveAndFlush(it)
        }

        clearMocks(storageService, answers = false)
        upload("failed minutes", null, user).andExpect(status().isConflict)
        upload("failed minutes", DocumentAcl.DEFAULT, user).andExpect(status().isConflict)
        // Refused before the file is stored: a refusal leaves no object behind.
        verify(exactly = 0) { storageService.storeFile(any(), any(), any()) }

        val row = documentRepository.findByIdAndTenantId(id, tenant)!!
        assertEquals(ProcessingStatus.FAILED, row.status)
        assertEquals("confidential", row.classification)

        upload("failed minutes", null, admin).andExpect(status().isCreated)
        assertNotEquals(ProcessingStatus.FAILED, documentRepository.findByIdAndTenantId(id, tenant)!!.status)
    }

    private fun subscribe(reader: Reader): MvcResult =
        mockMvc.perform(get("/internal/documents/events").by(reader))
            .andExpect(request().asyncStarted())
            .andReturn()

    private fun statusEvent(id: UUID, acl: DocumentAcl?) = DocumentStatusEvent(
        documentId = id.toString(),
        tenantId = tenant,
        status = "COMPLETED",
        stage = "Indexed",
        filename = "name-of-$id.pdf",
        acl = acl,
    )

    @Test
    fun `status events and the snapshot on connect reach only readers of the document`() {
        val closed = stored.entries.first { !it.value.permits(user.subject) && it.value.permits(admin.subject) }
        val open = stored.entries.first { it.value == DocumentAcl.DEFAULT }
        val withoutAcl = UUID.randomUUID()

        val asAdmin = subscribe(admin)
        val asUser = subscribe(user)
        val asService = subscribe(service)

        // On connect: every stored document is PENDING, so the snapshot is the in-flight list.
        for ((reader, stream) in listOf(admin to asAdmin, user to asUser, service to asService)) {
            val snapshot = stream.response.contentAsString
            for (id in stored.keys) {
                assertEquals(id in readableBy(reader), snapshot.contains(id.toString()), "snapshot for $reader, $id")
            }
        }

        events.publishEvent(statusEvent(closed.key, closed.value))
        events.publishEvent(statusEvent(open.key, open.value))
        events.publishEvent(statusEvent(withoutAcl, null))

        fun received(stream: MvcResult, id: UUID) = stream.response.contentAsString.contains("name-of-$id.pdf")
        assertTrue(received(asAdmin, closed.key))
        assertTrue(received(asAdmin, open.key))
        assertFalse(received(asUser, closed.key))
        assertTrue(received(asUser, open.key))
        assertFalse(received(asService, open.key))
        for (stream in listOf(asAdmin, asUser, asService)) assertFalse(received(stream, withoutAcl))
    }

    @Test
    fun `the events the service itself publishes carry the ACL, so they reach readers only`() {
        val closed = stored.entries.first { !it.value.permits(user.subject) && it.value.permits(admin.subject) }.key
        val open = stored.entries.first { it.value == DocumentAcl.DEFAULT }.key
        val asAdmin = subscribe(admin)
        val asUser = subscribe(user)
        fun events(stream: MvcResult, id: UUID, status: String) = stream.response.contentAsString
            .split("\n\n")
            .count { it.contains("event:document_status") && it.contains(id.toString()) && it.contains("\"status\":\"$status\"") }

        // A progress record from the stream, as ingestion publishes it.
        for (id in listOf(closed, open)) {
            val payload = objectMapper.writeValueAsString(
                mapOf("documentId" to id.toString(), "tenantId" to tenant, "currentPage" to 1,
                      "totalPages" to 3, "stage" to "Embedding", "filename" to "doc.txt")
            )
            progressConsumer.onMessage(
                StreamRecords.newRecord().`in`("documents.progress").withId(RecordId.of("7-0")).ofMap(mapOf("payload" to payload))
            )
        }
        assertEquals(1, events(asAdmin, closed, "PROCESSING"))
        assertEquals(1, events(asAdmin, open, "PROCESSING"))
        assertEquals(0, events(asUser, closed, "PROCESSING"))
        assertEquals(1, events(asUser, open, "PROCESSING"))

        // A lifecycle transition.
        for (id in listOf(closed, open)) assertTrue(documentService.markDocumentCompleted(id, tenant, 4))
        assertEquals(1, events(asAdmin, closed, "COMPLETED"))
        assertEquals(1, events(asAdmin, open, "COMPLETED"))
        assertEquals(0, events(asUser, closed, "COMPLETED"))
        assertEquals(1, events(asUser, open, "COMPLETED"))
        assertFalse(asUser.response.contentAsString.contains(closed.toString()))
    }

    private fun cleanup(path: String, reader: Reader, body: String = "{}"): ResultActions =
        mockMvc.perform(
            post("/internal/documents/cleanup/$path").contentType(MediaType.APPLICATION_JSON).content(body).by(reader)
        )

    @Test
    fun `a clean-up preview counts only what the caller may read`() {
        for (reader in readers) {
            cleanup("preview", reader)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.matchCount").value(readableBy(reader).size))
        }
        // With a filter that matches every document, the count is still the reader's own.
        cleanup("preview", user, """{"contentType": "text/"}""")
            .andExpect(jsonPath("$.matchCount").value(readableBy(user).size))
    }

    @Test
    fun `a clean-up job deletes only what its caller may read`() {
        val readable = readableBy(user)
        val started = cleanup("jobs", user)
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.matchCount").value(readable.size))
            .andReturn().response.contentAsString
        val jobId = objectMapper.readTree(started)["jobId"].asText()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        var job = objectMapper.readTree("{}")
        while (job.path("status").asText() !in setOf("COMPLETED", "FAILED", "CANCELLED")) {
            check(System.nanoTime() < deadline) { "the clean-up job did not finish: $job" }
            Thread.onSpinWait()
            job = objectMapper.readTree(
                mockMvc.perform(get("/internal/documents/cleanup/jobs/$jobId").by(user))
                    .andExpect(status().isOk).andReturn().response.contentAsString
            )
        }

        assertEquals("COMPLETED", job["status"].asText(), "$job")
        assertEquals(readable.size, job["succeeded"].asInt(), "$job")
        for (id in stored.keys) {
            val deleting = documentRepository.findByIdAndTenantId(id, tenant)!!.status == ProcessingStatus.DELETING
            assertEquals(id in readable, deleting, "document $id with ${stored[id]}")
        }
    }

    @Test
    fun `no two documents of the matrix share an id`() {
        assertEquals(acls.size, stored.size)
        assertNotEquals(0, stored.size)
    }
}
