package com.docintel.gateway.filter

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ReactiveValueOperations
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * The query quota decision with Redis replaced by what the counting script answers: the count,
 * -1 without a limit, -2 when the quota is used up. The script itself runs against a real
 * Redis in QueryQuotaIntegrationTest.
 */
class QuotaEnforcementFilterTest {

    private val values = mockk<ReactiveValueOperations<String, String>>()
    private val redis = mockk<ReactiveStringRedisTemplate> { every { opsForValue() } returns values }
    private val meters = SimpleMeterRegistry()
    // 22:00 UTC: the day's quota renews in two hours.
    private val clock = Clock.fixed(Instant.parse("2026-12-21T22:00:00Z"), ZoneOffset.UTC)
    private val filter = QuotaEnforcementFilter(redis, clock, meters, Duration.ofMillis(200))

    private var passedOn = false
    private val answered = GatewayFilterChain { exchange ->
        passedOn = true
        exchange.response.statusCode = HttpStatus.OK
        Mono.empty()
    }

    private fun route(quota: String?) = Route.async().id("r").uri("http://backend").predicate { true }
        .metadata(if (quota == null) emptyMap() else mapOf(QuotaEnforcementFilter.QUOTA_METADATA to quota))
        .build()

    /** A request as the filter sees it after routing: the matched route names its quota. */
    private fun exchange(method: HttpMethod = HttpMethod.POST, quota: String? = "queries", tenant: String? = "acme") =
        MockServerWebExchange.from(
            MockServerHttpRequest.method(method, "/query").apply { tenant?.let { header(TenantFilter.TENANT_HEADER, it) } },
        ).apply { attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route(quota) }

    private fun isCount(script: RedisScript<*>) = script.scriptAsString.contains("INCR")
    private fun isGiveBack(script: RedisScript<*>) = script.scriptAsString.contains("EXISTS")

    private fun scriptAnswers(result: Flux<Long>) {
        every { redis.execute(match<RedisScript<Long>> { isCount(it) }, any<List<String>>(), any<List<String>>()) } returns result
        every { redis.execute(match<RedisScript<Long>> { isGiveBack(it) }, any<List<String>>(), any<List<String>>()) } returns Flux.just(2L)
    }

    private fun givenBack(times: Int) = verify(exactly = times) {
        redis.execute(match<RedisScript<Long>> { isGiveBack(it) }, listOf("quota:acme:queries:2026-12-21"), emptyList<String>())
    }

    private fun checks(outcome: String) =
        meters.find(QuotaEnforcementFilter.CHECKS_METRIC).tag("kind", "queries").tag("outcome", outcome).counter()?.count() ?: 0.0

    @Test
    fun `a query within the quota is counted for the UTC day and passed on`() {
        scriptAnswers(Flux.just(3L))

        StepVerifier.create(filter.filter(exchange(), answered)).verifyComplete()

        assertTrue(passedOn)
        assertEquals(1.0, checks("counted"))
        verify {
            redis.execute(
                match<RedisScript<Long>> { isCount(it) },
                listOf("quota:acme:limit:queries_per_day", "quota:acme:queries:2026-12-21"),
                listOf(Instant.parse("2026-12-22T00:00:00Z").epochSecond.toString()),
            )
        }
        givenBack(0)
    }

    @Test
    fun `a query over the quota is refused with when it renews and not passed on`() {
        scriptAnswers(Flux.just(-2L))
        val exchange = exchange()

        StepVerifier.create(filter.filter(exchange, answered)).verifyComplete()

        assertFalse(passedOn)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.response.statusCode)
        assertEquals("7200", exchange.response.headers.getFirst("Retry-After"))
        assertTrue(exchange.response.bodyAsString.block()!!.contains("\"code\":\"QUOTA_EXCEEDED\""))
        assertEquals(1.0, checks("refused"))
    }

    @Test
    fun `a counted query that is not answered gets its unit back`() {
        scriptAnswers(Flux.just(3L))
        val refusedByBackend = GatewayFilterChain { exchange ->
            exchange.response.statusCode = HttpStatus.UNPROCESSABLE_ENTITY
            Mono.empty()
        }

        StepVerifier.create(filter.filter(exchange(), refusedByBackend)).verifyComplete()

        givenBack(1)
        assertEquals(1.0, checks("given_back"))
    }

    @Test
    fun `a counted query whose backend fails gets its unit back and the failure is not taken for Redis's`() {
        scriptAnswers(Flux.just(3L))
        val failing = GatewayFilterChain { Mono.error(IllegalStateException("backend")) }

        StepVerifier.create(filter.filter(exchange(), failing)).verifyError(IllegalStateException::class.java)

        givenBack(1)
        assertEquals(0.0, checks("unchecked"))
    }

    @Test
    fun `a query the client gives up before any answer was sent gets its unit back`() {
        scriptAnswers(Flux.just(3L))
        val waiting = GatewayFilterChain { Mono.never() }

        // Counted (the script answered) and waiting for the backend when the client goes.
        StepVerifier.create(filter.filter(exchange(), waiting))
            .expectSubscription()
            .expectNoEvent(Duration.ofMillis(50))
            .thenCancel()
            .verify()

        givenBack(1)
    }

    @Test
    fun `a stream cut short after its answer began stays counted`() {
        scriptAnswers(Flux.just(3L))
        val cutShort = GatewayFilterChain { exchange ->
            exchange.response.statusCode = HttpStatus.OK
            exchange.response.setComplete().then(Mono.error(IllegalStateException("stream cut")))
        }

        StepVerifier.create(filter.filter(exchange(), cutShort)).verifyError(IllegalStateException::class.java)

        givenBack(0)
    }

    @Test
    fun `a tenant without a published limit is passed on uncounted`() {
        scriptAnswers(Flux.just(-1L))

        StepVerifier.create(filter.filter(exchange(), answered)).verifyComplete()

        assertTrue(passedOn)
        assertEquals(1.0, checks("no_limit"))
    }

    @Test
    fun `a query is passed on uncounted when Redis fails`() {
        scriptAnswers(Flux.error(RedisConnectionFailureException("down")))

        StepVerifier.create(filter.filter(exchange(), answered)).verifyComplete()

        assertTrue(passedOn)
        assertEquals(1.0, checks("unchecked"))
    }

    @Test
    fun `a query is passed on after the time limit when Redis never answers`() {
        scriptAnswers(Flux.never())

        // Virtual time: the filter's time limit is 200 ms; a lost limit fails here, it does not hang.
        StepVerifier.withVirtualTime { filter.filter(exchange(), answered) }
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
        assertThrows(IllegalArgumentException::class.java) { QuotaEnforcementFilter(redis, clock, meters, Duration.ZERO) }
    }

    @Test
    fun `requests that carry no quota do not ask Redis`() {
        StepVerifier.create(filter.filter(exchange(HttpMethod.GET), answered)).verifyComplete()
        StepVerifier.create(filter.filter(exchange(quota = null), answered)).verifyComplete()
        StepVerifier.create(filter.filter(exchange(quota = "documents"), answered)).verifyComplete()
        StepVerifier.create(filter.filter(exchange(tenant = null), answered)).verifyComplete()

        assertTrue(passedOn)
        verify(exactly = 0) { redis.execute(any<RedisScript<Long>>(), any<List<String>>(), any<List<String>>()) }
    }
}
