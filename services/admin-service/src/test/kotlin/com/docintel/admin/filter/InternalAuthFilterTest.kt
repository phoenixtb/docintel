package com.docintel.admin.filter

import com.docintel.admin.domain.CallerKind
import com.docintel.admin.support.TestIdentity
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Clock

class InternalAuthFilterTest {

    private val secret = "test-secret"
    private val verifier =
        InternalIdentityVerifier(listOf(TestIdentity.gatewayKey.toECPublicKey()), TestIdentity.AUDIENCE, Clock.systemUTC())
    private val filter = InternalAuthFilter(secret, verifier, ObjectMapper())

    private fun run(request: MockHttpServletRequest, filter: InternalAuthFilter = this.filter): Pair<MockHttpServletResponse, MockFilterChain> {
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return response to chain
    }

    private fun assertRejected(response: MockHttpServletResponse, chain: MockFilterChain) {
        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("\"code\":\"FORBIDDEN\""), response.contentAsString)
        assertNull(chain.request, "the request must not reach the controllers")
    }

    /** The request the controllers see. */
    private fun accepted(response: MockHttpServletResponse, chain: MockFilterChain): HttpServletRequest {
        assertEquals(200, response.status)
        assertNotNull(chain.request, "the request must reach the controllers")
        return chain.request as HttpServletRequest
    }

    private fun fromGateway(token: String = TestIdentity.token(tenantId = "tenant-a", userId = "user-1"), path: String = "/internal/tenants") =
        MockHttpServletRequest("GET", path).apply { addHeader("X-Internal-Identity", token) }

    private fun fromService(tenantId: String = "tenant-a") =
        MockHttpServletRequest("POST", "/internal/tenants/tenant-a/cache/flush").apply {
            addHeader("X-Tenant-Id", tenantId)
            addHeader("X-Internal-Service-Token", HmacUtils.compute(":$tenantId:", secret))
        }

    // ---- No credentials ------------------------------------------------------------------------

    @Test
    fun `rejects a request that carries only identity headers`() {
        val request = MockHttpServletRequest("GET", "/internal/tenants/some-id").apply {
            addHeader("X-User-Id", "user-1")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Role", "platform_admin")
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a request with no headers at all`() {
        val (response, chain) = run(MockHttpServletRequest("GET", "/internal/tenants"))

        assertRejected(response, chain)
    }

    // ---- Gateway caller ------------------------------------------------------------------------

    @Test
    fun `accepts the gateway's identity token and records a GATEWAY caller`() {
        val request = fromGateway()

        val (response, chain) = run(request)

        accepted(response, chain)
        assertEquals(CallerKind.GATEWAY, request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
    }

    @Test
    fun `gives the controllers the identity in the token`() {
        val token = TestIdentity.token(
            tenantId = "tenant-a", userId = "user-1", role = "tenant_admin", roles = listOf("documents:r", "documents:w"),
        )

        val (response, chain) = run(fromGateway(token))

        val seen = accepted(response, chain)
        assertEquals("tenant-a", seen.getHeader("X-Tenant-Id"))
        assertEquals("user-1", seen.getHeader("X-User-Id"))
        assertEquals("tenant_admin", seen.getHeader("X-User-Role"))
        assertEquals("documents:r,documents:w", seen.getHeader("X-User-Roles"))
    }

    @Test
    fun `ignores identity headers sent beside the token`() {
        val request = fromGateway(TestIdentity.token(tenantId = "tenant-a", userId = "user-1", role = "tenant_user")).apply {
            addHeader("X-Tenant-Id", "tenant-b")
            addHeader("X-User-Id", "user-2")
            addHeader("X-User-Role", "platform_admin")
            addHeader("X-User-Roles", "documents:delete_all")
            addHeader("X-Org-Id", "org-9")
        }

        val (response, chain) = run(request)

        val seen = accepted(response, chain)
        assertEquals("tenant-a", seen.getHeader("X-Tenant-Id"))
        assertEquals("user-1", seen.getHeader("X-User-Id"))
        assertEquals("tenant_user", seen.getHeader("X-User-Role"))
        assertEquals("", seen.getHeader("X-User-Roles"))
        assertNull(seen.getHeader("X-Org-Id"))
    }

    @Test
    fun `rejects an identity token issued for another service`() {
        val token = TestIdentity.sign(TestIdentity.claims(audience = listOf("rag-service")))

        val (response, chain) = run(fromGateway(token))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects an expired identity token`() {
        val token = TestIdentity.sign(TestIdentity.claims(issuedAt = java.time.Instant.now().minusSeconds(600)))

        val (response, chain) = run(fromGateway(token))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects an identity token signed with a key the service does not know`() {
        val token = TestIdentity.sign(TestIdentity.claims(), key = TestIdentity.foreignKey)

        val (response, chain) = run(fromGateway(token))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects an invalid identity token even beside a valid service token`() {
        val request = fromService().apply {
            addHeader("X-Internal-Identity", TestIdentity.sign(TestIdentity.claims(), key = TestIdentity.foreignKey))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects the retired gateway-form HMAC over request id, tenant and user`() {
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-Request-Id", "req-1")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Id", "user-1")
            addHeader("X-Internal-Service-Token", HmacUtils.compute("req-1:tenant-a:user-1", secret))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `accepts an identity token when no service secret is configured`() {
        val gatewayOnly = InternalAuthFilter("", verifier, ObjectMapper())

        val (response, chain) = run(fromGateway(), gatewayOnly)

        accepted(response, chain)
    }

    // ---- Service caller ------------------------------------------------------------------------

    @Test
    fun `accepts a service token over the tenant alone and records a SERVICE caller`() {
        val request = fromService().apply { addHeader("X-Request-Id", "req-9") }

        val (response, chain) = run(request)

        val seen = accepted(response, chain)
        assertEquals(CallerKind.SERVICE, request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
        assertEquals("tenant-a", seen.getHeader("X-Tenant-Id"))
        assertEquals("req-9", seen.getHeader("X-Request-Id"))
    }

    @Test
    fun `gives a service caller no user, role or permissions, whatever headers it sends`() {
        val request = fromService().apply {
            addHeader("X-User-Id", "user-1")
            addHeader("X-User-Role", "platform_admin")
            addHeader("X-User-Roles", "documents:delete_all")
        }

        val (response, chain) = run(request)

        val seen = accepted(response, chain)
        assertNull(seen.getHeader("X-User-Id"))
        assertNull(seen.getHeader("X-User-Role"))
        assertNull(seen.getHeader("X-User-Roles"))
    }

    @Test
    fun `rejects a service token replayed with a different tenant`() {
        val request = fromService("tenant-a").apply {
            removeHeader("X-Tenant-Id")
            addHeader("X-Tenant-Id", "tenant-b")
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a service token for a tenant id containing the separator`() {
        val (response, chain) = run(fromService("tenant:a"))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a tampered service token`() {
        val valid = HmacUtils.compute(":tenant-a:", secret)
        val tampered = valid.dropLast(1) + if (valid.last() == '0') '1' else '0'
        val request = fromService().apply {
            removeHeader("X-Internal-Service-Token")
            addHeader("X-Internal-Service-Token", tampered)
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a service token signed with another secret`() {
        val request = fromService().apply {
            removeHeader("X-Internal-Service-Token")
            addHeader("X-Internal-Service-Token", HmacUtils.compute(":tenant-a:", "other-secret"))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects every service token when no secret is configured`() {
        val unconfigured = InternalAuthFilter("", verifier, ObjectMapper())

        val (response, chain) = run(fromService(), unconfigured)

        assertRejected(response, chain)
    }

    // ---- Both ----------------------------------------------------------------------------------

    @Test
    fun `records no caller kind for a refused request`() {
        val request = fromService("tenant-a").apply {
            removeHeader("X-Tenant-Id")
            addHeader("X-Tenant-Id", "tenant-b")
        }

        run(request)

        assertNull(request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
    }

    @Test
    fun `tags the log context with the verified tenant and user`() {
        var seen: Pair<String?, String?>? = null
        val request = fromGateway().apply {
            addHeader("X-Tenant-Id", "tenant-b")
            addHeader("X-User-Id", "user-2")
        }

        try {
            filter.doFilter(request, MockHttpServletResponse()) { _, _ -> seen = MDC.get("tenantId") to MDC.get("userId") }
        } finally {
            MDC.clear()
        }

        assertEquals("tenant-a" to "user-1", seen)
    }

    @Test
    fun `actuator and openapi paths are open`() {
        for (path in listOf("/actuator/health", "/actuator/prometheus", "/v3/api-docs", "/swagger-ui/index.html")) {
            val (response, chain) = run(MockHttpServletRequest("GET", path))

            assertEquals(200, response.status, "expected $path to be open")
            assertNotNull(chain.request, "expected $path to reach the chain")
        }
    }
}
