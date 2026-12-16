package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.filter.HmacUtils
import com.docintel.admin.service.ZitadelService.Companion.GRANT_ACTIVE
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.github.tomakehurst.wiremock.http.Fault
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private const val PROJECT_ID = "project-1"
private const val ALPHA_ORG = "org-alpha"
private const val ALPHA_PROJECT_GRANT = "project-grant-alpha"
private const val USER = "user-1"

/**
 * Role assignment against a stub Zitadel at the HTTP boundary: the real ZitadelService, the
 * real WebClient, WireMock answering with the shapes the live Zitadel v4 API returns
 * (organisation search, management user GET, grant search, granted-project search).
 */
@AutoConfigureMockMvc
class RoleAssignmentZitadelTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc

    companion object {
        private val zitadel = WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }

        @JvmStatic
        @DynamicPropertySource
        fun zitadelProperties(registry: DynamicPropertyRegistry) {
            registry.add("zitadel.url") { "http://localhost:${zitadel.port()}" }
            registry.add("zitadel.pat") { "test-pat" }
            registry.add("zitadel.project-id") { PROJECT_ID }
            registry.add("zitadel.timeout") { "300ms" }
        }

        @JvmStatic
        @AfterAll
        fun stopZitadel() = zitadel.stop()
    }

    @BeforeEach
    fun resetZitadel() {
        zitadel.resetAll()
        stubOrgSearch("""[{"id": "$ALPHA_ORG", "name": "alpha"}]""")
        stubUser(USER, owner = ALPHA_ORG)
        stubGrants(ALPHA_ORG, """[{"id": "grant-1", "projectId": "$PROJECT_ID", "roleKeys": ["tenant_admin"], "state": "$GRANT_ACTIVE"}]""")
        stubGrantedProjects(ALPHA_ORG, """[{"projectId": "$PROJECT_ID", "grantId": "$ALPHA_PROJECT_GRANT"}]""")
        zitadel.stubFor(put(urlPathMatching("/management/v1/users/.*/grants/.*")).willReturn(okJson("{}")))
        zitadel.stubFor(post(urlPathMatching("/management/v1/users/[^/]+/grants")).willReturn(okJson("""{"userGrantId": "new"}""")))
    }

    // ---- Writes that happen ----------------------------------------------------------------

    @Test
    fun `tenant admin demotes a tenant admin of their own tenant by replacing the existing grant`() {
        assignAsAdminOfAlpha("tenant_user").andExpect(status().isOk)

        zitadel.verify(
            putRequestedFor(urlPathEqualTo("/management/v1/users/$USER/grants/grant-1"))
                .withHeader("x-zitadel-orgid", equalTo(ALPHA_ORG))
                .withHeader("Authorization", equalTo("Bearer test-pat"))
                .withRequestBody(equalToJson("""{"roleKeys": ["tenant_user"]}"""))
        )
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/users/$USER/grants")))
    }

    @Test
    fun `a user without a grant in a tenant org gets one through the tenant's project grant`() {
        stubGrants(ALPHA_ORG, "[]")

        assignAsAdminOfAlpha("tenant_admin").andExpect(status().isOk)

        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/users/$USER/grants"))
                .withHeader("x-zitadel-orgid", equalTo(ALPHA_ORG))
                .withRequestBody(
                    equalToJson("""{"projectId": "$PROJECT_ID", "projectGrantId": "$ALPHA_PROJECT_GRANT", "roleKeys": ["tenant_admin"]}""")
                )
        )
    }

    @Test
    fun `the tenant org is found when its name differs from the tenant id only in case, and the project owner org gets no project grant id`() {
        stubOrgSearch("""[{"id": "org-docintel", "name": "DocIntel"}]""")
        stubUser(USER, owner = "org-docintel")
        stubGrants("org-docintel", "[]")
        stubGrantedProjects("org-docintel", "[]")

        assign(callerTenant = "platform", callerRole = "platform_admin", targetTenant = "docintel", role = "tenant_admin")
            .andExpect(status().isOk)

        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/v2/organizations/_search"))
                .withRequestBody(matchingJsonPath("$.queries[0].nameQuery.method", equalTo("TEXT_QUERY_METHOD_EQUALS_IGNORE_CASE")))
        )
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/users/$USER/grants"))
                .withHeader("x-zitadel-orgid", equalTo("org-docintel"))
                .withRequestBody(equalToJson("""{"projectId": "$PROJECT_ID", "roleKeys": ["tenant_admin"]}"""))
        )
    }

    // ---- Refusals ---------------------------------------------------------------------------

    @Test
    fun `tenant admin cannot change the role of a user who currently is a platform admin`() {
        stubGrants(ALPHA_ORG, """[{"id": "grant-1", "projectId": "$PROJECT_ID", "roleKeys": ["platform_admin"], "state": "$GRANT_ACTIVE"}]""")

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("ROLE_ASSIGNMENT_FORBIDDEN"))

        assertNothingWritten()
    }

    @Test
    fun `a role change on a deactivated grant is 409 ROLE_GRANT_INACTIVE and the grant is neither rewritten nor reactivated`() {
        stubGrants(ALPHA_ORG, """[{"id": "grant-1", "projectId": "$PROJECT_ID", "roleKeys": ["tenant_user"], "state": "USER_GRANT_STATE_INACTIVE"}]""")

        assignAsAdminOfAlpha("tenant_admin")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("ROLE_GRANT_INACTIVE"))
            .andExpect(jsonPath("$.error.message").value(containsString("Reactivate it")))

        assertNothingWritten()
    }

    @Test
    fun `a grant without a known state is treated as not active`() {
        stubGrants(ALPHA_ORG, """[{"id": "grant-1", "projectId": "$PROJECT_ID", "roleKeys": ["tenant_user"]}]""")

        assign(callerTenant = "platform", callerRole = "platform_admin", targetTenant = "alpha", role = "tenant_admin")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("ROLE_GRANT_INACTIVE"))

        assertNothingWritten()
    }

    @Test
    fun `a platform admin can change the role of a platform admin`() {
        stubGrants(ALPHA_ORG, """[{"id": "grant-1", "projectId": "$PROJECT_ID", "roleKeys": ["platform_admin"], "state": "$GRANT_ACTIVE"}]""")

        assign(callerTenant = "platform", callerRole = "platform_admin", targetTenant = "alpha", role = "tenant_user")
            .andExpect(status().isOk)

        zitadel.verify(putRequestedFor(urlPathEqualTo("/management/v1/users/$USER/grants/grant-1")))
    }

    @Test
    fun `a user of another tenant is not found in this tenant and nothing is written`() {
        zitadel.stubFor(
            get(urlPathEqualTo("/management/v1/users/$USER")).willReturn(
                aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                    .withBody("""{"code": 5, "message": "User could not be found (MANAG-fpo4B)"}""")
            )
        )

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("TENANT_USER_NOT_FOUND"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/users/grants/_search")))
        assertNothingWritten()
    }

    @Test
    fun `a user whose resource owner is another org is not found in this tenant`() {
        stubUser(USER, owner = "org-beta")

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("TENANT_USER_NOT_FOUND"))

        assertNothingWritten()
    }

    @Test
    fun `a tenant without a Zitadel organisation is 404 TENANT_ORG_NOT_FOUND`() {
        stubOrgSearch("[]")

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_NOT_FOUND"))

        assertNothingWritten()
    }

    @Test
    fun `an organisation whose name only resembles the tenant id does not match`() {
        stubOrgSearch("""[{"id": "org-alpha-old", "name": "alpha-old"}]""")

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("TENANT_ORG_NOT_FOUND"))
    }

    // ---- Zitadel failures -------------------------------------------------------------------

    @Test
    fun `a Zitadel 5xx on the organisation lookup is 502 and nothing is written`() {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/_search")).willReturn(aResponse().withStatus(503)))

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertNothingWritten()
    }

    @Test
    fun `a Zitadel timeout is 502 and nothing is written`() {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .willReturn(okJson("""{"result": [{"id": "$ALPHA_ORG", "name": "alpha"}]}""").withFixedDelay(2_000))
        )

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertNothingWritten()
    }

    @Test
    fun `a dropped connection is 502 and nothing is written`() {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertNothingWritten()
    }

    @Test
    fun `a failed grant lookup is 502 and does not fall through to creating a new grant`() {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(aResponse().withStatus(500)))

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))

        assertNothingWritten()
    }

    @Test
    fun `a rejected grant write is 502, not success`() {
        zitadel.stubFor(put(urlPathMatching("/management/v1/users/.*/grants/.*")).willReturn(aResponse().withStatus(400)))

        assignAsAdminOfAlpha("tenant_user")
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun assertNothingWritten() {
        zitadel.verify(0, putRequestedFor(urlPathMatching("/management/v1/users/.*")))
        zitadel.verify(0, postRequestedFor(urlPathMatching("/management/v1/users/[^/]+/grants")))
        zitadel.verify(0, anyRequestedFor(urlPathMatching("/management/v1/users/[^/]+/grants/.*")))
    }

    private fun stubOrgSearch(resultJson: String) {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/_search")).willReturn(okJson("""{"result": $resultJson}""")))
    }

    private fun stubUser(userId: String, owner: String) {
        zitadel.stubFor(
            get(urlPathEqualTo("/management/v1/users/$userId"))
                .willReturn(okJson("""{"user": {"id": "$userId", "details": {"resourceOwner": "$owner"}, "userName": "u"}}"""))
        )
    }

    private fun stubGrants(orgId: String, resultJson: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/users/grants/_search"))
                .withHeader("x-zitadel-orgid", equalTo(orgId))
                .withRequestBody(matchingJsonPath("$.queries[0].userIdQuery.userId", equalTo(USER)))
                .willReturn(okJson("""{"details": {}, "result": $resultJson}"""))
        )
    }

    private fun stubGrantedProjects(orgId: String, resultJson: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/granted_projects/_search"))
                .withHeader("x-zitadel-orgid", equalTo(orgId))
                .willReturn(okJson("""{"result": $resultJson}"""))
        )
    }

    private fun assignAsAdminOfAlpha(role: String) =
        assign(callerTenant = "alpha", callerRole = "tenant_admin", targetTenant = "alpha", role = role)

    private fun assign(callerTenant: String, callerRole: String, targetTenant: String, role: String): ResultActions =
        mockMvc.perform(
            MockMvcRequestBuilders.put("/internal/tenants/$targetTenant/users/$USER/role")
                .header("X-Internal-Service-Token", HmacUtils.compute(":$callerTenant:", "test-internal-secret"))
                .header("X-Tenant-Id", callerTenant)
                .header("X-User-Role", callerRole)
                .header("X-User-Id", "caller")
                .contentType("application/json")
                .content("""{"role": "$role"}""")
        )
}
