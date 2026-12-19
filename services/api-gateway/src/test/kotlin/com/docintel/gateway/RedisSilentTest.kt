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
import java.net.ServerSocket
import java.time.Duration

/**
 * A Redis that is there and says nothing: the connection is accepted, no command is ever
 * answered. A refused connection fails at once whatever the timeouts are; this is the case the
 * timeouts on the shared Redis connection exist for. Without them a request waits for
 * Lettuce's default of 60 s a command.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RedisSilentTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    private val wireMock get() = GatewayTestInfra.wireMock

    companion object {
        /** Never accepted from: the kernel completes the handshake, nothing reads or replies. */
        private val silent = ServerSocket(0)

        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
            registry.add("spring.data.redis.host") { "127.0.0.1" }
            registry.add("spring.data.redis.port") { silent.localPort }
        }
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
    }

    @Test
    fun `a Redis that never answers delays a query by its timeouts and does not hang it`() {
        wireMock.stubFor(post(urlPathEqualTo("/query")).willReturn(okJson("""{"answer": "a"}""")))

        // The quota filter and the rate limiter each wait at most 1 s. The client gives up after
        // 20 s: well above that, well below the 60 s a missing timeout costs.
        webTestClient.mutate().responseTimeout(Duration.ofSeconds(20)).build()
            .post()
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
}
