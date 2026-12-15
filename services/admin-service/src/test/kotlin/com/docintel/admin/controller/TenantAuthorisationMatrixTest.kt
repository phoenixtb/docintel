package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.dto.ClearCacheResponse
import com.docintel.admin.dto.ModelProfile
import com.docintel.admin.dto.TenantSettings
import com.docintel.admin.dto.TenantUsage
import com.docintel.admin.filter.HmacUtils
import com.docintel.admin.service.AnalyticsServiceClient
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.DocumentServiceClient
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.PlatformSettingsService
import com.docintel.admin.service.ProvisioningService
import com.docintel.admin.service.RagServiceClient
import com.docintel.admin.service.StatsService
import com.docintel.admin.service.ZitadelService
import com.ninjasquad.springmockk.MockkBean
import io.mockk.Called
import io.mockk.every
import io.mockk.just
import io.mockk.runs
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val TEST_SECRET = "test-internal-secret"
private const val TARGET_TENANT = "tenant-a"

/** Every admin-service handler with a `{tenantId}` path variable, with a request that succeeds when authorised. */
enum class TenantEndpoint(val method: HttpMethod, val pattern: String, val body: String?, val successStatus: Int) {
    CLEAR_TENANT_CACHE(HttpMethod.POST, "/internal/cache/clear/{tenantId}", null, 200),
    GET_USAGE(HttpMethod.GET, "/internal/tenants/{tenantId}/usage", null, 200),
    UPDATE_TENANT(HttpMethod.PUT, "/internal/tenants/{tenantId}", """{"name":"Renamed"}""", 200),
    DELETE_TENANT(HttpMethod.DELETE, "/internal/tenants/{tenantId}", null, 200),
    LIST_USERS(HttpMethod.GET, "/internal/tenants/{tenantId}/users", null, 200),
    ASSIGN_ROLE(HttpMethod.PUT, "/internal/tenants/{tenantId}/users/{userId}/role", """{"role":"tenant_user"}""", 200),
    GET_SETTINGS(HttpMethod.GET, "/internal/tenants/{tenantId}/settings", null, 200),
    UPDATE_SETTINGS(HttpMethod.PATCH, "/internal/tenants/{tenantId}/settings", """{"llmModel":"m"}""", 200),
    LIST_MODEL_PROFILES(HttpMethod.GET, "/internal/tenants/{tenantId}/model-profiles", null, 200),
    CREATE_MODEL_PROFILE(HttpMethod.POST, "/internal/tenants/{tenantId}/model-profiles", """{"modelPattern":"m*"}""", 200),
    UPDATE_MODEL_PROFILE(HttpMethod.PUT, "/internal/tenants/{tenantId}/model-profiles/{id}", """{"modelPattern":"m*"}""", 200),
    DELETE_MODEL_PROFILE(HttpMethod.DELETE, "/internal/tenants/{tenantId}/model-profiles/{id}", null, 204),
    SEED_MODEL_PROFILES(HttpMethod.POST, "/internal/tenants/{tenantId}/model-profiles/seed", null, 200);

    fun path(tenantId: String): String =
        pattern.replace("{tenantId}", tenantId).replace("{userId}", "user-1").replace("{id}", "profile-1")
}

/** The caller headers the gateway sets: tenant from the token, coarse role. */
enum class TestCaller(val tenantId: String, val role: String) {
    TENANT_USER_OF_A("tenant-a", "tenant_user"),
    TENANT_ADMIN_OF_A("tenant-a", "tenant_admin"),
    TENANT_ADMIN_OF_B("tenant-b", "tenant_admin"),
    PLATFORM_ADMIN("platform", "platform_admin"),
}

enum class Expectation(val status: Int?, val code: String?) {
    /** The endpoint's own success status. */
    OK(null, null),
    SCOPE(403, "TENANT_SCOPE_VIOLATION"),
    ROLE(403, "ROLE_ASSIGNMENT_FORBIDDEN"),
}

