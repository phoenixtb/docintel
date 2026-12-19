package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.dto.ClearCacheResponse
import com.docintel.admin.service.AnalyticsServiceClient
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.DocumentServiceClient
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.ProvisioningService
import com.docintel.admin.service.RagServiceClient
import com.docintel.admin.service.ZitadelService.Companion.GRANT_ACTIVE
import com.docintel.admin.support.asGatewayUser
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import io.mockk.just
import io.mockk.runs
import io.mockk.verify
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PROJECT = "project-1"
private const val GAMMA_ORG = "org-gamma"
private const val PLATFORM_ORG = "org-platform"
private const val FOREIGN_ORG = "org-someone-else"
private const val ACTIVE = "ORGANIZATION_STATE_ACTIVE"
private const val INACTIVE = "ORGANIZATION_STATE_INACTIVE"

/**
 * Tenant creation, deletion and user listing against a stub Zitadel at the HTTP boundary (real
 * ZitadelService and WebClient, WireMock answering in the shapes of the Zitadel v4 API). The
 * other services the lifecycle calls are mocks; the tenant row and the organisation-id
 * reservation are real Postgres.
 *
 * The rules under test: when Zitadel fails, the API answers 502 IDENTITY_PROVIDER_ERROR, never
 * success and never an empty or guessed answer; an organisation admin-service did not create
 * is never adopted or granted the project; a non-tenant organisation is never deactivated.
 */
