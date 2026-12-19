package com.docintel.document.tenant

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.support.asGatewayUser
import com.docintel.document.support.asService
import com.docintel.document.repository.DocumentRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.containsString
import java.util.UUID
import kotlin.test.assertEquals

/**
 * No request and no off-request code acts as tenant `default` (an ordinary seeded tenant) for
 * want of a tenant: requests without one are refused, and a thread without one sees no rows.
 */
@AutoConfigureMockMvc
class TenantIdentityTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var documentRepository: DocumentRepository
    @Autowired private lateinit var jdbcTemplate: JdbcTemplate

    private val defaultTenantFile = "default-tenant-${UUID.randomUUID()}.txt"

    @BeforeEach
    fun setUp() {
        documentRepository.save(document("default", defaultTenantFile))
    }

    @AfterEach
    fun tearDown() {
        TenantContextHolder.clear()
        documentRepository.deleteAllInBatch()
        jdbcTemplate.update("DELETE FROM documents.documents WHERE filename LIKE 'rls-%'")
    }

    // ---- Requests ----------------------------------------------------------------------------

    @Test
    fun `a service request whose token names no tenant is refused and does not list tenant default's documents`() {
        mockMvc.perform(get("/internal/documents").asService(tenantId = null))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))
            .andExpect(content().string(not(containsString(defaultTenantFile))))
    }

    @Test
    fun `a gateway request whose token names no tenant is refused and does not list tenant default's documents`() {
        mockMvc.perform(get("/internal/documents").asGatewayUser(tenantId = null))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))
            .andExpect(content().string(not(containsString(defaultTenantFile))))
    }

    @ParameterizedTest(name = "tenant = \"{0}\"")
    @ValueSource(strings = ["", "  "])
    fun `a service request signed for a blank tenant is refused`(blank: String) {
        mockMvc.perform(get("/internal/documents/stats").asService(tenantId = blank))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))
    }

    @Test
    fun `an unauthenticated request without a tenant is refused as unauthenticated, so authentication runs first`() {
        mockMvc.perform(get("/internal/documents"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
    }

    @Test
    fun `a gateway request with a tenant header but no tenant in its token is refused`() {
        mockMvc.perform(
            get("/internal/documents").asGatewayUser(tenantId = null).header("X-Tenant-Id", "default")
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))
            .andExpect(content().string(not(containsString(defaultTenantFile))))
    }

    @Test
    fun `a service request without a tenant in its token cannot name one in a header`() {
        mockMvc.perform(get("/internal/documents").asService(tenantId = null).header("X-Tenant-Id", "default"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))
            .andExpect(content().string(not(containsString(defaultTenantFile))))
    }

    @Test
    fun `a request signed for tenant default still sees its documents`() {
        // As a user: a service caller has no clearance and is listed no documents.
        mockMvc.perform(get("/internal/documents").asGatewayUser("default"))
            .andExpect(status().isOk)
            .andExpect(content().string(containsString(defaultTenantFile)))
    }

    // ---- Off-request code under row-level security --------------------------------------------

    @Test
    fun `a thread without a tenant sees no tenant's rows under row-level security`() {
        insertMigratedDocuments()

        assertEquals(0, countVisibleToTheApplicationRole())
    }

    @Test
    fun `a scheduler that elevates to platform admin without a tenant sees every tenant's rows`() {
        insertMigratedDocuments()
        TenantContextHolder.setUserRole("platform_admin")

        assertEquals(2, countVisibleToTheApplicationRole())
    }

    @Test
    fun `a thread with a tenant sees only that tenant's rows`() {
        insertMigratedDocuments()
        TenantContextHolder.setTenantId("default")

        assertEquals(1, countVisibleToTheApplicationRole())
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** Rows in the Flyway-migrated `documents.documents`, which carries the RLS policies. */
    private fun insertMigratedDocuments() {
        for (tenant in listOf("default", "tenant-a")) {
            jdbcTemplate.update(
                "INSERT INTO documents.documents (id, tenant_id, filename, file_path) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), tenant, "rls-$tenant.txt", "docs/rls/$tenant",
            )
        }
    }

    /**
     * Counts the migrated rows as `docintel_app`, the role the policies apply to, on a connection
     * from [TenantAwareDataSource], so the session carries the thread's tenant context.
     */
    private fun countVisibleToTheApplicationRole(): Long =
        jdbcTemplate.execute(ConnectionCallback { connection ->
            connection.createStatement().use { statement ->
                statement.execute("GRANT USAGE ON SCHEMA documents TO docintel_app")
                statement.execute("SET ROLE docintel_app")
                try {
                    statement.executeQuery("SELECT count(*) FROM documents.documents WHERE filename LIKE 'rls-%'").use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                } finally {
                    statement.execute("RESET ROLE")
                }
            }
        })!!

    private fun document(tenantId: String, filename: String) = Document(
        id = UUID.randomUUID(),
        tenantId = tenantId,
        filename = filename,
        contentType = "text/plain",
        fileSize = 100L,
        filePath = "docs/${UUID.randomUUID()}/original.txt",
        status = ProcessingStatus.COMPLETED,
        chunkCount = 0,
        metadata = mutableMapOf(),
        createdAt = java.time.Instant.now(),
        updatedAt = java.time.Instant.now(),
    )

    private companion object {
    }
}
