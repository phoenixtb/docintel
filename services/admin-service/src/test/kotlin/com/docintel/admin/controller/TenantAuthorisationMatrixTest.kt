package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.domain.CacheStatsScope
import com.docintel.admin.dto.ActiveModelInfo
import com.docintel.admin.dto.ActiveModels
import com.docintel.admin.dto.CacheStats
import com.docintel.admin.dto.ClearCacheResponse
import com.docintel.admin.dto.HealthStatus
import com.docintel.admin.dto.ModelProfile
import com.docintel.admin.dto.PlatformSettings
import com.docintel.admin.dto.SystemHealth
import com.docintel.admin.dto.SystemStats
import com.docintel.admin.dto.TenantSettings
import com.docintel.admin.dto.TenantUsage
import com.docintel.admin.dto.UserPreferences
import com.docintel.admin.service.ActiveModelsService
import com.docintel.admin.service.AnalyticsServiceClient
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.DocumentServiceClient
import com.docintel.admin.service.HealthService
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.PlatformSettingsService
import com.docintel.admin.service.ProvisioningService
import com.docintel.admin.service.RagServiceClient
import com.docintel.admin.service.RoleGrantTarget
import com.docintel.admin.service.StatsService
import com.docintel.admin.service.UserPreferencesService
import com.docintel.admin.service.ZitadelService
import com.docintel.admin.support.TestServices
import com.docintel.admin.support.asGatewayUser
import com.docintel.admin.support.asService
import com.docintel.admin.tenant.PlatformOnly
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
import org.junit.jupiter.params.provider.ValueSource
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

private const val TARGET_TENANT = "tenant-a"

/** How a route is authorised inside admin-service. */
enum class Access {
    /** `@PlatformOnly`: a user with platform_admin, never a service. */
    PLATFORM,

    /** A `{tenantId}` path variable: the caller's own tenant, or any for a platform admin. */
    TENANT_PATH,

    /** Acts on the caller's own tenant or user (or reports health): any authenticated caller. */
    OWN,
}

