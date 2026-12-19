package com.docintel.document.filter

import com.docintel.identity.InternalIdentityVerifier
import com.docintel.identity.ServiceTokenVerifier
import com.docintel.document.support.TestIdentity
import com.docintel.document.support.TestServices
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

    private val verifier =
        InternalIdentityVerifier(listOf(TestIdentity.gatewayKey.toECPublicKey()), TestIdentity.AUDIENCE, Clock.systemUTC())
    private val filter = InternalAuthFilter(verifier, trusting("admin-service", "data-loader"), ObjectMapper())

    /** A service-token verifier that was given the keys of exactly these backends. */
    private fun trusting(vararg services: String) =
        ServiceTokenVerifier(TestServices.trusted(*services), TestIdentity.AUDIENCE, Clock.systemUTC())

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

    private fun fromGateway(token: String = TestIdentity.token(tenantId = "tenant-a", userId = "user-1"), path: String = "/internal/documents") =
        MockHttpServletRequest("GET", path).apply { addHeader("X-Internal-Identity", token) }

    private fun fromService(token: String = TestServices.token("tenant-a")) =
        MockHttpServletRequest("POST", "/internal/documents/from-path").apply {
            addHeader("X-Internal-Service-Token", token)
        }

    // ---- No credentials ------------------------------------------------------------------------

    @Test
    fun `rejects a request that carries only identity headers`() {
        val request = MockHttpServletRequest("GET", "/internal/documents/some-id").apply {
            addHeader("X-User-Id", "user-1")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Role", "platform_admin")
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a request with no headers at all`() {
        val (response, chain) = run(MockHttpServletRequest("GET", "/internal/documents"))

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
    fun `rejects the retired HMAC tokens`() {
        // HMAC-SHA256(":tenant-a:", secret) in hex, as backends sent before they had keys.
        val request = MockHttpServletRequest("GET", "/internal/documents").apply {
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-Internal-Service-Token", "5f2b6c1d".repeat(8))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `accepts an identity token when no backend may call this service`() {
        val gatewayOnly = InternalAuthFilter(verifier, trusting(), ObjectMapper())

        val (response, chain) = run(fromGateway(), gatewayOnly)

        accepted(response, chain)
    }

    // ---- Service caller ------------------------------------------------------------------------

    @Test
    fun `accepts a trusted backend's token and records which backend called`() {
        val request = fromService(TestServices.token("tenant-a", issuer = "data-loader")).apply {
            addHeader("X-Request-Id", "req-9")
        }

        val (response, chain) = run(request)

        val seen = accepted(response, chain)
        assertEquals(CallerKind.SERVICE, request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
        assertEquals("data-loader", request.getAttribute(InternalAuthFilter.CALLER_SERVICE_ATTRIBUTE))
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
    fun `a clearance is never taken from a header - a service caller and a token without one have none`() {
        val forged = { request: MockHttpServletRequest -> request.apply { addHeader("X-User-Clearance", "restricted") } }

        val (serviceResponse, serviceChain) = run(forged(fromService()))
        assertNull(accepted(serviceResponse, serviceChain).getHeader("X-User-Clearance"))

        val withoutClearance = TestIdentity.sign(TestIdentity.claims(clearance = null))
        val (userResponse, userChain) = run(forged(fromGateway(withoutClearance)))
        assertNull(accepted(userResponse, userChain).getHeader("X-User-Clearance"))

        val (signedResponse, signedChain) = run(forged(fromGateway(TestIdentity.sign(TestIdentity.claims(clearance = "internal")))))
        assertEquals("internal", accepted(signedResponse, signedChain).getHeader("X-User-Clearance"))
    }

    @Test
    fun `takes the tenant from the token, not from a tenant header beside it`() {
        val request = fromService(TestServices.token("tenant-a")).apply { addHeader("X-Tenant-Id", "tenant-b") }

        val (response, chain) = run(request)

        assertEquals("tenant-a", accepted(response, chain).getHeader("X-Tenant-Id"))
    }

    @Test
    fun `a token without a tenant yields a caller without one, whatever the tenant header says`() {
        val request = fromService(TestServices.token(tenantId = null)).apply { addHeader("X-Tenant-Id", "tenant-b") }

        val (response, chain) = run(request)

        assertNull(accepted(response, chain).getHeader("X-Tenant-Id"))
    }

    @Test
    fun `rejects a tampered service token`() {
        val valid = TestServices.token("tenant-a")
        // A character inside the signature: the last one carries padding bits that do not count.
        val at = valid.lastIndexOf('.') + 10
        val tampered = valid.replaceRange(at, at + 1, if (valid[at] == 'A') "B" else "A")

        val (response, chain) = run(fromService(tampered))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a backend this service was given no key for`() {
        val token = TestServices.sign(TestServices.claims(issuer = "rag-service"), key = TestServices.stranger)

        val (response, chain) = run(fromService(token))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a trusted backend that signs as another`() {
        // data-loader is trusted, but only as data-loader.
        val token = TestServices.sign(TestServices.claims(issuer = "admin-service"), key = TestServices.dataLoader)

        val (response, chain) = run(fromService(token))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a service token signed for another backend`() {
        val token = TestServices.sign(TestServices.claims(audience = listOf("rag-service")))

        val (response, chain) = run(fromService(token))

        assertRejected(response, chain)
    }

    @Test
    fun `rejects the gateway's identity token sent as a service token, and the reverse`() {
        val identityAsService = fromService(TestIdentity.token(tenantId = "tenant-a"))
        val serviceAsIdentity = fromGateway(TestServices.token("tenant-a"))

        for (request in listOf(identityAsService, serviceAsIdentity)) {
            val (response, chain) = run(request)
            assertRejected(response, chain)
        }
    }

    @Test
    fun `rejects every service token when no backend is trusted`() {
        val gatewayOnly = InternalAuthFilter(verifier, trusting(), ObjectMapper())

        val (response, chain) = run(fromService(), gatewayOnly)

        assertRejected(response, chain)
    }

    // ---- Both ----------------------------------------------------------------------------------

    @Test
    fun `records no caller for a refused request`() {
        val request = fromService(TestServices.sign(TestServices.claims(), key = TestServices.stranger))

        run(request)

        assertNull(request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
        assertNull(request.getAttribute(InternalAuthFilter.CALLER_SERVICE_ATTRIBUTE))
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
