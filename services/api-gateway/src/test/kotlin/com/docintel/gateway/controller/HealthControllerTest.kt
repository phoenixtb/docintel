package com.docintel.gateway.controller

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * /health, the public health check on the application port, reports the gateway's own
 * dependencies: OPA (stubbed on WireMock) and Redis (real). Actuator, metrics included, is
 * served only on the management port, which compose does not publish.
 */
// Boot turns metrics export off in tests unless asked; the Prometheus scrape needs it.
@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class HealthControllerTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @LocalServerPort
    private var serverPort: Int = 0

    @LocalManagementPort
    private var managementPort: Int = 0

    // Over real HTTP: a client bound to the application context would never reach the
    // management server.
    private fun managementClient(): WebTestClient =
        WebTestClient.bindToServer().baseUrl("http://localhost:$managementPort").build()

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
        }
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
    }

    private fun stubOpaHealthy() {
        GatewayTestInfra.wireMock.stubFor(get(urlPathEqualTo("/health")).willReturn(aResponse().withStatus(200)))
    }

    @Test
    fun `reports healthy when OPA and Redis are reachable`() {
        stubOpaHealthy()

        webTestClient.get()
            .uri("/health")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.status").isEqualTo("healthy")
            .jsonPath("$.dependencies.opa").isEqualTo("connected")
            .jsonPath("$.dependencies.redis").isEqualTo("connected")
    }

    @Test
    fun `reports degraded with 200 when OPA is unhealthy`() {
        // No /health stub: WireMock answers 404.
        webTestClient.get()
            .uri("/health")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.status").isEqualTo("degraded")
            .jsonPath("$.dependencies.opa").isEqualTo("unreachable")
            .jsonPath("$.dependencies.redis").isEqualTo("connected")
    }

    @Test
    fun `serves health on the application port without a token`() {
        stubOpaHealthy()

        webTestClient.get().uri("/health").exchange().expectStatus().isOk
    }

    @Test
    fun `does not serve actuator endpoints on the application port`() {
        assertNotEquals(serverPort, managementPort)

        webTestClient.get().uri("/actuator/prometheus").exchange().expectStatus().isUnauthorized
        webTestClient.get()
            .uri("/actuator/prometheus")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isNotFound
        webTestClient.get()
            .uri("/actuator/health")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isNotFound
    }

    @Test
    fun `serves prometheus metrics and actuator health on the management port without a token`() {
        managementClient().get()
            .uri("/actuator/prometheus")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .value { body -> assertTrue(body.contains("jvm_memory_used_bytes"), "no JVM metrics in scrape") }

        managementClient().get()
            .uri("/actuator/health")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.status").isEqualTo("UP")
    }

    @Test
    fun `refuses API requests on the management port even with a valid token`() {
        managementClient().get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isForbidden

        GatewayTestInfra.wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `identifies the service and its version`() {
        stubOpaHealthy()

        webTestClient.get()
            .uri("/health")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.service").isEqualTo("api-gateway")
            .jsonPath("$.version").exists()
    }
}
