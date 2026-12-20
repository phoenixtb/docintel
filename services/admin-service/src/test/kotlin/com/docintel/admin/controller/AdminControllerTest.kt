package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.domain.CacheStatsScope
import com.docintel.admin.dto.CacheStats
import com.docintel.admin.dto.ClearCacheResponse
import com.docintel.admin.dto.TenantQueryStats
import com.docintel.admin.dto.UpsertModelProfileRequest
import com.docintel.admin.repository.ModelProfileRepository
import com.docintel.admin.service.AnalyticsServiceClient
import com.docintel.admin.service.CacheService
import com.docintel.admin.support.asGatewayUser
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

@AutoConfigureMockMvc
class AdminControllerTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var jdbcTemplate: JdbcTemplate
    @Autowired private lateinit var modelProfileRepository: ModelProfileRepository

    @MockkBean private lateinit var cacheService: CacheService
    @MockkBean private lateinit var analyticsServiceClient: AnalyticsServiceClient

    @BeforeEach
    fun setUp() {
        jdbcTemplate.execute("DELETE FROM documents.documents")
        jdbcTemplate.execute("DELETE FROM admin.user_preferences")
        jdbcTemplate.execute("DELETE FROM admin.model_profiles")
        jdbcTemplate.execute("DELETE FROM admin.tenants")

        every { cacheService.getCacheStats(any()) } returns CacheStats(
            totalEntries = 100,
            avgLatencySavedMs = 50,
            oldestEntry = Instant.now().minusSeconds(3600),
            newestEntry = Instant.now()
        )
        every { cacheService.clearAllCache() } returns ClearCacheResponse(
            success = true, entriesCleared = 100, tenantId = null
        )
        every { cacheService.clearTenantCache(any()) } answers {
            ClearCacheResponse(success = true, entriesCleared = 10, tenantId = firstArg())
        }
        every { analyticsServiceClient.getTenantStats(any()) } returns TenantQueryStats(
            totalQueries = 3L, queriesLast24h = 1L, cacheHitRate = 0.0
        )
    }

    // All test endpoints are /internal/**, which InternalAuthFilter authenticates: each
    // request is a gateway-proxied user with an explicit tenant and role. The platform-wide
    // routes need a platform admin; tenant routes are called by a tenant admin of that tenant.
    private fun get(url: String, tenantId: String = "platform", role: String = "platform_admin", userId: String = "user-caller") =
        MockMvcRequestBuilders.get(url).asGatewayUser(tenantId, role, userId)

    private fun post(url: String, tenantId: String = "platform", role: String = "platform_admin") =
        MockMvcRequestBuilders.post(url).asGatewayUser(tenantId, role)

    // The other tests here would pass with no filter at all; these two prove that
    // InternalAuthFilter is registered in front of the real controllers.
    @Test
    fun `refuses a controller request that carries no internal token`() {
        mockMvc.perform(MockMvcRequestBuilders.post("/internal/cache/clear"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.code").value("FORBIDDEN"))

        verify(exactly = 0) { cacheService.clearAllCache() }
    }

    private fun org.springframework.test.web.servlet.ResultActions.andExpectProblem(status: Int, code: String) =
        andExpect(status().`is`(status))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().contentType("application/problem+json"))
            // Exactly the contract's members: Spring MVC would add `instance`, the internal path.
            .andExpect(jsonPath("$.keys()").value(org.hamcrest.Matchers.containsInAnyOrder("type", "title", "status", "detail", "code", "request_id")))
            .andExpect(jsonPath("$.status").value(status))
            .andExpect(jsonPath("$.code").value(code))

    @Test
    fun `a path nothing is served at is 404, not an internal error`() {
        mockMvc.perform(MockMvcRequestBuilders.get("/internal/no-such-thing").asGatewayUser("platform", "platform_admin"))
            .andExpectProblem(404, "NOT_FOUND")
    }

    @Test
    fun `a method the path does not take is 405 and names the ones it does`() {
        mockMvc.perform(MockMvcRequestBuilders.patch("/internal/tenants").asGatewayUser("platform", "platform_admin"))
            .andExpectProblem(405, "METHOD_NOT_ALLOWED")
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().exists("Allow"))
    }

    @Test
    fun `a body of another content type is 415`() {
        mockMvc.perform(
            MockMvcRequestBuilders.post("/internal/tenants").asGatewayUser("platform", "platform_admin")
                .contentType("text/plain").content("id=x")
        ).andExpectProblem(415, "UNSUPPORTED_MEDIA_TYPE")
    }

    @Test
    fun `updating a tenant that does not exist is 404 TENANT_NOT_FOUND`() {
        mockMvc.perform(
            MockMvcRequestBuilders.put("/internal/tenants/no-such-tenant").asGatewayUser("platform", "platform_admin")
                .contentType("application/json").content("""{"name": "Renamed"}""")
        ).andExpectProblem(404, "TENANT_NOT_FOUND")
    }

    @Test
    fun `refuses a controller request that carries only a user id`() {
        mockMvc.perform(MockMvcRequestBuilders.get("/internal/tenants").header("X-User-Id", "user-1"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.code").value("FORBIDDEN"))
    }

    @Test
    fun `GET health should return system health status`() {
        mockMvc.perform(get("/internal/health"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").exists())
    }

    @Test
    fun `GET stats should return correct counts`() {
        insertTestData()

        mockMvc.perform(get("/internal/stats"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.totalDocuments").value(3))
            .andExpect(jsonPath("$.totalChunks").value(6))   // SUM(chunk_count) = 2+2+2
            .andExpect(jsonPath("$.totalQueries").value(0))  // always 0 at system level
    }

    @Test
    fun `GET stats should return zero counts for empty database`() {
        mockMvc.perform(get("/internal/stats"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.totalDocuments").value(0))
            .andExpect(jsonPath("$.totalChunks").value(0))
            .andExpect(jsonPath("$.totalQueries").value(0))
    }

    @Test
    fun `GET cache stats should return cache statistics`() {
        mockMvc.perform(get("/internal/cache/stats"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.totalEntries").value(100))
            .andExpect(jsonPath("$.hitRate").doesNotExist())

        verify(exactly = 1) { cacheService.getCacheStats(CacheStatsScope.AllTenants) }
    }

    @Test
    fun `POST cache clear should clear all cache`() {
        mockMvc.perform(post("/internal/cache/clear"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.entriesCleared").value(100))
    }

    @Test
    fun `POST cache clear tenant should clear tenant cache`() {
        mockMvc.perform(post("/internal/cache/clear/tenant-1", "tenant-1", "tenant_admin"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.entriesCleared").value(10))
    }

    @Test
    fun `GET tenants should return list of tenants`() {
        insertTestData()

        mockMvc.perform(get("/internal/tenants"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").isArray)
            .andExpect(jsonPath("$.length()").value(2))
    }

    @Test
    fun `GET tenants should return empty list for no tenants`() {
        mockMvc.perform(get("/internal/tenants"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").isEmpty)
    }

    @Test
    fun `GET tenant usage delegates query stats to analytics-service`() {
        insertTestData()

        mockMvc.perform(get("/internal/tenants/tenant-1/usage", "tenant-1", "tenant_admin"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.tenantId").value("tenant-1"))
            .andExpect(jsonPath("$.documentCount").value(2))
            .andExpect(jsonPath("$.chunkCount").value(4))  // SUM(chunk_count) for tenant-1
            .andExpect(jsonPath("$.totalQueries").value(3))
    }

    @Test
    fun `GET tenant usage for non-existent tenant should return zeros`() {
        mockMvc.perform(get("/internal/tenants/non-existent/usage", "non-existent", "tenant_admin"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.documentCount").value(0))
            .andExpect(jsonPath("$.totalQueries").value(3))  // from mocked analytics client
    }

    @Test
    fun `GET tenant usage includes cacheHitRate from analytics-service`() {
        insertTestData()
        every { analyticsServiceClient.getTenantStats("tenant-1") } returns TenantQueryStats(
            totalQueries = 10L, queriesLast24h = 5L, cacheHitRate = 0.5
        )

        mockMvc.perform(get("/internal/tenants/tenant-1/usage", "tenant-1", "tenant_admin"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.cacheHitRate").value(0.5))
    }

    // -----------------------------------------------------------------------
    // User preferences endpoints
    // -----------------------------------------------------------------------

    @Test
    fun `GET user preferences returns defaults for new user`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")

        mockMvc.perform(
            get("/internal/users/me/preferences", "tenant-1", "tenant_user", userId = "user-abc")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.thinkingMode").value(false))
    }

    @Test
    fun `PATCH user preferences persists thinking mode`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")

        mockMvc.perform(
            MockMvcRequestBuilders.patch("/internal/users/me/preferences")
                .asGatewayUser("tenant-1", "tenant_user", userId = "user-abc")
                .contentType("application/json")
                .content("""{"thinkingMode": true}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.thinkingMode").value(true))
    }

    @Test
    fun `GET user preferences reflects previously saved value`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")
        jdbcTemplate.update(
            "INSERT INTO admin.user_preferences (user_id, tenant_id, key, value) VALUES (?, ?, ?, ?::jsonb)",
            "user-abc", "tenant-1", "thinking_mode", "true"
        )

        mockMvc.perform(
            get("/internal/users/me/preferences", "tenant-1", "tenant_user", userId = "user-abc")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.thinkingMode").value(true))
    }

    @Test
    fun `User preferences are isolated by user_id`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")
        jdbcTemplate.update(
            "INSERT INTO admin.user_preferences (user_id, tenant_id, key, value) VALUES (?, ?, ?, ?::jsonb)",
            "user-abc", "tenant-1", "thinking_mode", "true"
        )

        // Different user should get default false
        mockMvc.perform(
            get("/internal/users/me/preferences", "tenant-1", "tenant_user", userId = "user-xyz")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.thinkingMode").value(false))
    }

    // -----------------------------------------------------------------------
    // Platform model profiles never touch a tenant's profile
    // -----------------------------------------------------------------------

    @Test
    fun `PUT platform model profile returns 404 for a tenant profile id and leaves it unchanged`() {
        val tenantProfile = tenantProfileOfTenantOne()

        mockMvc.perform(
            MockMvcRequestBuilders.put("/internal/model-profiles/${tenantProfile.id}")
                .asGatewayUser("platform", "platform_admin")
                .contentType("application/json")
                .content("""{"modelPattern": "hijacked*"}""")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("MODEL_PROFILE_NOT_FOUND"))

        assertEquals("tenant-model*", modelProfileRepository.findById(tenantProfile.id)?.modelPattern)
    }

    @Test
    fun `DELETE platform model profile returns 404 for a tenant profile id and keeps it`() {
        val tenantProfile = tenantProfileOfTenantOne()

        mockMvc.perform(
            MockMvcRequestBuilders.delete("/internal/model-profiles/${tenantProfile.id}")
                .asGatewayUser("platform", "platform_admin")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("MODEL_PROFILE_NOT_FOUND"))

        assertEquals(tenantProfile.id, modelProfileRepository.findById(tenantProfile.id)?.id)
    }

    @Test
    fun `PUT and DELETE platform model profile act on a platform profile`() {
        val platformProfile = modelProfileRepository.create("platform", null, UpsertModelProfileRequest(modelPattern = "platform-model*"))

        mockMvc.perform(
            MockMvcRequestBuilders.put("/internal/model-profiles/${platformProfile.id}")
                .asGatewayUser("platform", "platform_admin")
                .contentType("application/json")
                .content("""{"modelPattern": "renamed*"}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.modelPattern").value("renamed*"))

        mockMvc.perform(
            MockMvcRequestBuilders.delete("/internal/model-profiles/${platformProfile.id}")
                .asGatewayUser("platform", "platform_admin")
        )
            .andExpect(status().isNoContent)

        assertEquals(null, modelProfileRepository.findById(platformProfile.id))
    }

    @Test
    fun `tenant model profile writes do not touch a platform profile`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")
        val platformProfile = modelProfileRepository.create("platform", null, UpsertModelProfileRequest(modelPattern = "platform-model*"))

        mockMvc.perform(
            MockMvcRequestBuilders.put("/internal/tenants/tenant-1/model-profiles/${platformProfile.id}")
                .asGatewayUser("tenant-1", "tenant_admin")
                .contentType("application/json")
                .content("""{"modelPattern": "hijacked*"}""")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("MODEL_PROFILE_NOT_FOUND"))
        mockMvc.perform(
            MockMvcRequestBuilders.delete("/internal/tenants/tenant-1/model-profiles/${platformProfile.id}")
                .asGatewayUser("tenant-1", "tenant_admin")
        )
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("MODEL_PROFILE_NOT_FOUND"))

        assertEquals("platform-model*", modelProfileRepository.findById(platformProfile.id)?.modelPattern)
    }

    private fun tenantProfileOfTenantOne() =
        run {
            jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")
            modelProfileRepository.create("tenant", "tenant-1", UpsertModelProfileRequest(modelPattern = "tenant-model*"))
        }

    private fun insertTestData() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-1", "Tenant One")
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-2", "Tenant Two")

        // chunk_count stored directly in documents.documents
        jdbcTemplate.update(
            "INSERT INTO documents.documents (id, tenant_id, filename, status, chunk_count) VALUES (?, ?, ?, ?, ?)",
            UUID.randomUUID(), "tenant-1", "doc1.txt", "COMPLETED", 2
        )
        jdbcTemplate.update(
            "INSERT INTO documents.documents (id, tenant_id, filename, status, chunk_count) VALUES (?, ?, ?, ?, ?)",
            UUID.randomUUID(), "tenant-1", "doc2.txt", "COMPLETED", 2
        )
        jdbcTemplate.update(
            "INSERT INTO documents.documents (id, tenant_id, filename, status, chunk_count) VALUES (?, ?, ?, ?, ?)",
            UUID.randomUUID(), "tenant-2", "doc3.txt", "PENDING", 2
        )
    }
}
