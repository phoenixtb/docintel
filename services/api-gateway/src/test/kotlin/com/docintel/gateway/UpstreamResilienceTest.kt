package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.http.Fault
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

    @Test
    fun `answers 504 UPSTREAM_TIMEOUT when a backend stalls beyond the response timeout`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(6_000).withBody("{}"))
        )

        val startedAt = System.nanoTime()
        getStats()
            .expectStatus().isEqualTo(504)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("UPSTREAM_TIMEOUT")
        val elapsedMs = Duration.ofNanos(System.nanoTime() - startedAt).toMillis()

        assertTrue(elapsedMs in RESPONSE_TIMEOUT_MS until 5_000, "answered after $elapsedMs ms")
    }

    @Test
    fun `does not retry a timed-out POST`() {
        wireMock.stubFor(
            post(urlPathEqualTo("/internal/documents/cleanup/preview"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(6_000).withBody("{}"))
        )

        webTestClient.post()
            .uri("/api/v1/documents/cleanup/preview")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{}")
            .exchange()
            .expectStatus().isEqualTo(504)

        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/internal/documents/cleanup/preview")))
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

    @Test
    fun `answers 503 UPSTREAM_UNAVAILABLE when a backend refuses the connection`() {
        // analytics-service routes point at a closed port in tests.
        webTestClient.post()
            .uri("/api/v1/feedback")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"rating": 1}""")
            .exchange()
            .expectStatus().isEqualTo(503)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("UPSTREAM_UNAVAILABLE")
    }

    private fun openDocumentServiceBreaker() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )
        repeat(3) { getStats().expectStatus().is5xxServerError }
    }

    @Test
    fun `opens the breaker after repeated backend failures and answers 503 without calling the backend`() {
        openDocumentServiceBreaker()
        val callsBeforeOpen = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents/stats"))).size

        getStats()
            .expectStatus().isEqualTo(503)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("UPSTREAM_UNAVAILABLE")

        wireMock.verify(callsBeforeOpen, getRequestedFor(urlPathEqualTo("/internal/documents/stats")))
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
