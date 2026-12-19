package com.docintel.document.controller

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.messaging.DocumentReadyEvent
import com.docintel.document.messaging.DocumentStreamPublisher
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.OutboxRepository
import com.docintel.document.scheduler.DeletionTaskWorker
import com.docintel.document.service.DocumentService
import com.docintel.document.service.VectorStoreClient
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID
import java.util.concurrent.ExecutorService
import kotlin.test.assertEquals

/**
 * The `acl` field of an upload: what is accepted from whom, what is stored, and what ingestion
 * is told. Filters are off, so the identity headers here stand for the verified ones.
 */
@AutoConfigureMockMvc(addFilters = false)
class DocumentAclUploadTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var chunkRepository: ChunkRepository
    @Autowired private lateinit var outboxRepository: OutboxRepository
    @Autowired private lateinit var documentService: DocumentService

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var documentStreamPublisher: DocumentStreamPublisher
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker
    // The relay would publish and delete the outbox rows these tests read.
    @MockkBean(name = "outboxWakeUpExecutor", relaxed = true) private lateinit var wakeUpExecutor: ExecutorService

    private val tenant = "acl-upload-tenant"

    @BeforeEach
    fun setUp() {
        outboxRepository.deleteAllInBatch()
        chunkRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
    }

    private fun upload(
        content: String,
        acl: String? = null,
        role: String? = "tenant_admin",
        clearance: String? = "confidential",
        userId: String? = "u-admin",
    ): ResultActions {
        val request = multipart("/internal/documents")
            .file(MockMultipartFile("file", "doc.txt", "text/plain", content.toByteArray()))
            .header("X-Tenant-Id", tenant)
        acl?.let { request.param("acl", it) }
        role?.let { request.header("X-User-Role", it) }
        clearance?.let { request.header("X-User-Clearance", it) }
        userId?.let { request.header("X-User-Id", it) }
        return mockMvc.perform(request)
    }

    private fun idOf(result: ResultActions): UUID =
        UUID.fromString(objectMapper.readTree(result.andReturn().response.contentAsString)["id"].asText())

    private fun queuedEvent(): DocumentReadyEvent =
        objectMapper.readValue(outboxRepository.findAll().single().payload, DocumentReadyEvent::class.java)

    @Test
    fun `an upload that names no ACL is internal and open, in the response, the row and the event`() {
        val result = upload("no acl named")
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.acl.classification").value("internal"))
            .andExpect(jsonPath("$.acl.allowedRoles").isEmpty)
            .andExpect(jsonPath("$.acl.allowedUsers").isEmpty)

        val row = documentRepository.findByIdAndTenantId(idOf(result), tenant)!!
        assertEquals("internal", row.classification)
        assertEquals("internal", queuedEvent().acl!!.classification)
        assertEquals(emptyList(), queuedEvent().acl!!.allowedRoles)
    }

    @Test
    fun `the ACL asked for is stored, returned and sent to ingestion`() {
        val result = upload(
            "board minutes",
            """{"classification":"confidential","allowedRoles":["tenant_admin"],"allowedUsers":["u-9","u-2"]}""",
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.acl.classification").value("confidential"))
            .andExpect(jsonPath("$.acl.allowedRoles[0]").value("tenant_admin"))
            .andExpect(jsonPath("$.acl.allowedUsers[0]").value("u-2"))

        val id = idOf(result)
        val row = documentRepository.findByIdAndTenantId(id, tenant)!!
        assertEquals(listOf("tenant_admin"), row.allowedRoles)
        assertEquals(listOf("u-2", "u-9"), row.allowedUsers)

        val event = queuedEvent()
        assertEquals("confidential", event.acl!!.classification)
        assertEquals(listOf("tenant_admin"), event.acl!!.allowedRoles)
        assertEquals(listOf("u-2", "u-9"), event.acl!!.allowedUsers)

        mockMvc.perform(
            get("/internal/documents/$id")
                .header("X-Tenant-Id", tenant)
                .header("X-User-Role", "tenant_admin")
                .header("X-User-Clearance", "confidential")
                .header("X-User-Id", "u-admin")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.acl.classification").value("confidential"))
    }

    @Test
    fun `a reprocess sends the stored ACL again`() {
        val id = idOf(upload("to reprocess", """{"classification":"confidential"}""").andExpect(status().isCreated))
        outboxRepository.deleteAllInBatch()

        documentService.reprocessDocument(id, tenant)

        assertEquals("confidential", queuedEvent().acl!!.classification)
    }

    @Test
    fun `an acl that is not the documented object is 400 ACL_INVALID and stores nothing`() {
        val notAnAcl = listOf(
            "not json",
            "null",
            "[]",
            """{"classification":"secret"}""",
            """{"classification":"internal","allowed_roles":["tenant_admin"]}""",   // misspelt field
            """{"allowedRoles":"tenant_admin"}""",                                    // not a list
            """{"allowedRoles":["auditor"]}""",
            """{"allowedUsers":["has space"]}""",
            """{"allowedRoles":["tenant_admin",null]}""",
            """{"allowedUsers":[null]}""",
            """{"allowedUsers":["u-admin"],"allowedUsers":[]}""",                   // a field twice
            """{"classification":"internal"} {"classification":"public"}""",        // two documents
        )

        for ((i, acl) in notAnAcl.withIndex()) {
            upload("invalid acl $i", acl)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.error.code").value("ACL_INVALID"))
        }
        assertEquals(0, documentRepository.count())
        assertEquals(0, outboxRepository.count())
    }

    @Test
    fun `a classification above the uploader's clearance is 403 CLASSIFICATION_ABOVE_CLEARANCE`() {
        upload("too high", """{"classification":"restricted"}""")
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("CLASSIFICATION_ABOVE_CLEARANCE"))

        assertEquals(0, documentRepository.count())
    }

    @Test
    fun `an ACL that shuts out the uploader is 400 ACL_EXCLUDES_UPLOADER`() {
        upload("not for me", """{"allowedRoles":["tenant_user"]}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("ACL_EXCLUDES_UPLOADER"))
    }

    @Test
    fun `a caller without a user identity cannot set an ACL but can upload without one`() {
        upload("service with acl", """{"classification":"public"}""", role = null, clearance = null, userId = null)
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("ACL_REQUIRES_USER"))

        upload("service without acl", role = null, clearance = null, userId = null)
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.acl.classification").value("internal"))
    }

    @Test
    fun `the same content again with the same or no ACL is the stored document, with another ACL 409 ACL_CONFLICT`() {
        val acl = """{"classification":"confidential","allowedRoles":["tenant_admin"]}"""
        val id = idOf(upload("same bytes", acl).andExpect(status().isCreated))

        upload("same bytes", acl).andExpect(status().isOk).andExpect(jsonPath("$.id").value(id.toString()))
        upload("same bytes").andExpect(status().isOk)
            .andExpect(jsonPath("$.acl.classification").value("confidential"))
        upload("same bytes", """{"classification":"internal"}""")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("ACL_CONFLICT"))

        val row = documentRepository.findByIdAndTenantId(id, tenant)!!
        assertEquals("confidential", row.classification)
        assertEquals(listOf("tenant_admin"), row.allowedRoles)
    }

    @Test
    fun `uploading a failed document again takes the ACL named, and keeps the stored one when none is named`() {
        val id = idOf(upload("fails first", """{"classification":"confidential"}""").andExpect(status().isCreated))
        documentService.markDocumentFailed(id, tenant, "conversion failed")

        upload("fails first").andExpect(status().isCreated)
            .andExpect(jsonPath("$.acl.classification").value("confidential"))

        documentService.markDocumentFailed(id, tenant, "conversion failed again")
        upload("fails first", """{"classification":"internal","allowedRoles":["tenant_admin"]}""")
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.acl.classification").value("internal"))
            .andExpect(jsonPath("$.acl.allowedRoles[0]").value("tenant_admin"))

        assertEquals(ProcessingStatus.PROCESSING, documentRepository.findByIdAndTenantId(id, tenant)!!.status)
    }

    @Test
    fun `a failed document its uploader could not read does not take a lower ACL from them`() {
        val id = idOf(
            upload(
                "restricted and failed", """{"classification":"restricted"}""",
                role = "platform_admin", clearance = "restricted", userId = "u-platform",
            ).andExpect(status().isCreated)
        )
        documentService.markDocumentFailed(id, tenant, "conversion failed")

        upload("restricted and failed", """{"classification":"internal"}""")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("ACL_CONFLICT"))

        val row = documentRepository.findByIdAndTenantId(id, tenant)!!
        assertEquals("restricted", row.classification)
        assertEquals(ProcessingStatus.FAILED, row.status)
    }
}