@AutoConfigureMockMvc
class TenantLifecycleZitadelTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var jdbcTemplate: JdbcTemplate

    @MockkBean private lateinit var provisioningService: ProvisioningService
    @MockkBean private lateinit var modelProfileService: ModelProfileService
    @MockkBean private lateinit var cacheService: CacheService
    @MockkBean private lateinit var documentServiceClient: DocumentServiceClient
    @MockkBean private lateinit var ragServiceClient: RagServiceClient
    @MockkBean private lateinit var analyticsServiceClient: AnalyticsServiceClient

    companion object {
        private val zitadel = WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }

        @JvmStatic
        @DynamicPropertySource
        fun zitadelProperties(registry: DynamicPropertyRegistry) {
            registry.add("zitadel.url") { "http://localhost:${zitadel.port()}" }
            registry.add("zitadel.pat") { "writer-pat" }
            registry.add("zitadel.project-id") { PROJECT }
            registry.add("zitadel.timeout") { "300ms" }
        }

        @JvmStatic
        @AfterAll
        fun stopZitadel() = zitadel.stop()
    }

    @BeforeEach
    fun setUp() {
        zitadel.resetAll()
        jdbcTemplate.execute("DELETE FROM admin.users")
        jdbcTemplate.execute("DELETE FROM admin.user_preferences")
        jdbcTemplate.execute("DELETE FROM admin.tenants")
        jdbcTemplate.execute("DELETE FROM admin.tenant_zitadel_orgs")

        every { provisioningService.createTenantBucket(any()) } just runs
        every { provisioningService.deleteQdrantCollection(any()) } just runs
        every { provisioningService.deleteTenantBucket(any()) } just runs
        every { modelProfileService.seedTenantProfiles(any()) } returns emptyList()
        every { cacheService.clearTenantCache(any()) } answers { ClearCacheResponse(true, 0, firstArg()) }
        every { documentServiceClient.deleteAllDocuments(any()) } just runs
        every { ragServiceClient.deleteAllConversations(any()) } just runs
        every { analyticsServiceClient.deleteTenantData(any()) } just runs
    }

    // ---- Tenant creation ---------------------------------------------------------------------

    @Test
    fun `creating a tenant reserves an organisation id, creates the organisation with it and grants it the project`() {
        stubOrgSearch("[]")
        stubOrgCreationEchoingTheRequestedId()
        stubGrantedProjects("[]", orgId = null)
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        createGamma().andExpect(status().isOk)

        val reserved = assertNotNull(reservedOrgId("gamma"))
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/v2/organizations"))
                .withHeader("Authorization", equalTo("Bearer writer-pat"))
                .withRequestBody(equalToJson("""{"name": "gamma", "organizationId": "$reserved"}"""))
        )
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants"))
                .withRequestBody(equalToJson("""{"grantedOrgId": "$reserved", "roleKeys": ["tenant_admin", "tenant_user"]}"""))
        )
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `a retry after a failed project grant finds its own organisation and adds only the grant`() {
        stubOrgSearch("[]")
        stubOrgCreationEchoingTheRequestedId()
        stubGrantedProjects("[]", orgId = null)
        stubProjectGrant(aResponse().withStatus(500))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))
        assertEquals(0, tenantRows("gamma"))
        val reserved = assertNotNull(reservedOrgId("gamma"))

        // Zitadel now has the organisation the first attempt created.
        zitadel.resetMappings()
        stubOrgSearch("""[{"id": "$reserved", "name": "gamma", "state": "$ACTIVE"}]""")
        stubGrantedProjects("[]", orgId = reserved)
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        createGamma().andExpect(status().isOk)

        zitadel.verify(1, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(
            2,
            postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants"))
                .withRequestBody(matchingJsonPath("$.grantedOrgId", equalTo(reserved)))
        )
        assertEquals(reserved, reservedOrgId("gamma"))
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `an own organisation that already holds the project grant needs no Zitadel write`() {
        reserveGammaOrg()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")

        createGamma().andExpect(status().isOk)

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
    }

    @Test
    fun `a tenant id that cannot be a bucket name is 400 and nothing is created anywhere`() {
        // An underscore, 54 characters, a trailing hyphen, an upper-case letter: each made a
        // tenant with a row and an organisation whose bucket could never be created.
        for (id in listOf("tenant_a", "a".repeat(54), "gamma-", "Gamma", "g")) {
            mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.post("/internal/tenants"))
                .contentType("application/json")
                .content("""{"id": "$id", "name": "Gamma"}"""))
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.startsWith("id: id must be 2 to 53 characters")))

            assertEquals(0, tenantRows(id), id)
        }
        assertEquals(0, zitadel.allServeEvents.size)
        verify(exactly = 0) { provisioningService.createTenantBucket(any()) }
    }

    @Test
    fun `an active organisation of the tenant's name that admin-service did not create is 409 and is never granted the project`() {
        stubOrgSearch("""[{"id": "$FOREIGN_ORG", "name": "Gamma", "state": "$ACTIVE"}]""")

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_CONFLICT"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/granted_projects/_search")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(0, tenantRows("gamma"))
        verify(exactly = 0) { provisioningService.createTenantBucket(any()) }
        verify(exactly = 0) { modelProfileService.seedTenantProfiles(any()) }
    }

    @Test
    fun `a deactivated organisation of the tenant's name is 409 even when admin-service created it`() {
        reserveGammaOrg()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$INACTIVE"}]""")

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_CONFLICT"))
            .andExpect(jsonPath("$.error.message").value(not(containsString("remove"))))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `an organisation of the tenant's name created by someone else between lookup and creation is 409, not adopted`() {
        stubOrgSearchSequence(first = "[]", then = """[{"id": "$FOREIGN_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(409)))

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_CONFLICT"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a concurrent creation of the same tenant that won the race is followed, not refused`() {
        reserveGammaOrg()
        stubOrgSearchSequence(first = "[]", then = """[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(409)))
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")

        createGamma().andExpect(status().isOk)

        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `an existing tenant id is 409 before any Zitadel call`() {
        insertGamma()

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ALREADY_EXISTS"))

        zitadel.verify(0, anyRequestedFor(anyUrl()))
        assertNull(reservedOrgId("gamma"))
    }

    @Test
    fun `a failed organisation creation is 502 and no tenant row is written`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(403)))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        verify(exactly = 0) { provisioningService.createTenantBucket(any()) }
    }

    @Test
    fun `an organisation creation answer without the requested id is 502, not success`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(okJson("{}")))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
    }

    // ---- Tenant deletion ---------------------------------------------------------------------

    @Test
    fun `deleting a tenant deactivates its organisation, deletes its data and retires the tenant id`() {
        insertGamma()
        reserveGammaOrg()
        stubTenantOrgForDeletion()
        stubDeactivate(okJson("""{"changeDate": "2026-12-16T00:00:00Z"}"""))

        deleteGamma()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))

        zitadel.verify(postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        verify(exactly = 1) { documentServiceClient.deleteAllDocuments("gamma") }
        assertEquals(0, tenantRows("gamma"))
        assertEquals(GAMMA_ORG, reservedOrgId("gamma"))
        assertTrue(retired("gamma"))
    }

    @Test
    fun `a deleted tenant's id is refused with 409 TENANT_ID_RETIRED before any Zitadel call`() {
        insertGamma()
        reserveGammaOrg()
        stubTenantOrgForDeletion()
        stubDeactivate(okJson("""{"changeDate": "2026-12-16T00:00:00Z"}"""))
        deleteGamma().andExpect(status().isOk)
        zitadel.resetAll()

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ID_RETIRED"))

        zitadel.verify(0, anyRequestedFor(anyUrl()))
        assertEquals(0, tenantRows("gamma"))
        verify(exactly = 0) { modelProfileService.seedTenantProfiles(any()) }
    }

    @Test
    fun `deleting a tenant created before reservations existed retires its id too`() {
        insertGamma()
        stubOrgSearch("[]")

        deleteGamma().andExpect(status().isOk)

        assertTrue(retired("gamma"))
        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ID_RETIRED"))
    }

    @Test
    fun `retiring an id twice keeps the first deletion time`() {
        jdbcTemplate.update(
            "INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id, deleted_at) VALUES (?, ?, ?)",
            "gamma", GAMMA_ORG, java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z")),
        )
        insertGamma()
        stubOrgSearch("[]")

        deleteGamma().andExpect(status().isOk)

        assertEquals(
            java.time.Instant.parse("2026-01-01T00:00:00Z"),
            jdbcTemplate.queryForObject("SELECT deleted_at FROM admin.tenant_zitadel_orgs WHERE tenant_id = 'gamma'", java.sql.Timestamp::class.java)!!.toInstant(),
        )
        assertEquals(GAMMA_ORG, reservedOrgId("gamma"))
    }

    @Test
    fun `deleting an unknown tenant is 404 before any Zitadel call`() {
        deleteGamma()
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("TENANT_NOT_FOUND"))

        zitadel.verify(0, anyRequestedFor(anyUrl()))
        verify(exactly = 0) { documentServiceClient.deleteAllDocuments(any()) }
    }

    @Test
    fun `the default tenant is never deleted`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "default", "Default")

        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.delete("/internal/tenants/default")))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_PROTECTED"))

        zitadel.verify(0, anyRequestedFor(anyUrl()))
        assertEquals(1, tenantRows("default"))
        verify(exactly = 0) { documentServiceClient.deleteAllDocuments(any()) }
    }

    @Test
    fun `the organisation that owns the DocIntel project is never deactivated`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$PLATFORM_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)

        deleteGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_PROTECTED"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations/$PLATFORM_ORG/deactivate")))
        assertEquals(1, tenantRows("gamma"))
        verify(exactly = 0) { documentServiceClient.deleteAllDocuments(any()) }
    }

    @Test
    fun `an organisation that holds no grant of the DocIntel project is never deactivated`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)
        stubGrantedProjects("[]")

        deleteGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_PROTECTED"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `a failed deactivation is 502 and no tenant data is deleted`() {
        insertGamma()
        stubTenantOrgForDeletion()
        stubDeactivate(aResponse().withStatus(500))

        deleteGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(1, tenantRows("gamma"))
        verify(exactly = 0) { documentServiceClient.deleteAllDocuments(any()) }
        verify(exactly = 0) { ragServiceClient.deleteAllConversations(any()) }
        verify(exactly = 0) { provisioningService.deleteQdrantCollection(any()) }
    }

    @Test
    fun `a failed organisation lookup on delete is 502 and no tenant data is deleted`() {
        insertGamma()
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/_search")).willReturn(aResponse().withStatus(503)))

        deleteGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(1, tenantRows("gamma"))
        verify(exactly = 0) { documentServiceClient.deleteAllDocuments(any()) }
    }

    @Test
    fun `an organisation that is already inactive is not deactivated again and deletion proceeds`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$INACTIVE"}]""")

        deleteGamma().andExpect(status().isOk)

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a tenant without an organisation is deleted without a Zitadel write`() {
        insertGamma()
        stubOrgSearch("[]")

        deleteGamma().andExpect(status().isOk)

        zitadel.verify(1, anyRequestedFor(anyUrl()))
        assertEquals(0, tenantRows("gamma"))
    }

    // ---- User listing ------------------------------------------------------------------------

    @Test
    fun `listing users returns each user with the role of their grant`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(
            okJson(
                """{"details": {"totalResult": "1"}, "result": [{"id": "u1", "userName": "ann", "human": {"profile": {"firstName": "Ann", "lastName": "Lee"}, "email": {"email": "ann@gamma.local"}}}]}"""
            )
        )
        stubUserGrants("u1", okJson("""{"result": [{"id": "g1", "projectId": "$PROJECT", "roleKeys": ["tenant_admin"], "state": "$GRANT_ACTIVE"}]}"""))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].id").value("u1"))
            .andExpect(jsonPath("$[0].email").value("ann@gamma.local"))
            .andExpect(jsonPath("$[0].name").value("Ann Lee"))
            .andExpect(jsonPath("$[0].role").value("tenant_admin"))

        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/users/_search")).withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
        )
    }

    @Test
    fun `a user whose DocIntel grant is deactivated, or who has none, is listed without a role`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(okJson("""{"result": [{"id": "u1", "userName": "ann"}, {"id": "u2", "userName": "bob"}, {"id": "u3", "userName": "cy"}]}"""))
        stubUserGrants("u1", okJson("""{"result": [{"id": "g1", "projectId": "$PROJECT", "roleKeys": ["tenant_admin"], "state": "USER_GRANT_STATE_INACTIVE"}]}"""))
        stubUserGrants("u2", okJson("""{"result": [{"id": "g2", "projectId": "other-project", "roleKeys": ["tenant_admin"], "state": "$GRANT_ACTIVE"}]}"""))
        stubUserGrants("u3", okJson("""{"result": [{"id": "g3", "projectId": "$PROJECT", "roleKeys": ["unknown_key"], "state": "$GRANT_ACTIVE"}]}"""))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].role").value(""))
            .andExpect(jsonPath("$[1].role").value(""))
            .andExpect(jsonPath("$[2].role").value(""))
    }

    @Test
    fun `listing users reads every page of the user search`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        val firstPage = (1..100).joinToString(",") { """{"id": "u$it", "userName": "user$it"}""" }
        stubUserSearchPage(offset = 0, okJson("""{"details": {"totalResult": "101"}, "result": [$firstPage]}"""))
        stubUserSearchPage(offset = 100, okJson("""{"details": {"totalResult": "101"}, "result": [{"id": "u101", "userName": "user101"}]}"""))
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(okJson("""{"result": []}""")))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(101))
            .andExpect(jsonPath("$[100].id").value("u101"))

        zitadel.verify(2, postRequestedFor(urlPathEqualTo("/management/v1/users/_search")))
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/users/_search"))
                .withRequestBody(equalToJson("""{"query": {"offset": 100, "limit": 100, "asc": true}, "sortingColumn": "USER_FIELD_NAME_CREATION_DATE"}"""))
        )
    }

    @Test
    fun `listing users pages on until a short page when Zitadel omits the total`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        val fullPage = (1..100).joinToString(",") { """{"id": "u$it", "userName": "user$it"}""" }
        stubUserSearchPage(offset = 0, okJson("""{"result": [$fullPage]}"""))
        stubUserSearchPage(offset = 100, okJson("""{"result": [{"id": "u101", "userName": "user101"}]}"""))
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(okJson("""{"result": []}""")))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(101))

        zitadel.verify(2, postRequestedFor(urlPathEqualTo("/management/v1/users/_search")))
    }

    @Test
    fun `listing users ends on an empty page after an exactly full one`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        val fullPage = (1..100).joinToString(",") { """{"id": "u$it", "userName": "user$it"}""" }
        stubUserSearchPage(offset = 0, okJson("""{"details": {"totalResult": "100"}, "result": [$fullPage]}"""))
        stubUserSearchPage(offset = 100, okJson("""{"details": {"totalResult": "100"}}"""))
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(okJson("""{"result": []}""")))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(100))

        zitadel.verify(2, postRequestedFor(urlPathEqualTo("/management/v1/users/_search")))
    }

    @Test
    fun `a tenant without an organisation has no users`() {
        stubOrgSearch("[]")

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(0))
    }

    @Test
    fun `a failed organisation lookup on the user list is 502, not an empty list`() {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/_search")).willReturn(aResponse().withStatus(503)))

        listGammaUsers()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    @Test
    fun `a failed user search is 502, not an empty list`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(aResponse().withStatus(403))

        listGammaUsers()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    @Test
    fun `a failed grant lookup for one user is 502, not that user listed with the lowest role`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(okJson("""{"result": [{"id": "u1", "userName": "ann"}]}"""))
        stubUserGrants("u1", aResponse().withStatus(500))

        listGammaUsers()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    // ---- helpers -----------------------------------------------------------------------------

    private fun tenantRows(id: String): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM admin.tenants WHERE id = ?", Int::class.java, id)!!

    private fun reservedOrgId(tenantId: String): String? =
        jdbcTemplate.queryForList("SELECT zitadel_org_id FROM admin.tenant_zitadel_orgs WHERE tenant_id = ?", String::class.java, tenantId)
            .singleOrNull()

    private fun retired(tenantId: String): Boolean =
        jdbcTemplate.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM admin.tenant_zitadel_orgs WHERE tenant_id = ? AND deleted_at IS NOT NULL)",
            Boolean::class.java, tenantId,
        ) == true

    private fun insertGamma() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "gamma", "Gamma")
    }

    /** As if an earlier attempt to create gamma had reserved GAMMA_ORG. */
    private fun reserveGammaOrg() {
        jdbcTemplate.update("INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id) VALUES (?, ?)", "gamma", GAMMA_ORG)
    }

    private fun stubOrgSearch(resultJson: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .withRequestBody(matchingJsonPath("$.queries[0].nameQuery.name", equalTo("gamma")))
                .willReturn(okJson("""{"result": $resultJson}"""))
        )
    }

    /** The first organisation search answers [first], every later one [then]. */
    private fun stubOrgSearchSequence(first: String, then: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .inScenario("org search").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(okJson("""{"result": $first}""")).willSetStateTo("searched")
        )
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .inScenario("org search").whenScenarioStateIs("searched")
                .willReturn(okJson("""{"result": $then}"""))
        )
    }

    /** Zitadel's AddOrganization answers with the id it was asked to use. */
    private fun stubOrgCreationEchoingTheRequestedId() {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations"))
                .willReturn(
                    okJson("""{"organizationId": "{{jsonPath request.body '$.organizationId'}}"}""")
                        .withTransformers("response-template")
                )
        )
    }

    private fun stubGrantedProjects(resultJson: String, orgId: String? = GAMMA_ORG) {
        val request = post(urlPathEqualTo("/management/v1/granted_projects/_search"))
        if (orgId != null) request.withHeader("x-zitadel-orgid", equalTo(orgId))
        zitadel.stubFor(request.willReturn(okJson("""{"result": $resultJson}""")))
    }

    private fun stubProjectGrant(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")).willReturn(response))
    }

    private fun stubProjectOwner(orgId: String) {
        zitadel.stubFor(
            get(urlPathEqualTo("/management/v1/projects/$PROJECT"))
                .willReturn(okJson("""{"project": {"id": "$PROJECT", "details": {"resourceOwner": "$orgId"}}}"""))
        )
    }

    /** gamma's organisation is active, holds the project grant, and the platform org owns the project. */
    private fun stubTenantOrgForDeletion() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")
    }

    private fun stubDeactivate(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")).willReturn(response))
    }

    private fun stubUserSearch(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/_search")).willReturn(response))
    }

    private fun stubUserSearchPage(offset: Int, response: ResponseDefinitionBuilder) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/users/_search"))
                .withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
                .withRequestBody(matchingJsonPath("$.query.offset", equalTo(offset.toString())))
                .willReturn(response)
        )
    }

    private fun stubUserGrants(userId: String, response: ResponseDefinitionBuilder) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/users/grants/_search"))
                .withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
                .withRequestBody(matchingJsonPath("$.queries[0].userIdQuery.userId", equalTo(userId)))
                .willReturn(response)
        )
    }

    private fun createGamma(): ResultActions =
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.post("/internal/tenants"))
            .contentType("application/json")
            .content("""{"id": "gamma", "name": "Gamma"}"""))

    private fun deleteGamma(): ResultActions =
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.delete("/internal/tenants/gamma")))

    private fun listGammaUsers(): ResultActions =
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.get("/internal/tenants/gamma/users")))

    private fun asPlatformAdmin(request: MockHttpServletRequestBuilder): MockHttpServletRequestBuilder =
        request.asGatewayUser("platform", "platform_admin", userId = "caller")
}
