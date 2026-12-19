package com.docintel.document.controller

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.entity.DataSource
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DataSourceRepository
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.scheduler.DeletionTaskWorker
import com.docintel.document.service.VectorStoreClient
import com.docintel.document.support.asGatewayUser
import com.docintel.document.support.asService
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/**
 * What admin-service gets when it asks for a tenant's removal, through the real filter chain
 * and Postgres. The deletion worker is a mock: the test removes document rows where the worker
 * would, so each call's answer is deterministic.
 */
@AutoConfigureMockMvc
class TenantDataControllerTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var chunkRepository: ChunkRepository
    @Autowired private lateinit var dataSourceRepository: DataSourceRepository
    @Autowired private lateinit var deletionTaskRepository: DeletionTaskRepository

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var deletionTaskWorker: DeletionTaskWorker

    private val tenant = "tenant-data-a"
    private val other = "tenant-data-b"

    @BeforeEach
    fun setUp() {
        deletionTaskRepository.deleteAllInBatch()
        chunkRepository.deleteAllInBatch()
        documentRepository.deleteAllInBatch()
        dataSourceRepository.deleteAllInBatch()
        coEvery { vectorStoreClient.deleteTenantVectors(any()) } returns true
    }

    @Test
    fun `the first call queues every document and reports them remaining, keeping the data sources`() {
        dataSource(tenant)
        repeat(3) { document(tenant) }
        document(other)

        mockMvc.perform(delete("/internal/tenant-data").asService(tenant))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.tenant_id").value(tenant))
            .andExpect(jsonPath("$.documents_remaining").value(3))

        assertTrue(documentRepository.findByTenantId(tenant).all { it.status == ProcessingStatus.DELETING })
        assertEquals(3, deletionTaskRepository.count())
        assertEquals(1, dataSourceRepository.findByTenantId(tenant).size)
        assertEquals(ProcessingStatus.COMPLETED, documentRepository.findByTenantId(other).single().status)
    }

    @Test
    fun `once no document row is left the tenant's data sources are removed and no other tenant's`() {
        dataSource(tenant)
        dataSource(other)
        document(tenant)
        mockMvc.perform(delete("/internal/tenant-data").asService(tenant))
            .andExpect(jsonPath("$.documents_remaining").value(1))
        documentRepository.deleteAllInBatch() // where DeletionTaskWorker removes the rows

        mockMvc.perform(delete("/internal/tenant-data").asService(tenant))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.documents_remaining").value(0))

        assertEquals(0, dataSourceRepository.findByTenantId(tenant).size)
        assertEquals(1, dataSourceRepository.findByTenantId(other).size)
    }

    @Test
    fun `a tenant with nothing answers zero`() {
        mockMvc.perform(delete("/internal/tenant-data").asService(tenant))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.documents_remaining").value(0))
    }

    @Test
    fun `a user behind the gateway is refused whatever the role, and nothing is queued`() {
        document(tenant)

        mockMvc.perform(delete("/internal/tenant-data").asGatewayUser(tenantId = tenant, role = "platform_admin"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("SERVICE_CALLER_REQUIRED"))

        assertEquals(ProcessingStatus.COMPLETED, documentRepository.findByTenantId(tenant).single().status)
    }

    @Test
    fun `another backend is refused`() {
        document(tenant)

        mockMvc.perform(delete("/internal/tenant-data").asService(tenant, service = "data-loader"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("SERVICE_CALLER_REQUIRED"))

        assertEquals(ProcessingStatus.COMPLETED, documentRepository.findByTenantId(tenant).single().status)
    }

    private fun dataSource(tenantId: String): DataSource =
        dataSourceRepository.save(
            DataSource(
                id = UUID.randomUUID(), tenantId = tenantId, sourceType = "upload",
                createdAt = Instant.parse("2026-01-15T10:00:00Z"),
            )
        )

    private fun document(tenantId: String): Document {
        val now = Instant.parse("2026-01-15T10:00:00Z")
        return documentRepository.save(
            Document(
                id = UUID.randomUUID(), tenantId = tenantId, filename = "a.txt", filePath = "docs/a.txt",
                status = ProcessingStatus.COMPLETED, createdAt = now, updatedAt = now,
            )
        )
    }
}