/**
 * Service-side authorisation matrix for tenant-scoped endpoints (target tenant A).
 *
 * The service checks tenant scope and role assignment only; whether a tenant user may call an
 * admin endpoint at all is OPA's decision at the gateway (config/opa/tests). A tenant user of A
 * therefore passes the service's checks on A's endpoints, except role assignment.
 */
@AutoConfigureMockMvc
class TenantAuthorisationMatrixTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private lateinit var handlerMapping: RequestMappingHandlerMapping

    @MockkBean private lateinit var zitadelService: ZitadelService
    @MockkBean private lateinit var statsService: StatsService
    @MockkBean private lateinit var platformSettingsService: PlatformSettingsService
    @MockkBean private lateinit var modelProfileService: ModelProfileService
    @MockkBean private lateinit var cacheService: CacheService
    @MockkBean private lateinit var documentServiceClient: DocumentServiceClient
    @MockkBean private lateinit var ragServiceClient: RagServiceClient
    @MockkBean private lateinit var analyticsServiceClient: AnalyticsServiceClient
    @MockkBean private lateinit var provisioningService: ProvisioningService

    companion object {
        @JvmStatic
        fun matrix(): List<Arguments> {
            val ok = Expectation.OK
            val scope = Expectation.SCOPE
            val role = Expectation.ROLE
            // endpoint                                     tenant_user A  tenant_admin A  tenant_admin B  platform_admin
            val rows = listOf(
                row(TenantEndpoint.CLEAR_TENANT_CACHE,   ok,           ok,             scope,          ok),
                row(TenantEndpoint.GET_USAGE,            ok,           ok,             scope,          ok),
                row(TenantEndpoint.UPDATE_TENANT,        ok,           ok,             scope,          ok),
                row(TenantEndpoint.DELETE_TENANT,        ok,           ok,             scope,          ok),
                row(TenantEndpoint.LIST_USERS,           ok,           ok,             scope,          ok),
                row(TenantEndpoint.ASSIGN_ROLE,          role,         ok,             scope,          ok),
                row(TenantEndpoint.GET_SETTINGS,         ok,           ok,             scope,          ok),
                row(TenantEndpoint.UPDATE_SETTINGS,      ok,           ok,             scope,          ok),
                row(TenantEndpoint.LIST_MODEL_PROFILES,  ok,           ok,             scope,          ok),
                row(TenantEndpoint.CREATE_MODEL_PROFILE, ok,           ok,             scope,          ok),
                row(TenantEndpoint.UPDATE_MODEL_PROFILE, ok,           ok,             scope,          ok),
                row(TenantEndpoint.DELETE_MODEL_PROFILE, ok,           ok,             scope,          ok),
                row(TenantEndpoint.SEED_MODEL_PROFILES,  ok,           ok,             scope,          ok),
            )
            return rows.flatten()
        }

        private fun row(endpoint: TenantEndpoint, vararg perCaller: Expectation): List<Arguments> =
            TestCaller.entries.zip(perCaller.toList()) { caller, expected -> Arguments.of(endpoint, caller, expected) }
    }

    @BeforeEach
    fun setUp() {
        jdbcTemplate.execute("DELETE FROM admin.users")
        jdbcTemplate.execute("DELETE FROM admin.user_preferences")
        jdbcTemplate.execute("DELETE FROM admin.tenants")
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-a", "Tenant A")
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-b", "Tenant B")

        every { cacheService.clearTenantCache(any()) } answers { ClearCacheResponse(true, 1, firstArg()) }
        every { statsService.getTenantUsage(any()) } answers {
            TenantUsage(firstArg(), 0, 0, 0L, 0L, 0.0, 0L, null)
        }
        every { zitadelService.getUsersByTenant(any()) } returns emptyList()
        every { zitadelService.updateUserRole(any(), any(), any()) } just runs
        every { zitadelService.deleteTenantGroup(any()) } just runs
        every { platformSettingsService.getTenantSettings(any()) } returns tenantSettings()
        every { platformSettingsService.updateTenantSettings(any(), any()) } returns tenantSettings()
        every { modelProfileService.listTenantProfiles(any()) } returns emptyList()
        every { modelProfileService.createTenantProfile(any(), any()) } answers { profile(firstArg()) }
        every { modelProfileService.updateTenantProfile(any(), any(), any()) } answers { profile(firstArg()) }
        every { modelProfileService.deleteTenantProfile(any(), any()) } returns true
        every { modelProfileService.seedTenantProfiles(any()) } returns emptyList()
        every { documentServiceClient.deleteAllDocuments(any()) } just runs
        every { ragServiceClient.deleteAllConversations(any()) } just runs
        every { analyticsServiceClient.deleteTenantData(any()) } just runs
        every { provisioningService.deleteQdrantCollection(any()) } just runs
        every { provisioningService.deleteTenantBucket(any()) } just runs
    }

    @ParameterizedTest(name = "{1} calls {0} on tenant-a: {2}")
    @MethodSource("matrix")
    fun `tenant-scoped endpoints enforce the authorisation matrix`(
        endpoint: TenantEndpoint,
        caller: TestCaller,
        expected: Expectation,
    ) {
        val result = mockMvc.perform(request(endpoint.method, endpoint.path(TARGET_TENANT), caller, endpoint.body))
            .andExpect(status().`is`(expected.status ?: endpoint.successStatus))
        expected.code?.let { result.andExpect(jsonPath("$.error.code").value(it)) }

        when (expected) {
            Expectation.SCOPE -> verify { serviceCollaborators() wasNot Called }
            Expectation.ROLE -> verify(exactly = 0) { zitadelService.updateUserRole(any(), any(), any()) }
            Expectation.OK -> Unit
        }
    }

    @Test
    fun `the matrix covers every handler that has a tenantId path variable`() {
        val tenantHandlers = handlerMapping.handlerMethods.keys.flatMap { info ->
            info.patternValues.filter { "{tenantId}" in it }
                .flatMap { pattern -> info.methodsCondition.methods.map { "${it.name} $pattern" } }
        }.toSet()

        assertEquals(TenantEndpoint.entries.map { "${it.method.name()} ${it.pattern}" }.toSet(), tenantHandlers)
    }

    @Test
    fun `every path variable that names a tenant is called tenantId, so the scope guard sees it`() {
        val variable = Regex("\\{([^}/]+)}")
        val misnamed = handlerMapping.handlerMethods.keys.flatMap { it.patternValues }.flatMap { pattern ->
            variable.findAll(pattern).map { it.groupValues[1] }
                .filter { it.contains("tenant", ignoreCase = true) && it != "tenantId" }
                .map { "$pattern ($it)" }
                .toList() +
                Regex("/tenants/\\{([^}/]+)}").findAll(pattern).map { it.groupValues[1] }
                    .filter { it != "tenantId" }.map { "$pattern ($it)" }.toList()
        }

        assertTrue(misnamed.isEmpty(), "tenant path variables not named tenantId: $misnamed")
    }

    // ---- Role escalation -------------------------------------------------------------------

    @Test
    fun `tenant admin cannot make a user of their own tenant a platform admin and Zitadel is never called`() {
        mockMvc.perform(assignRole(TestCaller.TENANT_ADMIN_OF_A, "tenant-a", "platform_admin"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("ROLE_ASSIGNMENT_FORBIDDEN"))

        verify { zitadelService wasNot Called }
    }

    @Test
    fun `tenant admin cannot make a user of another tenant a platform admin and Zitadel is never called`() {
        mockMvc.perform(assignRole(TestCaller.TENANT_ADMIN_OF_B, "tenant-a", "platform_admin"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_SCOPE_VIOLATION"))

        verify { zitadelService wasNot Called }
    }

    @Test
    fun `tenant admin cannot assign any role in another tenant and Zitadel is never called`() {
        mockMvc.perform(assignRole(TestCaller.TENANT_ADMIN_OF_B, "tenant-a", "tenant_admin"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_SCOPE_VIOLATION"))

        verify { zitadelService wasNot Called }
    }

    @Test
    fun `tenant admin makes a user of their own tenant a tenant admin`() {
        mockMvc.perform(assignRole(TestCaller.TENANT_ADMIN_OF_A, "tenant-a", "tenant_admin"))
            .andExpect(status().isOk)

        verify(exactly = 1) { zitadelService.updateUserRole("user-1", "tenant-a", "tenant_admin") }
    }

    @Test
    fun `platform admin makes a user of any tenant a platform admin`() {
        mockMvc.perform(assignRole(TestCaller.PLATFORM_ADMIN, "tenant-a", "platform_admin"))
            .andExpect(status().isOk)

        verify(exactly = 1) { zitadelService.updateUserRole("user-1", "tenant-a", "platform_admin") }
    }

    @Test
    fun `an unknown role is rejected with 400 UNKNOWN_ROLE before reaching Zitadel`() {
        mockMvc.perform(assignRole(TestCaller.PLATFORM_ADMIN, "tenant-a", "superuser"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("UNKNOWN_ROLE"))

        verify { zitadelService wasNot Called }
    }

    @Test
    fun `a role request without a role is rejected with 400 MALFORMED_REQUEST`() {
        mockMvc.perform(request(HttpMethod.PUT, "/internal/tenants/tenant-a/users/user-1/role", TestCaller.PLATFORM_ADMIN, "{}"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("MALFORMED_REQUEST"))

        verify { zitadelService wasNot Called }
    }

    @Test
    fun `a Zitadel failure on an authorised role change is 502, not a client error`() {
        every { zitadelService.updateUserRole(any(), any(), any()) } throws IllegalStateException("connection refused")

        mockMvc.perform(assignRole(TestCaller.TENANT_ADMIN_OF_A, "tenant-a", "tenant_user"))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun serviceCollaborators(): List<Any> = listOf(
        zitadelService, statsService, platformSettingsService, modelProfileService, cacheService,
        documentServiceClient, ragServiceClient, analyticsServiceClient, provisioningService,
    )

    private fun assignRole(caller: TestCaller, tenantId: String, role: String) =
        request(HttpMethod.PUT, "/internal/tenants/$tenantId/users/user-1/role", caller, """{"role":"$role"}""")

    // The internal token is the service-to-service form, HMAC(":tenantId:"), valid with any X-User-Id.
    private fun request(method: HttpMethod, path: String, caller: TestCaller, body: String?): MockHttpServletRequestBuilder =
        MockMvcRequestBuilders.request(method, path)
            .header("X-Internal-Service-Token", HmacUtils.compute(":${caller.tenantId}:", TEST_SECRET))
            .header("X-Tenant-Id", caller.tenantId)
            .header("X-User-Role", caller.role)
            .header("X-User-Id", "caller-${caller.name.lowercase()}")
            .apply { if (body != null) contentType("application/json").content(body) }

    private fun tenantSettings() = TenantSettings(null, null, null, "m", null, null)

    private fun profile(tenantId: String) = ModelProfile(
        id = "profile-1", scope = "tenant", tenantId = tenantId, modelPattern = "m*", displayName = null,
        temperature = null, topP = null, maxTokens = null, frequencyPenalty = null, presencePenalty = null,
        repetitionPenalty = null, topK = null, minP = null, thinkingTemperature = null, thinkingTopP = null,
        thinkingMaxTokens = null, thinkingFrequencyPenalty = null, thinkingPresencePenalty = null,
        thinkingRepetitionPenalty = null, thinkingTopK = null, thinkingMinP = null, thinkingBudget = null,
        streamThinking = null, kind = null, notes = null,
        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )
}