/** Every admin-service route, with a request that succeeds when authorised. */
enum class AdminRoute(
    val method: HttpMethod,
    val pattern: String,
    val access: Access,
    val body: String? = null,
    val successStatus: Int = 200,
) {
    HEALTH(HttpMethod.GET, "/internal/health", Access.OWN),
    SYSTEM_STATS(HttpMethod.GET, "/internal/stats", Access.PLATFORM),
    CACHE_STATS(HttpMethod.GET, "/internal/cache/stats", Access.OWN),
    CLEAR_ALL_CACHE(HttpMethod.POST, "/internal/cache/clear", Access.PLATFORM),
    CLEAR_TENANT_CACHE(HttpMethod.POST, "/internal/cache/clear/{tenantId}", Access.TENANT_PATH),
    LIST_TENANTS(HttpMethod.GET, "/internal/tenants", Access.PLATFORM),
    CREATE_TENANT(HttpMethod.POST, "/internal/tenants", Access.PLATFORM, """{"id":"matrix-new","name":"New"}"""),
    GET_USAGE(HttpMethod.GET, "/internal/tenants/{tenantId}/usage", Access.TENANT_PATH),
    UPDATE_TENANT(HttpMethod.PUT, "/internal/tenants/{tenantId}", Access.PLATFORM, """{"name":"Renamed"}"""),
    DELETE_TENANT(HttpMethod.DELETE, "/internal/tenants/{tenantId}", Access.PLATFORM, successStatus = 202),
    GET_TENANT_DELETION(HttpMethod.GET, "/internal/tenants/{tenantId}/deletion", Access.PLATFORM),
    LIST_USERS(HttpMethod.GET, "/internal/tenants/{tenantId}/users", Access.TENANT_PATH),
    ASSIGN_ROLE(HttpMethod.PUT, "/internal/tenants/{tenantId}/users/{userId}/role", Access.TENANT_PATH, """{"role":"tenant_user"}"""),
    GET_PLATFORM_SETTINGS(HttpMethod.GET, "/internal/platform/settings", Access.PLATFORM),
    UPDATE_PLATFORM_SETTINGS(HttpMethod.PUT, "/internal/platform/settings", Access.PLATFORM, """{"llmModel":"m"}"""),
    GET_TENANT_SETTINGS(HttpMethod.GET, "/internal/tenants/{tenantId}/settings", Access.TENANT_PATH),
    UPDATE_TENANT_SETTINGS(HttpMethod.PATCH, "/internal/tenants/{tenantId}/settings", Access.TENANT_PATH, """{"llmModel":"m"}"""),
    GET_PREFERENCES(HttpMethod.GET, "/internal/users/me/preferences", Access.OWN),
    UPDATE_PREFERENCES(HttpMethod.PATCH, "/internal/users/me/preferences", Access.OWN, """{"thinkingMode":true}"""),
    LIST_PLATFORM_PROFILES(HttpMethod.GET, "/internal/model-profiles", Access.PLATFORM),
    CREATE_PLATFORM_PROFILE(HttpMethod.POST, "/internal/model-profiles", Access.PLATFORM, """{"modelPattern":"m*"}"""),
    UPDATE_PLATFORM_PROFILE(HttpMethod.PUT, "/internal/model-profiles/{id}", Access.PLATFORM, """{"modelPattern":"m*"}"""),
    DELETE_PLATFORM_PROFILE(HttpMethod.DELETE, "/internal/model-profiles/{id}", Access.PLATFORM, successStatus = 204),
    LIST_TENANT_PROFILES(HttpMethod.GET, "/internal/tenants/{tenantId}/model-profiles", Access.TENANT_PATH),
    CREATE_TENANT_PROFILE(HttpMethod.POST, "/internal/tenants/{tenantId}/model-profiles", Access.TENANT_PATH, """{"modelPattern":"m*"}"""),
    UPDATE_TENANT_PROFILE(HttpMethod.PUT, "/internal/tenants/{tenantId}/model-profiles/{id}", Access.TENANT_PATH, """{"modelPattern":"m*"}"""),
    DELETE_TENANT_PROFILE(HttpMethod.DELETE, "/internal/tenants/{tenantId}/model-profiles/{id}", Access.TENANT_PATH, successStatus = 204),
    SEED_TENANT_PROFILES(HttpMethod.POST, "/internal/tenants/{tenantId}/model-profiles/seed", Access.TENANT_PATH),
    ACTIVE_MODELS(HttpMethod.GET, "/internal/active-models", Access.OWN);

    fun path(tenantId: String): String =
        pattern.replace("{tenantId}", tenantId).replace("{userId}", "user-1").replace("{id}", "profile-1")
}

/** Who calls: four gateway users and one backend service. */
enum class TestCaller(val tenantId: String, val role: String, val viaGateway: Boolean) {
    PLATFORM_ADMIN("platform", "platform_admin", viaGateway = true),
    TENANT_ADMIN_OF_A("tenant-a", "tenant_admin", viaGateway = true),
    TENANT_ADMIN_OF_B("tenant-b", "tenant_admin", viaGateway = true),
    TENANT_USER_OF_A("tenant-a", "tenant_user", viaGateway = true),

    /**
     * Another backend with a well-formed service token for tenant A, beside headers that
     * claim platform_admin. No backend calls admin-service, so it holds no backend's key and
     * refuses the token on every route.
     */
    SERVICE_FOR_A("tenant-a", "platform_admin", viaGateway = false),
}

enum class Expectation(val status: Int?, val code: String?) {
    /** The route's own success status. */
    OK(null, null),
    PLATFORM(403, "PLATFORM_ADMIN_REQUIRED"),
    SCOPE(403, "TENANT_SCOPE_VIOLATION"),
    ROLE(403, "ROLE_ASSIGNMENT_FORBIDDEN"),

    /** The credential itself is refused; no handler runs. */
    REFUSED(403, "FORBIDDEN"),
}

