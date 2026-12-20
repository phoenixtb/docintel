package com.docintel.document.controller

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.messaging.DocumentStreamPublisher
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.OutboxRepository
import com.docintel.document.scheduler.DeletionTaskWorker
import com.docintel.document.service.DocumentQuota
import com.docintel.document.service.DocumentService
import com.docintel.document.service.StorageService
import com.docintel.document.service.VectorStoreClient
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionTemplate
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * The document quota at upload (docs/contracts/quotas.md): the limit admin-service publishes to
 * Redis, the tenant's documents counted in PostgreSQL. Filters are off, so the headers here
 * stand for the verified ones.
 */
@AutoConfigureMockMvc(addFilters = false)
class DocumentQuotaUploadTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var chunkRepository: ChunkRepository
    @Autowired private lateinit var outboxRepository: OutboxRepository
    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var s3: S3Client
    @Autowired private lateinit var transactions: TransactionTemplate

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var documentStreamPublisher: DocumentStreamPublisher
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker
    // The relay would publish and delete the outbox rows; these tests need neither.
    @MockkBean(name = "outboxWakeUpExecutor", relaxed = true) private lateinit var wakeUpExecutor: ExecutorService

    private val tenant = "quota-tenant"

    @BeforeEach
    fun setUp() {
        outboxRepository.deleteAllInBatch()
        chunkRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        redis.delete(DocumentQuota.limitKey(tenant))
    }

    private fun limit(documents: String) = redis.opsForValue().set(DocumentQuota.limitKey(tenant), documents)

    private fun upload(content: String): ResultActions = mockMvc.perform(
        multipart("/internal/documents")
            .file(MockMultipartFile("file", "doc.txt", "text/plain", content.toByteArray()))
            .header("X-Tenant-Id", tenant)
            .header("X-User-Role", "tenant_admin")
            .header("X-User-Clearance", "confidential")
            .header("X-User-Id", "u-admin")
    )

    private fun idOf(result: ResultActions): UUID =
        UUID.fromString(objectMapper.readTree(result.andReturn().response.contentAsString)["id"].asText())

    private fun held(): Long = documentRepository.countByTenantIdAndStatusNot(tenant, ProcessingStatus.DELETING)

    private fun stored(content: String): Boolean {
        val hash = DocumentService.computeContentId(tenant, content.toByteArray()).second
        return try {
            s3.headObject { it.bucket(StorageService.bucketFor(tenant)).key(StorageService.contentAddressablePath(hash, "doc.txt")) }
            true
        } catch (e: NoSuchKeyException) {
            false
        } catch (e: software.amazon.awssdk.services.s3.model.S3Exception) {
            if (e.statusCode() == 404) false else throw e
        }
    }

    @Test
    fun `uploads pass up to the quota, and the next is refused with 403 DOCUMENT_QUOTA_EXCEEDED and nothing stored`() {
        limit("2")

        upload("first").andExpect(status().isCreated)
        upload("second").andExpect(status().isCreated)
        upload("third")
            .andExpect(status().isForbidden)
            .andExpect(header().string("Content-Type", "application/problem+json"))
            .andExpect(jsonPath("$.code").value("DOCUMENT_QUOTA_EXCEEDED"))
            .andExpect(jsonPath("$.detail").value("The tenant's document quota (2) is used up; delete documents to upload more."))

        assertEquals(2, held())
        assertEquals(false, stored("third"))
    }

    @Test
    fun `a duplicate of a stored document is answered at the quota`() {
        limit("1")
        upload("only one").andExpect(status().isCreated)

        upload("only one").andExpect(status().isOk)
    }

    @Test
    fun `a document being deleted frees its unit, and uploading it again takes one`() {
        limit("1")
        val first = idOf(upload("to delete").andExpect(status().isCreated))
        documentService.markForDeletion(first, tenant)

        upload("replacement").andExpect(status().isCreated)

        upload("to delete").andExpect(status().isForbidden).andExpect(jsonPath("$.code").value("DOCUMENT_QUOTA_EXCEEDED"))
        assertEquals(ProcessingStatus.DELETING, documentRepository.findByIdAndTenantId(first, tenant)!!.status)
    }

    @Test
    fun `a quota of zero refuses every new document`() {
        limit("0")

        upload("anything").andExpect(status().isForbidden)

        assertEquals(0, held())
    }

    @Test
    fun `an upload that adds a document waits for the tenant's quota lock before it counts`() {
        limit("5")
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // Another upload's registering transaction, holding the lock while it counts and inserts.
            val holder = pool.submit {
                transactions.execute {
                    documentRepository.lockTenantDocumentQuota("document-quota:$tenant")
                    locked.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
            locked.await(10, TimeUnit.SECONDS)
            val waiting = pool.submit<Int> { upload("waits").andReturn().response.status }

            // Still waiting while the lock is held (if it were not taken, the upload would be done).
            assertEquals(false, runCatching { waiting.get(1, TimeUnit.SECONDS) }.isSuccess)
            assertEquals(0, held())

            release.countDown()
            holder.get(10, TimeUnit.SECONDS)
            assertEquals(201, waiting.get(30, TimeUnit.SECONDS))
            assertEquals(1, held())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent uploads never take more documents than the quota`() {
        limit("3")
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(10)
        try {
            val statuses = (1..10).map { n ->
                pool.submit<Int> {
                    start.await()
                    upload("concurrent $n").andReturn().response.status
                }
            }
            start.countDown()
            val answers = statuses.map { it.get(60, TimeUnit.SECONDS) }

            assertEquals(3, answers.count { it == 201 }, "answers $answers")
            assertEquals(7, answers.count { it == 403 }, "answers $answers")
            assertEquals(3, held())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a tenant without a published limit, or with one that is not a number, uploads freely`() {
        upload("free one").andExpect(status().isCreated)
        limit("lots")
        upload("free two").andExpect(status().isCreated)

        assertEquals(2, held())
    }
}
