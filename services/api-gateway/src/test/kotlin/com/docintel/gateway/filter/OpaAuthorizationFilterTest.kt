package com.docintel.gateway.filter

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.util.ArrayDeque
import kotlin.test.assertEquals

/**
 * The decision cache must never answer for a different input than the one OPA decided.
 * The policy compares the tenant segment of /api/v1/tenants/{tenant}/... with the caller's
 * tenant, so that segment has to stay in the cache key even when it looks like an id.
 */
class OpaAuthorizationFilterTest {

    private val opaAnswers = ArrayDeque<Boolean>()
    private var opaCalls = 0
    private lateinit var filter: OpaAuthorizationFilter
    private lateinit var chain: GatewayFilterChain

    @BeforeEach
    fun setUp() {
        val opaStub = WebClient.builder().exchangeFunction {
            opaCalls++
            Mono.just(
                ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("""{"result": ${opaAnswers.removeFirst()}}""")
                    .build()
            )
        }.build()
        filter = OpaAuthorizationFilter(opaStub, CircuitBreakerRegistry.ofDefaults())
        chain = mockk()
        every { chain.filter(any()) } returns Mono.empty()
    }

    @Test
    fun `a decision for one numeric tenant is not reused for another numeric tenant`() {
        opaAnswers.addAll(listOf(true, false))

        val own = call("/api/v1/tenants/1001/users", callerTenant = "1001")
        val other = call("/api/v1/tenants/2002/users", callerTenant = "1001")

        assertEquals(null, own.response.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, other.response.statusCode)
        assertEquals(2, opaCalls)
    }

    @Test
    fun `a decision for one UUID-shaped tenant is not reused for another`() {
        opaAnswers.addAll(listOf(true, false))

        call("/api/v1/tenants/11111111-1111-1111-1111-111111111111/settings", callerTenant = "11111111-1111-1111-1111-111111111111")
        val other = call("/api/v1/tenants/22222222-2222-2222-2222-222222222222/settings", callerTenant = "11111111-1111-1111-1111-111111111111")

        assertEquals(HttpStatus.FORBIDDEN, other.response.statusCode)
        assertEquals(2, opaCalls)
    }

    @Test
    fun `a cache-clear decision for one numeric tenant is not reused for another`() {
        opaAnswers.addAll(listOf(true, false))

        call("/api/v1/admin/cache/clear/1001", callerTenant = "1001", method = HttpMethod.POST)
        val other = call("/api/v1/admin/cache/clear/2002", callerTenant = "1001", method = HttpMethod.POST)

        assertEquals(HttpStatus.FORBIDDEN, other.response.statusCode)
        assertEquals(2, opaCalls)
    }

    @Test
    fun `ids after the tenant segment still share one cache entry`() {
        opaAnswers.addAll(listOf(true))

        call("/api/v1/tenants/acme/model-profiles/11111111-1111-1111-1111-111111111111", callerTenant = "acme")
        call("/api/v1/tenants/acme/model-profiles/22222222-2222-2222-2222-222222222222", callerTenant = "acme")

        assertEquals(1, opaCalls)
    }

    @Test
    fun `document ids still share one cache entry`() {
        opaAnswers.addAll(listOf(true))

        call("/api/v1/documents/11111111-1111-1111-1111-111111111111", callerTenant = "acme")
        call("/api/v1/documents/22222222-2222-2222-2222-222222222222", callerTenant = "acme")

        assertEquals(1, opaCalls)
    }

    private fun call(path: String, callerTenant: String, method: HttpMethod = HttpMethod.GET): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.method(method, path)
                .header(TenantFilter.TENANT_HEADER, callerTenant)
                .header(TenantFilter.USER_ROLES_HEADER, "admin.tenants.settings:rw,documents:r")
        )
        filter.filter(exchange, chain).block()
        return exchange
    }
}