/**
 * Service-side authorisation matrix: every admin-service route × every kind of caller, with
 * tenant routes targeting tenant A. Whether a tenant user may call a tenant admin endpoint at
 * all is OPA's decision at the gateway (config/opa/tests); the service enforces platform-only
 * operations, tenant scope and role assignment.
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
    @MockkBean private lateinit var healthService: HealthService
    @MockkBean private lateinit var userPreferencesService: UserPreferencesService
    @MockkBean private lateinit var activeModelsService: ActiveModelsService

    companion object {
        @JvmStatic
        fun matrix(): List<Arguments> {
            val ok = Expectation.OK
            val platform = Expectation.PLATFORM
            val scope = Expectation.SCOPE
            val role = Expectation.ROLE
            val refused = Expectation.REFUSED
            // route                                   platform_admin  tenant_admin A  tenant_admin B  tenant_user A  service A
            val rows = listOf(
                row(AdminRoute.HEALTH,                   ok,            ok,             ok,             ok,            refused),
                row(AdminRoute.SYSTEM_STATS,             ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.CACHE_STATS,              ok,            ok,             ok,             ok,            refused),
                row(AdminRoute.CLEAR_ALL_CACHE,          ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.CLEAR_TENANT_CACHE,       ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.LIST_TENANTS,             ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.CREATE_TENANT,            ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.GET_USAGE,                ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.UPDATE_TENANT,            ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.DELETE_TENANT,            ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.GET_TENANT_DELETION,      ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.LIST_USERS,               ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.ASSIGN_ROLE,              ok,            ok,             scope,          role,          refused),
                row(AdminRoute.GET_PLATFORM_SETTINGS,    ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.UPDATE_PLATFORM_SETTINGS, ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.GET_TENANT_SETTINGS,      ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.UPDATE_TENANT_SETTINGS,   ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.GET_PREFERENCES,          ok,            ok,             ok,             ok,            refused),
                row(AdminRoute.UPDATE_PREFERENCES,       ok,            ok,             ok,             ok,            refused),
                row(AdminRoute.LIST_PLATFORM_PROFILES,   ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.CREATE_PLATFORM_PROFILE,  ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.UPDATE_PLATFORM_PROFILE,  ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.DELETE_PLATFORM_PROFILE,  ok,            platform,       platform,       platform,      refused),
                row(AdminRoute.LIST_TENANT_PROFILES,     ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.CREATE_TENANT_PROFILE,    ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.UPDATE_TENANT_PROFILE,    ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.DELETE_TENANT_PROFILE,    ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.SEED_TENANT_PROFILES,     ok,            ok,             scope,          ok,            refused),
                row(AdminRoute.ACTIVE_MODELS,            ok,            ok,             ok,             ok,            refused),
            )
            return rows.flatten()
        }

        private fun row(route: AdminRoute, vararg perCaller: Expectation): List<Arguments> {
            require(perCaller.size == TestCaller.entries.size) { "$route needs one expectation per caller" }
            return TestCaller.entries.zip(perCaller.toList()) { caller, expected -> Arguments.of(route, caller, expected) }
        }
    }

    @BeforeEach
    fun setUp() {
        jdbcTemplate.execute("DELETE FROM admin.users")
        jdbcTemplate.execute("DELETE FROM admin.user_preferences")
        jdbcTemplate.execute("DELETE FROM admin.tenants")
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-a", "Tenant A")
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "tenant-b", "Tenant B")
        // A recorded deletion of the target tenant, so that reading it has something to answer.
        jdbcTemplate.execute("DELETE FROM admin.tenant_deletion_tasks")
        jdbcTemplate.update(
            """
            INSERT INTO admin.tenant_deletion_tasks (tenant_id, status, step, next_attempt_at, requested_at, updated_at)
            VALUES ('tenant-a', 'PENDING', 'PURGE_DOCUMENTS', NOW(), NOW(), NOW())
            """.trimIndent(),
        )

        every { healthService.checkSystemHealth() } returns SystemHealth(HealthStatus.UP, emptyMap())
        every { statsService.getSystemStats(any()) } returns SystemStats(0, 0, 0, 0, null)
        every { statsService.listTenants() } returns emptyList()
        every { statsService.getTenantUsage(any()) } answers {
            TenantUsage(firstArg(), 0, 0, 0L, 0L, 0.0, 0L, null)
        }
        every { cacheService.getCacheStats(any()) } returns CacheStats(0, 0, null, null)
        every { cacheService.clearAllCache() } returns ClearCacheResponse(true, 0, null)
        every { cacheService.clearTenantCache(any()) } answers { ClearCacheResponse(true, 1, firstArg()) }
        every { zitadelService.getUsersByTenant(any()) } returns emptyList()
        every { zitadelService.findRoleGrantTarget(any(), any()) } answers {
            RoleGrantTarget(
                firstArg(), "org-${firstArg<String>()}", secondArg(),
                ZitadelService.ZitadelGrant("grant-1", "project-1", listOf("tenant_user"), ZitadelService.GRANT_ACTIVE),
            )
        }
        every { zitadelService.writeRoleGrant(any(), any()) } just runs
        every { zitadelService.ensureTenantOrganisation(any(), any()) } just runs
        every { zitadelService.deactivateTenantOrganisation(any()) } just runs
        every { platformSettingsService.getPlatformSettings() } returns PlatformSettings(null, null, null)
        every { platformSettingsService.updatePlatformSettings(any()) } returns PlatformSettings("m", null, null)
        every { platformSettingsService.getTenantSettings(any()) } returns tenantSettings()
        every { platformSettingsService.updateTenantSettings(any(), any()) } returns tenantSettings()
        every { userPreferencesService.getPreferences(any(), any()) } returns UserPreferences()
        every { userPreferencesService.updatePreferences(any(), any(), any()) } returns UserPreferences(thinkingMode = true)
        every { activeModelsService.get(any()) } returns activeModels()
        every { modelProfileService.listPlatformProfiles() } returns emptyList()
        every { modelProfileService.createPlatformProfile(any()) } returns profile(null)
        every { modelProfileService.updatePlatformProfile(any(), any()) } returns profile(null)
        every { modelProfileService.deletePlatformProfile(any()) } returns true
        every { modelProfileService.listTenantProfiles(any()) } returns emptyList()
        every { modelProfileService.createTenantProfile(any(), any()) } answers { profile(firstArg()) }
        every { modelProfileService.updateTenantProfile(any(), any(), any()) } answers { profile(firstArg()) }
        every { modelProfileService.deleteTenantProfile(any(), any()) } returns true
        every { modelProfileService.seedTenantProfiles(any()) } returns emptyList()
        every { documentServiceClient.purgeTenant(any()) } returns 0L
        every { ragServiceClient.deleteAllConversations(any()) } just runs
        every { analyticsServiceClient.deleteTenantData(any()) } just runs
        every { provisioningService.createTenantBucket(any()) } just runs
        every { provisioningService.deleteQdrantCollection(any()) } just runs
        every { provisioningService.purgeTenantBucket(any()) } returns 0
    }

    @ParameterizedTest(name = "{1} calls {0}: {2}")
    @MethodSource("matrix")
    fun `every route enforces the authorisation matrix`(
        route: AdminRoute,
        caller: TestCaller,
        expected: Expectation,
    ) {
        val result = mockMvc.perform(request(route.method, route.path(TARGET_TENANT), caller, route.body))
            .andExpect(status().`is`(expected.status ?: route.successStatus))
        expected.code?.let { result.andExpect(jsonPath("$.error.code").value(it)) }

        when (expected) {
            Expectation.PLATFORM, Expectation.SCOPE -> verify { serviceCollaborators() wasNot Called }
            Expectation.ROLE -> verify { zitadelService wasNot Called }
            Expectation.REFUSED -> verify { serviceCollaborators() wasNot Called }
            Expectation.OK -> Unit
        }
    }

    @Test
    fun `the matrix classifies every admin-service route, and exactly the platform routes are @PlatformOnly`() {
        val handlers = handlerMapping.handlerMethods
            .filter { (_, handler) -> handler.beanType.packageName.startsWith("com.docintel.admin") }
            .flatMap { (info, handler) ->
                info.patternValues.flatMap { pattern ->
                    // A mapping without an HTTP method answers every method: give it a key no
                    // AdminRoute has, so it fails the comparison below instead of escaping it.
                    val methods = info.methodsCondition.methods.map { it.name }.ifEmpty { listOf("ANY") }
                    methods.map { "$it $pattern" to handler.hasMethodAnnotation(PlatformOnly::class.java) }
                }
            }
            .toMap()

        assertEquals(AdminRoute.entries.map { "${it.method.name()} ${it.pattern}" }.toSet(), handlers.keys)
        val misclassified = AdminRoute.entries.filter { route ->
            handlers.getValue("${route.method.name()} ${route.pattern}") != (route.access == Access.PLATFORM)
        }
        assertTrue(misclassified.isEmpty(), "@PlatformOnly does not match the matrix for: $misclassified")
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

    // ---- Tenant identity -------------------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["GET", "PATCH"])
    fun `a gateway token without a user cannot read or change preferences`(method: String) {
        // A machine token has no `sub`; preferences belong to a user.
        mockMvc.perform(
            MockMvcRequestBuilders.request(HttpMethod.valueOf(method), "/internal/users/me/preferences")
                .asGatewayUser("tenant-a", "tenant_user", userId = null)
                .contentType("application/json").content("""{"thinkingMode":true}""")
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("USER_IDENTITY_MISSING"))

        verify { userPreferencesService wasNot Called }
    }

    @ParameterizedTest(name = "tenant claim = \"{0}\"")
    @ValueSource(strings = ["", "   "])
    fun `a gateway request with a blank tenant is refused before any handler runs`(blankTenant: String) {
        mockMvc.perform(MockMvcRequestBuilders.get("/internal/cache/stats").asGatewayUser(blankTenant, "platform_admin"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))

        verify { serviceCollaborators() wasNot Called }
    }

    @Test
    fun `a service token is refused whichever backend signed it and whatever tenant it names`() {
        for (service in TestServices.keys.keys) {
            for (tenant in listOf("tenant-a", null)) {
                mockMvc.perform(MockMvcRequestBuilders.get("/internal/health").asService(tenant, service))
                    .andExpect(status().isForbidden)
                    .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
            }
        }

        verify { serviceCollaborators() wasNot Called }
    }

    @Test
    fun `a tenant admin whose token names no tenant does not act as tenant default`() {
        // Before tenant identity was required, the context fell back to tenant "default", which
        // passed the scope check for /tenants/default/** and returned that tenant's settings.
        val request = MockMvcRequestBuilders.get("/internal/tenants/default/settings")
            .asGatewayUser(tenantId = null, role = "tenant_admin")
            .header("X-Tenant-Id", "default")

        mockMvc.perform(request)
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_IDENTITY_MISSING"))

        verify { platformSettingsService wasNot Called }
    }

    @Test
    fun `an unauthenticated request without a tenant is refused as unauthenticated, so authentication runs first`() {
        mockMvc.perform(MockMvcRequestBuilders.get("/internal/health"))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
    }

    // ---- Cache scope -----------------------------------------------------------------------

    @Test
    fun `cache stats are counted for the whole cache for a platform admin`() {
        mockMvc.perform(request(HttpMethod.GET, "/internal/cache/stats", TestCaller.PLATFORM_ADMIN, null))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.hitRate").doesNotExist())

        verify(exactly = 1) { cacheService.getCacheStats(CacheStatsScope.AllTenants) }
    }

    @Test
    fun `cache stats are counted for the caller's tenant for a tenant admin`() {
        mockMvc.perform(request(HttpMethod.GET, "/internal/cache/stats", TestCaller.TENANT_ADMIN_OF_B, null))
            .andExpect(status().isOk)

        verify(exactly = 1) { cacheService.getCacheStats(CacheStatsScope.OneTenant("tenant-b")) }
    }

    @Test
    fun `system stats count the whole cache for a platform admin`() {
        mockMvc.perform(request(HttpMethod.GET, "/internal/stats", TestCaller.PLATFORM_ADMIN, null))
            .andExpect(status().isOk)

        verify(exactly = 1) { statsService.getSystemStats(CacheStatsScope.AllTenants) }
    }

    // ---- Unsigned headers ------------------------------------------------------------------

    @Test
    fun `a gateway user cannot raise their role with a header beside the token`() {
        mockMvc.perform(
            MockMvcRequestBuilders.get("/internal/tenants")
                .asGatewayUser("tenant-a", "tenant_admin")
                .header("X-User-Role", "platform_admin")
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("PLATFORM_ADMIN_REQUIRED"))

        verify { serviceCollaborators() wasNot Called }
    }

    @Test
    fun `a gateway user cannot move to another tenant with a header beside the token`() {
        mockMvc.perform(
            MockMvcRequestBuilders.get("/internal/tenants/tenant-b/settings")
                .asGatewayUser("tenant-a", "tenant_admin")
                .header("X-Tenant-Id", "tenant-b")
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("TENANT_SCOPE_VIOLATION"))

        verify { platformSettingsService wasNot Called }
    }

    @Test
    fun `preferences are stored for the user in the token, not for a user named in a header`() {
        mockMvc.perform(
            MockMvcRequestBuilders.get("/internal/users/me/preferences")
                .asGatewayUser("tenant-a", "tenant_user", userId = "user-in-token")
                .header("X-User-Id", "someone-else")
        )
            .andExpect(status().isOk)

        verify(exactly = 1) { userPreferencesService.getPreferences("user-in-token", "tenant-a") }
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

        verify(exactly = 1) { zitadelService.writeRoleGrant(match { it.userId == "user-1" && it.orgId == "org-tenant-a" }, "tenant_admin") }
    }

    @Test
    fun `platform admin makes a user of any tenant a platform admin`() {
        mockMvc.perform(assignRole(TestCaller.PLATFORM_ADMIN, "tenant-a", "platform_admin"))
            .andExpect(status().isOk)

        verify(exactly = 1) { zitadelService.writeRoleGrant(match { it.userId == "user-1" && it.orgId == "org-tenant-a" }, "platform_admin") }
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


    // ---- helpers ---------------------------------------------------------------------------

    private fun serviceCollaborators(): List<Any> = listOf(
        zitadelService, statsService, platformSettingsService, modelProfileService, cacheService,
        documentServiceClient, ragServiceClient, analyticsServiceClient, provisioningService,
        healthService, userPreferencesService, activeModelsService,
    )

    private fun assignRole(caller: TestCaller, tenantId: String, role: String) =
        request(HttpMethod.PUT, "/internal/tenants/$tenantId/users/user-1/role", caller, """{"role":"$role"}""")

    private fun request(method: HttpMethod, path: String, caller: TestCaller, body: String?): MockHttpServletRequestBuilder =
        MockMvcRequestBuilders.request(method, path)
            .let {
                if (caller.viaGateway) it.asGatewayUser(caller.tenantId, caller.role, userId = "caller-${caller.name.lowercase()}")
                // The headers are what a caller hoping to be read as an admin would add.
                else it.asService(caller.tenantId)
                    .header("X-User-Role", caller.role)
                    .header("X-User-Id", "user-of-service")
                    .header("X-Tenant-Id", caller.tenantId)
            }
            .apply { if (body != null) contentType("application/json").content(body) }

    private fun tenantSettings() = TenantSettings(null, null, null, "m", null, null)

    private fun activeModels(): ActiveModels {
        val info = ActiveModelInfo(model = "m", kind = "chat", source = "env", envFallback = "m")
        return ActiveModels(info, info.copy(kind = "vlm"), info.copy(kind = "embed", tunable = false), info.copy(kind = "rerank"))
    }

    private fun profile(tenantId: String?) = ModelProfile(
        id = "profile-1", scope = if (tenantId == null) "platform" else "tenant", tenantId = tenantId,
        modelPattern = "m*", displayName = null,
        temperature = null, topP = null, maxTokens = null, frequencyPenalty = null, presencePenalty = null,
        repetitionPenalty = null, topK = null, minP = null, thinkingTemperature = null, thinkingTopP = null,
        thinkingMaxTokens = null, thinkingFrequencyPenalty = null, thinkingPresencePenalty = null,
        thinkingRepetitionPenalty = null, thinkingTopK = null, thinkingMinP = null, thinkingBudget = null,
        streamThinking = null, kind = null, notes = null,
        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )
}
