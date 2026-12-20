package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The rate limiter's refusal through the production chain. The limiter itself is Spring Cloud
 * Gateway's and ends the response without a body; here its bean allows one request a second,
 * so the refusal can be reached with a handful of requests.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.main.allow-bean-definition-overriding=true"],
)
@ActiveProfiles("test")
@Import(RateLimitRefusalTest.OneRequestASecond::class)
class RateLimitRefusalTest {

    @TestConfiguration
    class OneRequestASecond {
        @Bean
        @Primary
        fun defaultRedisRateLimiter(): RedisRateLimiter = RedisRateLimiter(1, 1)
    }

    @Autowired
    private lateinit var webTestClient: WebTestClient

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
        }
    }

    @BeforeEach
    fun setUp() = GatewayTestInfra.resetStubs()

    @Test
    fun `a request over the rate limit is a 429 problem that keeps the limiter's headers`() {
        GatewayTestInfra.wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/stats")).willReturn(aResponse().withStatus(200).withBody("{}"))
        )
        val token = GatewayTestInfra.token(tenantId = "rate-limited")
        fun stats() = webTestClient.get().uri("/api/v1/documents/stats").headers { it.setBearerAuth(token) }.exchange()

        // One token a second, a bucket of one: among a few requests in a row one is refused.
        val refused = (1..5).map { stats() }.firstOrNull { it.returnResult(String::class.java).status.value() == 429 }

        assertNotNull(refused, "no request was refused")
        assertEquals("0", refused.returnResult(String::class.java).responseHeaders.getFirst("X-RateLimit-Remaining"))
        GatewayTestInfra.assertProblemRequestIdMatchesHeader(refused, code = "TOO_MANY_REQUESTS")
    }
}
