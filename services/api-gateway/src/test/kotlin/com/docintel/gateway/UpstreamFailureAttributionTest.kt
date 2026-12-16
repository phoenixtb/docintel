package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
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
 * (quota counters) and document-service both point at a port nothing listens on: both fail with
 * a refused connection, and only the second is the backend's.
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
    fun `answers a Redis outage in the quota filter with Boot's 500, not UPSTREAM_UNAVAILABLE, and calls no backend`() {
        // POST /api/v1/query: the quota filter reads its Redis counters before routing to rag-service (WireMock).
        webTestClient.post()
            .uri("/api/v1/query")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"query": "q"}""")
            .exchange()
            .expectStatus().isEqualTo(500)
            .expectBody()
            .jsonPath("$.status").isEqualTo(500)
            .jsonPath("$.error.code").doesNotExist()

        wireMock.verify(0, anyRequestedFor(urlPathMatching("/query.*")))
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
