package com.docintel.gateway.filter

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ReactiveValueOperations
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Duration

/**
 * The quota decision alone, with Redis replaced by what it answers: a quota limits use, so a
 * Redis that fails or stays silent lets the request through, and only Redis's failure is
 * treated that way.
 */
class QuotaEnforcementFilterTest {

    private val values = mockk<ReactiveValueOperations<String, String>>()
    private val redis = mockk<ReactiveStringRedisTemplate> { every { opsForValue() } returns values }
    private val filter = QuotaEnforcementFilter(redis, Duration.ofMillis(200))

    private var passedOn = false
    private val chain = GatewayFilterChain { passedOn = true; Mono.empty() }

    private fun exchange(method: HttpMethod, path: String, tenant: String? = "acme") = MockServerWebExchange.from(
        MockServerHttpRequest.method(method, path).apply { tenant?.let { header(TenantFilter.TENANT_HEADER, it) } },
    )

    private fun upload() = exchange(HttpMethod.POST, "/api/v1/documents")

    private fun documents(limit: String?, count: String?) {
        every { values.get("quota:acme:limit:documents") } returns Mono.justOrEmpty(limit)
        every { values.get("quota:acme:doc_count") } returns Mono.justOrEmpty(count)
    }

    @Test
    fun `an upload under the tenant's document limit is passed on`() {
        documents(limit = "10", count = "9")
        val exchange = upload()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertTrue(passedOn)
    }

    @Test
    fun `an upload at the tenant's document limit is refused with 429 and not passed on`() {
        documents(limit = "10", count = "10")
        val exchange = upload()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertFalse(passedOn)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.response.statusCode)
        assertEquals("Document quota exceeded", exchange.response.headers.getFirst("X-Quota-Exceeded"))
    }

    @Test
    fun `a tenant without a limit, or with a limit and no count yet, is passed on`() {
        documents(limit = null, count = null)
        StepVerifier.create(filter.filter(upload(), chain)).verifyComplete()
        assertTrue(passedOn)

        passedOn = false
        documents(limit = "10", count = null)
        StepVerifier.create(filter.filter(upload(), chain)).verifyComplete()
        assertTrue(passedOn)
    }

    @Test
    fun `an upload is passed on when Redis fails`() {
        every { values.get("quota:acme:limit:documents") } returns Mono.error(RedisConnectionFailureException("down"))
        val exchange = upload()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertTrue(passedOn)
        assertEquals(null, exchange.response.statusCode)
    }

    @Test
    fun `an upload is passed on after the time limit when Redis never answers`() {
        every { values.get("quota:acme:limit:documents") } returns Mono.never()

        // Virtual time: the filter's time limit is 200 ms; a lost limit fails here, it does not hang.
        StepVerifier.withVirtualTime { filter.filter(upload(), chain) }
            .expectSubscription()
            .expectNoEvent(Duration.ofMillis(199))
            .then { assertFalse(passedOn) }
            .thenAwait(Duration.ofMillis(1))
            .expectComplete()
            .verify(Duration.ofSeconds(5))

        assertTrue(passedOn)
    }

    @Test
    fun `a time limit of zero, which would switch every check off, is refused at startup`() {
        assertThrows(IllegalArgumentException::class.java) { QuotaEnforcementFilter(redis, Duration.ZERO) }
    }

    @Test
    fun `a query is passed on when Redis fails while counting it`() {
        every { values.get("quota:acme:limit:queries_per_day") } returns Mono.just("100")
        every { values.increment(any()) } returns Mono.error(RedisConnectionFailureException("down"))

        StepVerifier.create(filter.filter(exchange(HttpMethod.POST, "/api/v1/query"), chain)).verifyComplete()

        assertTrue(passedOn)
    }

    @Test
    fun `a query over the daily limit is refused and its count taken back`() {
        every { values.get("quota:acme:limit:queries_per_day") } returns Mono.just("5")
        every { values.increment(any()) } returns Mono.just(6L)
        every { values.decrement(any()) } returns Mono.just(5L)
        val exchange = exchange(HttpMethod.POST, "/api/v1/query/stream")

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertFalse(passedOn)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.response.statusCode)
        verify(exactly = 1) { values.decrement(any()) }
    }

    @Test
    fun `a failure of the request itself is not taken for a Redis failure`() {
        documents(limit = "10", count = "1")
        val failing = GatewayFilterChain { Mono.error(IllegalStateException("backend")) }

        StepVerifier.create(filter.filter(upload(), failing)).verifyError(IllegalStateException::class.java)
    }

    @Test
    fun `requests that carry no quota do not ask Redis`() {
        StepVerifier.create(filter.filter(exchange(HttpMethod.GET, "/api/v1/documents"), chain)).verifyComplete()
        StepVerifier.create(filter.filter(exchange(HttpMethod.POST, "/api/v1/documents/d1/reprocess"), chain)).verifyComplete()
        StepVerifier.create(filter.filter(exchange(HttpMethod.POST, "/api/v1/documents/cleanup/preview"), chain)).verifyComplete()
        StepVerifier.create(filter.filter(exchange(HttpMethod.POST, "/api/v1/documents", tenant = null), chain)).verifyComplete()

        assertTrue(passedOn)
        verify(exactly = 0) { redis.opsForValue() }
    }
}
