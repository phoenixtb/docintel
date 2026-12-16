package com.docintel.admin.service

import com.docintel.admin.error.IdentityProviderException
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.ServerSocket
import java.time.Duration

/** Role-change preconditions of ZitadelService that need a configuration other than the Spring test context's. */
class ZitadelServiceTest {

    private val zitadel = WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }

    @AfterEach
    fun stop() = zitadel.stop()

    private fun service(url: String = "http://localhost:${zitadel.port()}", pat: String = "pat", projectId: String = "project-1") =
        ZitadelService(url, pat, projectId, Duration.ofSeconds(2))

    @Test
    fun `a refused connection is an identity provider failure`() {
        val closedPort = ServerSocket(0).use { it.localPort }

        assertThrows<IdentityProviderException> {
            service(url = "http://localhost:$closedPort").findRoleGrantTarget("alpha", "user-1")
        }
    }

    @Test
    fun `a missing PAT is an identity provider failure and Zitadel is not called`() {
        assertThrows<IdentityProviderException> { service(pat = "").findRoleGrantTarget("alpha", "user-1") }

        zitadel.verify(0, anyRequestedFor(anyUrl()))
    }

    @Test
    fun `a missing project id is an identity provider failure and Zitadel is not called`() {
        assertThrows<IdentityProviderException> { service(projectId = "").findRoleGrantTarget("alpha", "user-1") }

        zitadel.verify(0, anyRequestedFor(anyUrl()))
    }

    @Test
    fun `without a PAT tenant provisioning, deactivation and user listing fail and Zitadel is not called`() {
        val unconfigured = service(pat = "")

        assertThrows<IdentityProviderException> { unconfigured.ensureTenantOrganisation("alpha", "org-alpha") }
        assertThrows<IdentityProviderException> { unconfigured.deactivateTenantOrganisation("alpha") }
        assertThrows<IdentityProviderException> { unconfigured.getUsersByTenant("alpha") }

        zitadel.verify(0, anyRequestedFor(anyUrl()))
    }

    @Test
    fun `without a project id tenant provisioning and deactivation fail before any Zitadel call`() {
        assertThrows<IdentityProviderException> { service(projectId = "").ensureTenantOrganisation("alpha", "org-alpha") }
        assertThrows<IdentityProviderException> { service(projectId = "").deactivateTenantOrganisation("alpha") }

        zitadel.verify(0, anyRequestedFor(anyUrl()))
    }

    @Test
    fun `two organisations matching the tenant id are an identity provider failure, not a guess`() {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .willReturn(okJson("""{"result": [{"id": "o1", "name": "Alpha"}, {"id": "o2", "name": "alpha"}]}"""))
        )

        assertThrows<IdentityProviderException> { service().findRoleGrantTarget("alpha", "user-1") }
    }
}
