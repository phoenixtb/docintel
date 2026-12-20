package com.docintel.gateway

import com.docintel.gateway.filter.QuotaEnforcementFilter
import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.http.Fault
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * The daily query quota through the gateway with a real Redis: the counting script, its
 * atomicity under concurrent queries, the expiry of a day's count, and the unit a query that
 * was not answered gets back. rag-service is WireMock.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class QueryQuotaIntegrationTest {

    @Autowired private lateinit var webTestClient: WebTestClient
    @Autowired private lateinit var redis: ReactiveStringRedisTemplate
    @Autowired private lateinit var circuitBreakers: CircuitBreakerRegistry
    @Autowired private lateinit var meters: MeterRegistry
    @LocalServerPort private var port: Int = 0

    private val wireMock get() = GatewayTestInfra.wireMock

    private val CODE = Regex(""""code"\s*:\s*"([A-Z_]+)"""")

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
        }
    }

    // A tenant of its own per test: counts are never shared between tests.
    private val tenant = "quota-" + UUID.randomUUID().toString().take(8)

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
        GatewayTestInfra.resetCircuitBreakers(circuitBreakers)
        answerQueriesWith(200)
    }

    private fun answerQueriesWith(status: Int) {
        wireMock.stubFor(
            post(urlPathEqualTo("/query")).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody("""{"answer": "ok"}""")
            )
        )
    }

    private fun limit(queriesPerDay: Int) {
        redis.opsForValue().set(QuotaEnforcementFilter.limitKey(tenant), queriesPerDay.toString()).block()
    }

    private fun query() = webTestClient.post()
        .uri("/api/v1/query")
        .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = tenant)) }
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("""{"question": "q"}""")
        .exchange()

    /** The key of the day the gateway counted in: today's, or tomorrow's if midnight passed meanwhile. */
    private fun countKey(): String = redis.keys("quota:$tenant:queries:*").collectList().block()!!.single()

    private fun count(): Long? = redis.opsForValue().get(countKey()).block()?.toLong()

    /** A unit is given back after the response has gone out: poll for it, within a bound. */
    private fun awaitCount(expected: Long) {
        val key = countKey()
        val reached = Flux.interval(Duration.ZERO, Duration.ofMillis(20))
            .concatMap { redis.opsForValue().get(key).map(String::toLong).defaultIfEmpty(-1L) }
            .filter { it == expected }
            .blockFirst(Duration.ofSeconds(5))
        assertEquals(expected, reached, "count is ${count()}")
    }

    /** The gateway-wide count of quota checks with [outcome]; tests read differences. */
    private fun checks(outcome: String): Double =
        meters.find(QuotaEnforcementFilter.CHECKS_METRIC).tags("kind", "queries", "outcome", outcome).counter()?.count() ?: 0.0

    /** Sends [n] queries at once with a non-blocking client; returns each one's status and code. */
    private fun concurrently(n: Int): List<Pair<Int, String?>> {
        val client = WebClient.create("http://localhost:$port")
        val token = GatewayTestInfra.token(tenantId = tenant)
        return Flux.range(1, n)
            .flatMap({ _ ->
                client.post().uri("/api/v1/query")
                    .headers { it.setBearerAuth(token) }
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""{"question": "q"}""")
                    .exchangeToMono { response ->
                        response.bodyToMono(String::class.java).defaultIfEmpty("{}").map { body ->
                            response.statusCode().value() to CODE.find(body)?.groupValues?.get(1)
                        }
                    }
            }, n)
            .collectList().block(Duration.ofSeconds(30))!!
    }

    @Test
    fun `the queries of a day pass up to the limit, then are refused until 00 00 UTC`() {
        limit(2)

        query().expectStatus().isOk
        query().expectStatus().isOk
        val refused = query()
            .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
            .expectHeader().exists("Retry-After")
        GatewayTestInfra.assertProblemRequestIdMatchesHeader(refused, "QUOTA_EXCEEDED")

        wireMock.verify(2, postRequestedFor(urlPathEqualTo("/query")))
        assertEquals(2L, count())
    }

    @Test
    fun `a day's count expires when the UTC day ends`() {
        limit(5)

        query().expectStatus().isOk

        val key = countKey()
        val day = LocalDate.parse(key.substringAfterLast(':'))
        val endOfDay = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        val ttl = redis.getExpire(key).block()!!
        val expected = Duration.between(Instant.now(), endOfDay)
        assertTrue((ttl - expected).abs() < Duration.ofSeconds(5), "TTL $ttl, end of day in $expected")
    }

    @Test
    fun `concurrent queries never take more units than the limit`() {
        limit(5)

        val answers = concurrently(12)

        assertEquals(5, answers.count { it.first == 200 }, "answers $answers")
        assertEquals(7, answers.count { it == (429 to "QUOTA_EXCEEDED") }, "answers $answers")
        assertEquals(5L, count())
    }

    @Test
    fun `a query the rate limiter refuses takes no unit`() {
        limit(1000)
        val countedBefore = checks("counted")
        val givenBackBefore = checks("given_back")

        // Far beyond the query route's burst (30 at 20/s): some are refused however slow the runner.
        val answers = concurrently(150)

        val limited = answers.count { it == (429 to "TOO_MANY_REQUESTS") }
        val answered = answers.count { it.first == 200 }
        assertTrue(limited > 0, "no query was rate limited: $answers")
        awaitCount(answered.toLong())
        // The order itself: a refused query never reached the quota filter. Counted before the
        // limiter, it would show as counted and given back, with the same final count.
        assertEquals(answered.toDouble(), checks("counted") - countedBefore)
        assertEquals(0.0, checks("given_back") - givenBackBefore)
    }

    @Test
    fun `a query rag-service refuses gets its unit back`() {
        limit(1)
        answerQueriesWith(422)

        query().expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY)

        awaitCount(0)
        answerQueriesWith(200)
        query().expectStatus().isOk
    }

    @Test
    fun `a query whose backend drops the connection gets its unit back`() {
        limit(1)
        wireMock.stubFor(post(urlPathEqualTo("/query")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))

        query().expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY)

        awaitCount(0)
    }

    @Test
    fun `a tenant without a published limit is not counted`() {
        query().expectStatus().isOk
        query().expectStatus().isOk

        assertNull(redis.keys("quota:$tenant:queries:*").collectList().block()!!.firstOrNull())
    }
}
