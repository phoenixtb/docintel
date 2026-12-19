package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * Only a failure of the proxied call itself is answered as an upstream failure. Here Redis
 * (rate limits, quota counters) and document-service both point at a port nothing listens on:
 * both fail with a refused connection. The first costs a request nothing; the second is the
 * backend's and is answered as such.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class UpstreamFailureAttributionTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    private val wireMock get() = GatewayTestInfra.wireMock

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
            val closed = "127.0.0.1"
            registry.add("spring.data.redis.host") { closed }
            registry.add("spring.data.redis.port") { GatewayTestInfra.closedPort }
            registry.add("DOCUMENT_SERVICE_URL") { "http://$closed:${GatewayTestInfra.closedPort}" }
        }
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
    }

    @Test
    fun `a Redis outage costs a query neither its quota check's answer nor its backend`() {
        // POST /api/v1/query: the rate limiter and the quota filter both ask Redis before the
        // request is routed to rag-service (WireMock). Neither gets an answer; both let it through.
        wireMock.stubFor(post(urlPathEqualTo("/query")).willReturn(okJson("""{"answer": "a"}""")))

        webTestClient.post()
            .uri("/api/v1/query")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"query": "q"}""")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.answer").isEqualTo("a")

        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/query")))
    }

    @Test
    fun `answers an unreachable streaming backend with the 503 UPSTREAM_UNAVAILABLE envelope`() {
        val response = webTestClient.get()
            .uri("/api/v1/documents/events")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isEqualTo(503)

        GatewayTestInfra.assertEnvelopeRequestIdMatchesHeader(response, code = "UPSTREAM_UNAVAILABLE")
    }
}
