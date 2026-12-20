package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.http.Fault
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How the gateway answers when a backend is slow, down or failing, through the production
 * filter chain and route table. The test profile sets the global response timeout to 2 s and
 * opens a backend's breaker after 3 failed calls out of 3.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class UpstreamResilienceTest {

    @Autowired
    private lateinit var baseClient: WebTestClient

    @Autowired
    private lateinit var circuitBreakers: CircuitBreakerRegistry

    private val webTestClient: WebTestClient
        get() = baseClient.mutate().responseTimeout(Duration.ofSeconds(15)).build()

    private val wireMock get() = GatewayTestInfra.wireMock

    companion object {
        private const val RESPONSE_TIMEOUT_MS = 2_000L

        /** Longer than the test profile's 2 s response timeout. */
        private const val STALL_MS = 4_000

        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
        }
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
        GatewayTestInfra.resetCircuitBreakers(circuitBreakers)
    }

    private fun getStats() =
        webTestClient.get()
            .uri("/api/v1/documents/stats")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()

    private fun postCleanupPreview() =
        webTestClient.post()
            .uri("/api/v1/documents/cleanup/preview")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{}")
            .exchange()

    private fun stallStats() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(STALL_MS).withBody("{}"))
        )
    }

    private fun statsCalls() = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents/stats"))).size


    @Test
    fun `answers 504 UPSTREAM_TIMEOUT when a backend stalls beyond the response timeout`() {
        stallStats()

        val startedAt = System.nanoTime()
        getStats()
            .expectStatus().isEqualTo(504)
            .expectBody()
            .jsonPath("$.code").isEqualTo("UPSTREAM_TIMEOUT")
        val elapsedMs = Duration.ofNanos(System.nanoTime() - startedAt).toMillis()

        assertTrue(elapsedMs in RESPONSE_TIMEOUT_MS until STALL_MS, "answered after $elapsedMs ms")
    }

    @Test
    fun `writes into a 504 problem the request id it forwarded and signed for the backend`() {
        stallStats()

        val requestId = GatewayTestInfra.assertProblemRequestIdMatchesHeader(
            getStats().expectStatus().isEqualTo(504),
            code = "UPSTREAM_TIMEOUT",
        )

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents/stats"))).single()
        assertEquals(requestId, forwarded.getHeader("X-Request-Id"))
        assertEquals(requestId, GatewayTestInfra.identityClaims(forwarded.getHeader("X-Internal-Identity")).getStringClaim("rid"))
    }

    @Test
    fun `never counts a timed-out POST against the backend's breaker, so it sends every one`() {
        wireMock.stubFor(
            post(urlPathEqualTo("/internal/documents/cleanup/preview"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(STALL_MS).withBody("{}"))
        )

        // One more than the breaker's window: had any counted, the fourth would be refused.
        repeat(4) {
            postCleanupPreview()
                .expectStatus().isEqualTo(504)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UPSTREAM_TIMEOUT")
        }

        wireMock.verify(4, postRequestedFor(urlPathEqualTo("/internal/documents/cleanup/preview")))
    }

    @Test
    fun `opens the breaker after repeated GET timeouts and answers 503 without calling the backend`() {
        stallStats()
        repeat(3) { getStats().expectStatus().isEqualTo(504) }
        val callsBeforeOpen = statsCalls()

        getStats()
            .expectStatus().isEqualTo(503)
            .expectBody()
            .jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")

        assertEquals(callsBeforeOpen, statsCalls())
    }

    @Test
    fun `does not cut a server-sent event stream that outlasts the global response timeout`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/events")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "text/event-stream")
                    .withFixedDelay(3_000)
                    .withBody("data: {\"status\": \"COMPLETED\"}\n\n")
            )
        )

        val body = webTestClient.get()
            .uri("/api/v1/documents/events")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
            .responseBody

        assertTrue(body!!.contains("COMPLETED"), "stream body was: $body")
    }

    private fun postFeedback() =
        webTestClient.post()
            .uri("/api/v1/feedback")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"rating": 1}""")
            .exchange()

    @Test
    fun `answers 503 UPSTREAM_UNAVAILABLE when a backend refuses the connection`() {
        // analytics-service routes point at a closed port in tests.
        postFeedback()
            .expectStatus().isEqualTo(503)
            .expectBody()
            .jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")
    }

    @Test
    fun `writes the request id it returns into a 503 problem`() {
        GatewayTestInfra.assertProblemRequestIdMatchesHeader(
            postFeedback().expectStatus().isEqualTo(503),
            code = "UPSTREAM_UNAVAILABLE",
        )
    }

    @Test
    fun `counts refused connections against the breaker whatever the method`() {
        repeat(3) { postFeedback().expectStatus().isEqualTo(503) }

        val breaker = circuitBreakers.circuitBreaker("127.0.0.1:${GatewayTestInfra.closedPort}")
        assertEquals(CircuitBreaker.State.OPEN, breaker.state)
    }

    @Test
    fun `names each backend's breaker after the host and port of its route URI`() {
        wireMock.stubFor(get(urlPathEqualTo("/internal/documents/stats")).willReturn(aResponse().withBody("{}")))
        getStats().expectStatus().isOk
        postFeedback().expectStatus().isEqualTo(503)

        val names = circuitBreakers.allCircuitBreakers.map { it.name }
        assertTrue("localhost:${wireMock.port()}" in names, "breakers: $names")
        assertTrue("127.0.0.1:${GatewayTestInfra.closedPort}" in names, "breakers: $names")
    }

    private fun openDocumentServiceBreaker() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )
        repeat(3) { getStats().expectStatus().is5xxServerError }
    }

    @Test
    fun `a backend that resets the connection before answering is a 502 UPSTREAM_CONNECTION_LOST`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )

        GatewayTestInfra.assertProblemRequestIdMatchesHeader(
            getStats().expectStatus().isEqualTo(502),
            code = "UPSTREAM_CONNECTION_LOST",
        )
    }

    @Test
    fun `opens the breaker after repeated connection failures and answers 503 without calling the backend`() {
        openDocumentServiceBreaker()
        val callsBeforeOpen = statsCalls()

        GatewayTestInfra.assertProblemRequestIdMatchesHeader(
            getStats().expectStatus().isEqualTo(503),
            code = "UPSTREAM_UNAVAILABLE",
        )

        assertEquals(callsBeforeOpen, statsCalls())
    }

    @Test
    fun `does not count a backend's own error responses against its breaker`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats")).willReturn(aResponse().withStatus(500).withBody("{}"))
        )
        repeat(4) { getStats().expectStatus().isEqualTo(500) }

        wireMock.verify(4, getRequestedFor(urlPathEqualTo("/internal/documents/stats")))
    }

    @Test
    fun `keeps streaming routes out of the breaker`() {
        openDocumentServiceBreaker()
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/events")).willReturn(
                aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream").withBody("data: {}\n\n")
            )
        )

        webTestClient.get()
            .uri("/api/v1/documents/events")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk
    }
}
