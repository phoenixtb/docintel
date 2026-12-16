package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.dto.ClearCacheResponse
import com.docintel.admin.filter.HmacUtils
import com.docintel.admin.service.AnalyticsServiceClient
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.DocumentServiceClient
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.ProvisioningService
import com.docintel.admin.service.RagServiceClient
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import io.mockk.just
import io.mockk.runs
import io.mockk.verify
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

private const val PROJECT = "project-1"
private const val GAMMA_ORG = "org-gamma"
private const val ACTIVE = "ORGANIZATION_STATE_ACTIVE"
private const val INACTIVE = "ORGANIZATION_STATE_INACTIVE"

/**
 * Tenant creation, deletion and user listing against a stub Zitadel at the HTTP boundary (real
 * ZitadelService and WebClient, WireMock answering in the shapes of the Zitadel v4 API). The
 * other services the lifecycle calls are mocks; the tenant row is real Postgres.
 *
 * The rule under test: when Zitadel fails, the API answers 502 IDENTITY_PROVIDER_ERROR, never
 * success and never an empty or guessed answer.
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

        every { provisioningService.createQdrantCollection(any()) } just runs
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
    fun `creating a tenant creates its organisation and grants it the project`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(okJson("""{"organizationId": "$GAMMA_ORG"}""")))
        stubGrantedProjects("[]")
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        createGamma().andExpect(status().isOk)

        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/v2/organizations"))
                .withHeader("Authorization", equalTo("Bearer writer-pat"))
                .withRequestBody(equalToJson("""{"name": "gamma"}"""))
        )
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants"))
                .withRequestBody(equalToJson("""{"grantedOrgId": "$GAMMA_ORG", "roleKeys": ["tenant_admin", "tenant_user"]}"""))
        )
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `an active organisation of the same name is reused and only the missing project grant is added`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubGrantedProjects("[]")
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        createGamma().andExpect(status().isOk)

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `an organisation that already holds the project grant needs no Zitadel write`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")

        createGamma().andExpect(status().isOk)

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
    }

    @Test
    fun `a failed organisation creation is 502 and the tenant row is rolled back`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(403)))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        verify(exactly = 0) { provisioningService.createQdrantCollection(any()) }
    }

    @Test
    fun `an organisation creation answer without an id is 502, not success`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(okJson("{}")))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a failed project grant is 502 and the tenant row is rolled back while the new organisation stays`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(okJson("""{"organizationId": "$GAMMA_ORG"}""")))
        stubGrantedProjects("[]")
        stubProjectGrant(aResponse().withStatus(500))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(postRequestedFor(urlPathEqualTo("/v2/organizations")))
        verify(exactly = 0) { provisioningService.createQdrantCollection(any()) }
    }

    @Test
    fun `a deactivated organisation of the same name is 502 and nothing is written`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$INACTIVE"}]""")

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
    }

    // ---- Tenant deletion ---------------------------------------------------------------------

    @Test
    fun `deleting a tenant deactivates its organisation and deletes its data`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubDeactivate(okJson("""{"changeDate": "2026-12-16T00:00:00Z"}"""))

        deleteGamma()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))

        zitadel.verify(postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        verify(exactly = 1) { documentServiceClient.deleteAllDocuments("gamma") }
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a failed deactivation is 502 and no tenant data is deleted`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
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
                """{"result": [{"id": "u1", "userName": "ann", "human": {"profile": {"firstName": "Ann", "lastName": "Lee"}, "email": {"email": "ann@gamma.local"}}}]}"""
            )
        )
        stubUserGrants("u1", okJson("""{"result": [{"id": "g1", "projectId": "$PROJECT", "roleKeys": ["tenant_admin"]}]}"""))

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

    private fun insertGamma() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "gamma", "Gamma")
    }

    private fun stubOrgSearch(resultJson: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .withRequestBody(matchingJsonPath("$.queries[0].nameQuery.name", equalTo("gamma")))
                .willReturn(okJson("""{"result": $resultJson}"""))
        )
    }

    private fun stubGrantedProjects(resultJson: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/granted_projects/_search"))
                .withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
                .willReturn(okJson("""{"result": $resultJson}"""))
        )
    }

    private fun stubProjectGrant(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")).willReturn(response))
    }

    private fun stubDeactivate(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")).willReturn(response))
    }

    private fun stubUserSearch(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/_search")).willReturn(response))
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
        request
            .header("X-Internal-Service-Token", HmacUtils.compute(":platform:", "test-internal-secret"))
            .header("X-Tenant-Id", "platform")
            .header("X-User-Role", "platform_admin")
            .header("X-User-Id", "caller")
}
