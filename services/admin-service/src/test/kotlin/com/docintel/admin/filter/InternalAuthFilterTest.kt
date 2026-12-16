package com.docintel.admin.filter

import com.docintel.admin.domain.CallerKind
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class InternalAuthFilterTest {

    private val secret = "test-secret"
    private val filter = InternalAuthFilter(secret, ObjectMapper())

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

    private fun assertAccepted(response: MockHttpServletResponse, chain: MockFilterChain) {
        assertEquals(200, response.status)
        assertNotNull(chain.request, "the request must reach the controllers")
    }

    private fun gatewayStyle(path: String = "/internal/tenants") =
        MockHttpServletRequest("GET", path).apply {
            addHeader("X-Request-Id", "req-1")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Id", "user-1")
            addHeader("X-Internal-Service-Token", HmacUtils.compute("req-1:tenant-a:user-1", secret))
        }

    @Test
    fun `rejects a request that carries only X-User-Id`() {
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-User-Id", "user-1")
            addHeader("X-Tenant-Id", "tenant-a")
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a request with no headers at all`() {
        val (response, chain) = run(MockHttpServletRequest("GET", "/internal/tenants"))

        assertRejected(response, chain)
    }

    @Test
    fun `accepts a gateway-style token over request id, tenant and user`() {
        val (response, chain) = run(gatewayStyle())

        assertAccepted(response, chain)
    }

    @Test
    fun `accepts a service-style token over the tenant alone, with a request id for tracing`() {
        val request = MockHttpServletRequest("DELETE", "/internal/tenants/tenant-a").apply {
            addHeader("X-Request-Id", "req-9")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-Internal-Service-Token", HmacUtils.compute(":tenant-a:", secret))
        }

        val (response, chain) = run(request)

        assertAccepted(response, chain)
    }

    @Test
    fun `records a gateway-form token as a GATEWAY caller`() {
        val request = gatewayStyle()

        run(request)

        assertEquals(CallerKind.GATEWAY, request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
    }

    @Test
    fun `records a service-form token as a SERVICE caller`() {
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-Request-Id", "req-9")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Id", "user-1")
            addHeader("X-Internal-Service-Token", HmacUtils.compute(":tenant-a:", secret))
        }

        run(request)

        assertEquals(CallerKind.SERVICE, request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
    }

    @Test
    fun `records a token valid in both forms as a SERVICE caller, since only the tenant was signed`() {
        // No request id and no user id: the gateway form and the service form are the same message.
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-Internal-Service-Token", HmacUtils.compute(":tenant-a:", secret))
        }

        val (response, chain) = run(request)

        assertAccepted(response, chain)
        assertEquals(CallerKind.SERVICE, request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
    }

    @Test
    fun `records no caller kind for a refused request`() {
        val request = gatewayStyle().apply {
            removeHeader("X-User-Id")
            addHeader("X-User-Id", "user-2")
        }

        run(request)

        assertNull(request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE))
    }

    @Test
    fun `rejects a gateway token replayed with a different tenant`() {
        val request = gatewayStyle().apply {
            removeHeader("X-Tenant-Id")
            addHeader("X-Tenant-Id", "tenant-b")
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a gateway token replayed with a different user`() {
        val request = gatewayStyle().apply {
            removeHeader("X-User-Id")
            addHeader("X-User-Id", "user-2")
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a token whose signed fields are shifted across a colon`() {
        // Signed "x:victim:acme:u7" as request id "x:victim", tenant "acme", user "u7"; the
        // same bytes read as request id "x", tenant "victim", user "acme:u7".
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-Request-Id", "x")
            addHeader("X-Tenant-Id", "victim")
            addHeader("X-User-Id", "acme:u7")
            addHeader("X-Internal-Service-Token", HmacUtils.compute("x:victim:acme:u7", secret))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a colon in any signed field even when the signature matches`() {
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-Request-Id", "x:y")
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Id", "user-1")
            addHeader("X-Internal-Service-Token", HmacUtils.compute("x:y:tenant-a:user-1", secret))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a tampered token`() {
        val valid = HmacUtils.compute("req-1:tenant-a:user-1", secret)
        val tampered = valid.dropLast(1) + if (valid.last() == '0') '1' else '0'
        val request = gatewayStyle().apply {
            removeHeader("X-Internal-Service-Token")
            addHeader("X-Internal-Service-Token", tampered)
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects a token signed with another secret`() {
        val request = gatewayStyle().apply {
            removeHeader("X-Internal-Service-Token")
            addHeader("X-Internal-Service-Token", HmacUtils.compute("req-1:tenant-a:user-1", "other-secret"))
        }

        val (response, chain) = run(request)

        assertRejected(response, chain)
    }

    @Test
    fun `rejects every request when no secret is configured`() {
        val unconfigured = InternalAuthFilter("", ObjectMapper())
        val request = MockHttpServletRequest("GET", "/internal/tenants").apply {
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-Internal-Service-Token", HmacUtils.compute(":tenant-a:", secret))
        }

        val (response, chain) = run(request, unconfigured)

        assertRejected(response, chain)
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
