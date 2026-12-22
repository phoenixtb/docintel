package com.docintel.document.controller

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DataSourceRepository
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.dto.CleanupFiltersRequest
import com.docintel.document.dto.CleanupJobStatus
import com.docintel.document.entity.DeletionTaskStatus
import com.docintel.document.service.cleanup.CleanupJob
import com.docintel.document.service.cleanup.CleanupJobRegistry
import org.springframework.data.domain.PageRequest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.service.*
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.coVerify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import java.util.UUID

/**
 * Integration tests for DocumentController.
 * Uses Testcontainers for PostgreSQL and the S3 object store (started in BaseIntegrationTest).
 *
 * - Controller reads the tenant from the X-Tenant-Id *header* (@RequestHeader), not a query param.
 * - DELETE /{id} is synchronous: it marks the document DELETING and queues a DeletionTask
 *   (202); DeletionTaskWorker does the actual cleanup.
 */
@AutoConfigureMockMvc(addFilters = false)
class DocumentControllerTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var chunkRepository: ChunkRepository
    @Autowired private lateinit var dataSourceRepository: DataSourceRepository
    @Autowired private lateinit var deletionTaskRepository: DeletionTaskRepository
    @Autowired private lateinit var cleanupJobRegistry: CleanupJobRegistry

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var documentStreamPublisher: com.docintel.document.messaging.DocumentStreamPublisher
    // Scheduled cleanup would race assertions on queued deletion tasks; its own behaviour is
    // covered by StorageServiceTest (object deletion) and the live end-to-end run.
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: com.docintel.document.scheduler.DeletionTaskWorker

    private val testTenantId = "integration-test-tenant"

    @BeforeEach
    fun setUp() {
        // One DELETE per table, not a read and a delete per row: an upload of the previous test
        // may still be queueing its document in the background, and a row it has just changed
        // would fail the versioned delete.
        chunkRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        dataSourceRepository.deleteAllInBatch()

        coEvery { vectorStoreClient.deleteDocumentVectors(any(), any()) } returns true
        coEvery { vectorStoreClient.deleteTenantVectors(any()) } returns true
    }

    // ─── Malformed requests ──────────────────────────────────────────────────

    private fun org.springframework.test.web.servlet.ResultActions.andExpectError(status: Int, code: String) =
        andExpect(status().`is`(status))
            .andExpect(content().contentType("application/problem+json"))
            .andExpect(jsonPath("$.status").value(status))
            // Exactly the contract's members: Spring MVC would add `instance`, the internal path.
            .andExpect(jsonPath("$.keys()").value(org.hamcrest.Matchers.containsInAnyOrder("type", "title", "status", "detail", "code", "request_id")))
            .andExpect(jsonPath("$.type").value("urn:docintel:problem:" + code.lowercase().replace('_', '-')))
            .andExpect(jsonPath("$.code").value(code))

    @Test
    fun `a path nothing is served at is 404, not an internal error`() {
        mockMvc.perform(get("/internal/documents/${UUID.randomUUID()}/no-such-thing").header("X-Tenant-Id", testTenantId))
            .andExpectError(404, "NOT_FOUND")
    }

    @Test
    fun `a data source that does not exist is 404 DATA_SOURCE_NOT_FOUND to read, complete and fail`() {
        val source = UUID.randomUUID()
        mockMvc.perform(get("/internal/documents/data-sources/$source").header("X-Tenant-Id", testTenantId))
            .andExpectError(404, "DATA_SOURCE_NOT_FOUND")
        mockMvc.perform(
            post("/internal/documents/data-sources/$source/complete").param("documentCount", "1").header("X-Tenant-Id", testTenantId)
        ).andExpectError(404, "DATA_SOURCE_NOT_FOUND")
        mockMvc.perform(post("/internal/documents/data-sources/$source/fail").header("X-Tenant-Id", testTenantId))
            .andExpectError(404, "DATA_SOURCE_NOT_FOUND")
    }

    @Test
    fun `the event stream of a cleanup job that does not exist is 404 with a body`() {
        mockMvc.perform(
            get("/internal/documents/cleanup/jobs/${UUID.randomUUID()}/events")
                .accept(MediaType.TEXT_EVENT_STREAM).header("X-Tenant-Id", testTenantId)
        ).andExpectError(404, "CLEANUP_JOB_NOT_FOUND")
    }

    @Test
    fun `a cleanup job that does not exist is 404 CLEANUP_JOB_NOT_FOUND to read and to cancel`() {
        val job = UUID.randomUUID()
        mockMvc.perform(get("/internal/documents/cleanup/jobs/$job").header("X-Tenant-Id", testTenantId))
            .andExpectError(404, "CLEANUP_JOB_NOT_FOUND")
        mockMvc.perform(delete("/internal/documents/cleanup/jobs/$job").header("X-Tenant-Id", testTenantId))
            .andExpectError(404, "CLEANUP_JOB_NOT_FOUND")
    }

    @Test
    fun `another tenant's documents without the role are refused with a body`() {
        mockMvc.perform(get("/internal/documents").param("tenant_id", "another-tenant").header("X-Tenant-Id", testTenantId))
            .andExpectError(403, "FORBIDDEN")
        mockMvc.perform(
            get("/internal/documents/${UUID.randomUUID()}").param("tenant_id", "another-tenant").header("X-Tenant-Id", testTenantId)
        ).andExpectError(403, "FORBIDDEN")
    }

    @Test
    fun `a document that does not exist is 404 DOCUMENT_NOT_FOUND with the contract's members`() {
        mockMvc.perform(
            get("/internal/documents/${UUID.randomUUID()}")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        ).andExpectError(404, "DOCUMENT_NOT_FOUND")
    }

    @Test
    fun `an id that is not a UUID is a malformed request and the value is not repeated`() {
        for (request in listOf(get("/internal/documents/not-a-uuid"), delete("/internal/documents/not-a-uuid"),
            delete("/internal/documents/cleanup/jobs/not-a-uuid"))) {
            mockMvc.perform(request.header("X-Tenant-Id", testTenantId))
                .andExpectError(400, "MALFORMED_REQUEST")
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("not-a-uuid"))))
        }
    }

    @Test
    fun `an unknown status filter is a malformed request that names the parameter`() {
        mockMvc.perform(get("/internal/documents").param("status", "NOPE").header("X-Tenant-Id", testTenantId))
            .andExpectError(400, "MALFORMED_REQUEST")
            .andExpect(jsonPath("$.detail").value("Parameter 'status' has a value of the wrong form."))
    }

    @Test
    fun `an upload without a file part is a malformed request that names the part`() {
        mockMvc.perform(multipart("/internal/documents").param("domain", "auto").header("X-Tenant-Id", testTenantId))
            .andExpectError(400, "MALFORMED_REQUEST")
            .andExpect(jsonPath("$.detail").value("Required part 'file' is missing."))
    }

    @Test
    fun `an upload that is not multipart is an unsupported media type`() {
        mockMvc.perform(post("/internal/documents").contentType(MediaType.APPLICATION_JSON).content("{}")
            .header("X-Tenant-Id", testTenantId))
            .andExpectError(415, "UNSUPPORTED_MEDIA_TYPE")
    }

    @Test
    fun `a file of a type uploads may not have is 415 UNSUPPORTED_FILE_TYPE, even when its bytes are stored already`() {
        val bytes = "Same bytes under two names.".toByteArray()
        upload(MockMultipartFile("file", "notes.txt", "text/plain", bytes)).andExpect(status().isCreated)

        // Not answered as a duplicate of notes.txt: the type is looked at before the content.
        for (name in listOf("notes.exe", "notes", "archive.tar.gz", "notes.txt.html")) {
            upload(MockMultipartFile("file", name, "application/octet-stream", bytes))
                .andExpectError(415, "UNSUPPORTED_FILE_TYPE")
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(".pptx, .xlsx")))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(name.substringAfterLast('.')))))
        }
        assertEquals(1, documentRepository.count())
    }

    @Test
    fun `PowerPoint and Excel files are accepted, whatever the case of their extension`() {
        for (name in listOf("deck.pptx", "book.xlsx", "DECK.PPTX")) {
            upload(MockMultipartFile("file", name, "application/octet-stream", "content of $name".toByteArray()))
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.filename").value(name))
        }
    }

    @Test
    fun `a cleanup body that is missing, not JSON or names an unknown status is a malformed request`() {
        for (body in listOf(null, "not json", """{"statuses":["NOPE"]}""")) {
            val request = post("/internal/documents/cleanup/preview").contentType(MediaType.APPLICATION_JSON)
                .header("X-Tenant-Id", testTenantId).header("X-User-Roles", "documents:r")
            mockMvc.perform(if (body == null) request else request.content(body))
                .andExpectError(400, "MALFORMED_REQUEST")
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("NOPE"))))
        }
    }

    @Test
    fun `a cleanup body of another content type is an unsupported media type`() {
        mockMvc.perform(post("/internal/documents/cleanup/preview").contentType(MediaType.TEXT_PLAIN).content("x")
            .header("X-Tenant-Id", testTenantId))
            .andExpectError(415, "UNSUPPORTED_MEDIA_TYPE")
    }

    @Test
    fun `a method the path does not support is refused as such and the answer names the methods it does`() {
        mockMvc.perform(get("/internal/documents/cleanup/preview").header("X-Tenant-Id", testTenantId))
            .andExpectError(405, "METHOD_NOT_ALLOWED")
            .andExpect(header().string("Allow", "POST"))
    }

    @Test
    fun `a list ordered by a field that is not offered is a malformed request that names the fields that are`() {
        for (field in listOf("nope", "allowedUsers", "filePath", "errorMessage")) {
            mockMvc.perform(get("/internal/documents").param("sort", "$field,desc").header("X-Tenant-Id", testTenantId))
                .andExpectError(400, "MALFORMED_REQUEST")
                .andExpect(jsonPath("$.detail")
                    .value("Sorting is supported by: chunkCount, classification, contentType, createdAt, fileSize, filename, status, updatedAt."))
        }
    }

    @Test
    fun `a list can be ordered by every field offered`() {
        for (field in listOf("chunkCount", "classification", "contentType", "createdAt", "fileSize", "filename", "status", "updatedAt")) {
            mockMvc.perform(get("/internal/documents").param("sort", "$field,asc").param("sort", "createdAt,desc")
                .header("X-Tenant-Id", testTenantId).header("X-User-Role", "tenant_admin").header("X-User-Clearance", "confidential"))
                .andExpect(status().isOk)
        }
    }

    @Test
    fun `chunks sent without the attempt they belong to are a malformed request that names the parameter`() {
        mockMvc.perform(post("/internal/documents/${UUID.randomUUID()}/chunks/bulk")
            .contentType(MediaType.APPLICATION_JSON).content("[]").header("X-Tenant-Id", testTenantId))
            .andExpectError(400, "MALFORMED_REQUEST")
            .andExpect(jsonPath("$.detail").value("Required parameter 'attemptId' is missing."))
    }

    // ─── Upload ───────────────────────────────────────────────────────────────

    @Test
    fun `POST should upload document and return 201`() {
        val file = MockMultipartFile("file", "test-document.txt", "text/plain",
            "This is test content for upload.".toByteArray())

        mockMvc.perform(
            multipart("/internal/documents")
                .file(file)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.filename").value("test-document.txt"))
            .andExpect(jsonPath("$.status").value("PROCESSING"))
            .andExpect(jsonPath("$.id").exists())
    }

    @Test
    fun `POST should upload document with domain override`() {
        val file = MockMultipartFile("file", "hr-policy.txt", "text/plain",
            "HR Policy content".toByteArray())

        mockMvc.perform(
            multipart("/internal/documents")
                .file(file)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .param("domain", "hr_policy")
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.filename").value("hr-policy.txt"))
    }

    @Test
    fun `POST should upload document with metadata`() {
        val file = MockMultipartFile("file", "metadata-doc.txt", "text/plain",
            "Content".toByteArray())
        val metadata = """{"author": "Test Author", "version": "1.0"}"""

        mockMvc.perform(
            multipart("/internal/documents")
                .file(file)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .param("metadata", metadata)
        )
            .andExpect(status().isCreated)
    }

    private fun upload(file: MockMultipartFile) = mockMvc.perform(
        multipart("/internal/documents").file(file)
            .header("X-Tenant-Id", testTenantId)
            .header("X-User-Role", "tenant_admin")
            .header("X-User-Clearance", "confidential")
            .header("X-User-Id", "u-admin")
    )

    // ─── Get ──────────────────────────────────────────────────────────────────

    @Test
    fun `GET should return document by id`() {
        val docId = uploadTestDocument()

        mockMvc.perform(
            get("/internal/documents/$docId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.id").value(docId.toString()))
            .andExpect(jsonPath("$.filename").exists())
    }

    @Test
    fun `GET should return 404 for non-existent document`() {
        mockMvc.perform(
            get("/internal/documents/${UUID.randomUUID()}")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"))
    }

    @Test
    fun `GET should not return document for wrong tenant`() {
        val docId = uploadTestDocument()

        mockMvc.perform(
            get("/internal/documents/$docId")
                .header("X-Tenant-Id", "different-tenant")
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"))
    }

    // ─── List ─────────────────────────────────────────────────────────────────

    @Test
    fun `GET list should return paginated documents`() {
        repeat(5) { uploadTestDocument(filename = "doc-$it.txt") }

        mockMvc.perform(
            get("/internal/documents")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .param("size", "3")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.content").isArray)
            .andExpect(jsonPath("$.content.length()").value(3))
            .andExpect(jsonPath("$.totalElements").value(5))
            .andExpect(jsonPath("$.totalPages").value(2))
    }

    @Test
    fun `GET list should filter by status`() {
        uploadTestDocument()

        mockMvc.perform(
            get("/internal/documents")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .param("status", "PENDING")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.content").isArray)
    }

    @Test
    fun `GET list should return empty for tenant with no documents`() {
        mockMvc.perform(
            get("/internal/documents")
                .header("X-Tenant-Id", "empty-tenant")
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.content").isEmpty)
            .andExpect(jsonPath("$.totalElements").value(0))
    }

    // ─── Delete ───────────────────────────────────────────────────────────────

    @Test
    fun `DELETE queues deletion, returns 202 and marks the document DELETING`() {
        // Straight after the upload, which has already queued the document for ingestion.
        val docId = uploadTestDocument("deleted-at-once.txt")

        mockMvc.perform(
            delete("/internal/documents/$docId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isAccepted)

        // DeletionTaskWorker removes vectors, blobs and the row asynchronously.
        mockMvc.perform(
            get("/internal/documents/$docId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(jsonPath("$.status").value("DELETING"))
        val tasks = deletionTaskRepository.findByTaskStatus(DeletionTaskStatus.PENDING, PageRequest.of(0, 100))
        assertTrue(tasks.any { it.documentId == docId && !it.objectStoreDone && !it.qdrantDone })
    }

    @Test
    fun `DELETE should return 404 for non-existent document`() {
        mockMvc.perform(
            delete("/internal/documents/${UUID.randomUUID()}")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"))
    }

    @Test
    fun `DELETE is accepted even when the vector store is down because cleanup is asynchronous`() {
        val docId = uploadTestDocument("vector-fail-doc.txt")
        coEvery { vectorStoreClient.deleteDocumentVectors(any(), any()) } returns false

        mockMvc.perform(
            delete("/internal/documents/$docId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isAccepted)

        coVerify(exactly = 0) { vectorStoreClient.deleteDocumentVectors(any(), any()) }
        coEvery { vectorStoreClient.deleteDocumentVectors(any(), any()) } returns true
    }

    // ─── File content ─────────────────────────────────────────────────────────

    @Test
    fun `should upload and retrieve actual test document`() {
        val content = javaClass.getResource("/documents/hr_policy_leave.txt")?.readText()
            ?: throw IllegalStateException("Test file not found")

        val file = MockMultipartFile("file", "hr_policy_leave.txt", "text/plain",
            content.toByteArray())

        val uploadResult = mockMvc.perform(
            multipart("/internal/documents")
                .file(file)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .param("domain", "hr_policy")
        )
            .andExpect(status().isCreated)
            .andReturn()

        val docId = objectMapper.readTree(uploadResult.response.contentAsString)["id"].asText()

        mockMvc.perform(
            get("/internal/documents/$docId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.filename").value("hr_policy_leave.txt"))
    }

    // ─── From-path (stream-based registration) ────────────────────────────────

    @Test
    fun `POST from-path should register new document and return 201`() {
        val contentHash = "1".repeat(64)
        val body = mapOf(
            "objectPath"  to "docs/$contentHash/original.txt",
            "contentHash" to contentHash,
            "filename"    to "stream-doc.txt",
            "fileSize"    to 512,
            "contentType" to "text/plain"
        )

        mockMvc.perform(
            post("/internal/documents/from-path")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.document.filename").value("stream-doc.txt"))
            .andExpect(jsonPath("$.document.status").value("PROCESSING"))
            .andExpect(jsonPath("$.deduplicated").value(false))
            .andExpect(jsonPath("$.document.id").exists())
    }

    @Test
    fun `POST from-path second call with same hash returns 200 deduplicated=true`() {
        val contentHash = "2".repeat(64)
        val body = mapOf(
            "objectPath"  to "docs/$contentHash/original.txt",
            "contentHash" to contentHash,
            "filename"    to "dedup-doc.txt",
            "fileSize"    to 256
        )
        val json = objectMapper.writeValueAsString(body)

        mockMvc.perform(
            post("/internal/documents/from-path")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        ).andExpect(status().isCreated)

        mockMvc.perform(
            post("/internal/documents/from-path")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.deduplicated").value(true))
    }

    @Test
    fun `POST from-path refuses a content hash whose document belongs to another tenant`() {
        // The id is derived from the hash, and the hash from tenant and bytes: two tenants never
        // share one. A caller that sends another tenant's hash gets a conflict; it used to take
        // the other tenant's row over.
        val contentHash = "3".repeat(64)
        val body = mapOf(
            "objectPath"  to "docs/$contentHash/original.txt",
            "contentHash" to contentHash,
            "filename"    to "shared.txt",
            "fileSize"    to 100
        )
        val json = objectMapper.writeValueAsString(body)

        mockMvc.perform(
            post("/internal/documents/from-path")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json)
                .header("X-Tenant-Id", "tenant-alpha")
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        ).andExpect(status().isCreated)

        mockMvc.perform(
            post("/internal/documents/from-path")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json)
                .header("X-Tenant-Id", "tenant-beta")
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("DOCUMENT_CONFLICT"))

        val owner = documentRepository.findById(DocumentService.uuidFromContentHash(contentHash)).orElseThrow()
        org.junit.jupiter.api.Assertions.assertEquals("tenant-alpha", owner.tenantId)
    }

    // ─── DataSource CRUD ──────────────────────────────────────────────────────

    @Test
    fun `POST data-sources should create and return 201`() {
        mockMvc.perform(
            post("/internal/documents/data-sources")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"huggingface","sourceConfig":{"dataset_key":"cuad"}}""")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.id").exists())
            .andExpect(jsonPath("$.status").value("LOADING"))
            .andExpect(jsonPath("$.sourceType").value("huggingface"))
            .andExpect(jsonPath("$.documentCount").value(0))
    }

    @Test
    fun `GET data-sources should return list for tenant`() {
        createTestDataSource()
        createTestDataSource()

        mockMvc.perform(
            get("/internal/documents/data-sources")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(2))
    }

    @Test
    fun `GET data-sources by id should return datasource`() {
        val dsId = createTestDataSource()

        mockMvc.perform(
            get("/internal/documents/data-sources/$dsId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.id").value(dsId.toString()))
            .andExpect(jsonPath("$.status").value("LOADING"))
    }

    @Test
    fun `GET data-sources by id should return 404 for wrong tenant`() {
        val dsId = createTestDataSource()

        mockMvc.perform(
            get("/internal/documents/data-sources/$dsId")
                .header("X-Tenant-Id", "wrong-tenant")
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("DATA_SOURCE_NOT_FOUND"))
    }

    @Test
    fun `POST data-sources complete should update status to COMPLETED`() {
        val dsId = createTestDataSource()

        mockMvc.perform(
            post("/internal/documents/data-sources/$dsId/complete")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .param("document_count", "42")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("COMPLETED"))
            .andExpect(jsonPath("$.documentCount").value(42))
    }

    @Test
    fun `POST data-sources fail should update status to FAILED`() {
        val dsId = createTestDataSource()

        mockMvc.perform(
            post("/internal/documents/data-sources/$dsId/fail")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    // ─── Helper ───────────────────────────────────────────────────────────────

    private fun createTestDataSource(): UUID {
        val result = mockMvc.perform(
            post("/internal/documents/data-sources")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"huggingface","sourceConfig":{"dataset_key":"techqa"}}""")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isCreated)
            .andReturn()
        return UUID.fromString(
            objectMapper.readTree(result.response.contentAsString)["id"].asText()
        )
    }

    private fun uploadTestDocument(filename: String = "test.txt"): UUID {
        val file = MockMultipartFile("file", filename, "text/plain",
            "Test content for $filename".toByteArray())

        val result = mockMvc.perform(
            multipart("/internal/documents")
                .file(file)
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isCreated)
            .andReturn()

        return UUID.fromString(
            objectMapper.readTree(result.response.contentAsString)["id"].asText()
        )
    }

    // ─── Cleanup ──────────────────────────────────────────────────────────────

    @Test
    fun `POST cleanup preview returns matchCount for uploaded docs`() {
        uploadTestDocument("doc-a.txt")
        uploadTestDocument("doc-b.txt")

        mockMvc.perform(
            post("/internal/documents/cleanup/preview")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.matchCount").value(2))
            .andExpect(jsonPath("$.tenantId").value(testTenantId))
    }

    @Test
    fun `POST cleanup preview with status filter returns only matching docs`() {
        uploadTestDocument("pending.txt")

        mockMvc.perform(
            post("/internal/documents/cleanup/preview")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"statuses":["FAILED"]}""")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.matchCount").value(0))
    }

    @Test
    fun `POST cleanup preview cross-tenant without delete_all role returns 403`() {
        mockMvc.perform(
            post("/internal/documents/cleanup/preview")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"targetTenantId":"other-tenant"}""")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
                .header("X-User-Roles", "documents:r,documents:delete")
        )
            .andExpect(status().isForbidden).andExpect(jsonPath("$.code").value("FORBIDDEN"))
    }

    @Test
    fun `POST cleanup preview for a target that is not a tenant id returns 400 TENANT_ID_INVALID`() {
        for (target in listOf("other_tenant", "../other", "Other")) {
            mockMvc.perform(
                post("/internal/documents/cleanup/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"targetTenantId":"$target"}""")
                    .header("X-Tenant-Id", testTenantId)
                    .header("X-User-Role", "tenant_admin")
                    .header("X-User-Clearance", "confidential")
                    .header("X-User-Id", "u-admin")
                    .header("X-User-Roles", "documents:delete_all")
            )
                // A refusal the controller itself returns, not an exception handler's.
                .andExpectError(400, "TENANT_ID_INVALID")
        }
    }

    @Test
    fun `POST cleanup jobs returns 202 with jobId`() {
        mockMvc.perform(
            post("/internal/documents/cleanup/jobs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.jobId").exists())
            .andExpect(jsonPath("$.tenantId").value(testTenantId))
    }

    @Test
    fun `POST cleanup jobs returns 409 when another job is active`() {
        // Register the active job directly: a real job on an empty tenant can finish before
        // the second request arrives, which made this assertion racy.
        // On a tenant of its own: a job that an earlier test started through the endpoint may
        // still be running on the shared tenant, and the registry allows one per tenant.
        val tenant = "cleanup-" + UUID.randomUUID()
        val active = CleanupJob(jobId = UUID.randomUUID(), tenantId = tenant, filters = CleanupFiltersRequest(), startedAt = java.time.Instant.now(), reader = com.docintel.document.domain.AclSubject("tenant_admin", com.docintel.document.domain.Classification.CONFIDENTIAL, "u-admin"))
        check(cleanupJobRegistry.tryRegister(active)) { "another cleanup job is already active" }
        try {
            mockMvc.perform(
                post("/internal/documents/cleanup/jobs")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .header("X-Tenant-Id", tenant)
                    .header("X-User-Role", "tenant_admin")
                    .header("X-User-Clearance", "confidential")
                    .header("X-User-Id", "u-admin")
            ).andExpect(status().isConflict)
        } finally {
            active.status.set(CleanupJobStatus.CANCELLED)
        }
    }

    @Test
    fun `GET cleanup job status returns job details`() {
        val result = mockMvc.perform(
            post("/internal/documents/cleanup/jobs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        ).andExpect(status().isAccepted).andReturn()

        val jobId = objectMapper.readTree(result.response.contentAsString)["jobId"].asText()

        mockMvc.perform(
            get("/internal/documents/cleanup/jobs/$jobId")
                .header("X-Tenant-Id", testTenantId)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jobId").value(jobId))
    }

    @Test
    fun `DELETE cleanup job cancels active job`() {
        // Register the active job directly: a real job on an empty tenant can finish before
        // the cancel request arrives, which made this assertion racy (seen on CI).
        // On a tenant of its own: a job that an earlier test started through the endpoint may
        // still be running on the shared tenant, and the registry allows one per tenant.
        val tenant = "cleanup-" + UUID.randomUUID()
        val active = CleanupJob(jobId = UUID.randomUUID(), tenantId = tenant, filters = CleanupFiltersRequest(), startedAt = java.time.Instant.now(), reader = com.docintel.document.domain.AclSubject("tenant_admin", com.docintel.document.domain.Classification.CONFIDENTIAL, "u-admin"))
        check(cleanupJobRegistry.tryRegister(active)) { "another cleanup job is already active" }
        try {
            mockMvc.perform(
                delete("/internal/documents/cleanup/jobs/${active.jobId}")
                    .header("X-Tenant-Id", tenant)
                    .header("X-User-Role", "tenant_admin")
                    .header("X-User-Clearance", "confidential")
                    .header("X-User-Id", "u-admin")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.cancelled").value(true))
            assertTrue(active.cancelRequested.get())
        } finally {
            active.status.set(CleanupJobStatus.CANCELLED)
        }
    }

    // ─── Ingestion runs ───────────────────────────────────────────────────────

    private fun documentWaitingFor(run: UUID?): Document = documentRepository.saveAndFlush(
        Document(
            id = UUID.randomUUID(), tenantId = testTenantId, filename = "run.txt", filePath = "docs/run/original.txt",
            status = ProcessingStatus.PROCESSING, ingestAttemptId = run,
            createdAt = java.time.Instant.now(), updatedAt = java.time.Instant.now(),
        )
    )

    private fun oneChunk(): String = objectMapper.writeValueAsString(
        listOf(mapOf("chunkId" to UUID.randomUUID().toString(), "chunkIndex" to 0, "content" to "text"))
    )

    @Test
    fun `chunks of the run a document waits for are saved`() {
        val run = UUID.randomUUID()
        val doc = documentWaitingFor(run)

        for (path in listOf("chunks/bulk", "chunks/append")) {
            mockMvc.perform(
                post("/internal/documents/${doc.id}/$path").param("attemptId", run.toString())
                    .header("X-Tenant-Id", testTenantId).contentType(MediaType.APPLICATION_JSON).content(oneChunk())
                    .header("X-User-Role", "tenant_admin")
                    .header("X-User-Clearance", "confidential")
                    .header("X-User-Id", "u-admin")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.saved").value(1))
        }
        mockMvc.perform(get("/internal/documents/${doc.id}/ingest-runs/$run").header("X-Tenant-Id", testTenantId))
            .andExpect(status().isNoContent)
    }

    @Test
    fun `chunks of another run get 409 INGEST_RUN_SUPERSEDED and nothing is stored`() {
        val doc = documentWaitingFor(UUID.randomUUID())
        val earlier = UUID.randomUUID()

        for (path in listOf("chunks/bulk", "chunks/append")) {
            mockMvc.perform(
                post("/internal/documents/${doc.id}/$path").param("attemptId", earlier.toString())
                    .header("X-Tenant-Id", testTenantId).contentType(MediaType.APPLICATION_JSON).content(oneChunk())
                    .header("X-User-Role", "tenant_admin")
                    .header("X-User-Clearance", "confidential")
                    .header("X-User-Id", "u-admin")
            )
                .andExpect(status().isConflict)
                .andExpect(jsonPath("$.code").value("INGEST_RUN_SUPERSEDED"))
        }
        mockMvc.perform(get("/internal/documents/${doc.id}/ingest-runs/$earlier").header("X-Tenant-Id", testTenantId))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("INGEST_RUN_SUPERSEDED"))
        mockMvc.perform(get("/internal/documents/${UUID.randomUUID()}/ingest-runs/$earlier").header("X-Tenant-Id", testTenantId))
            .andExpect(status().isConflict)
        kotlin.test.assertEquals(0, chunkRepository.count())
    }
}
