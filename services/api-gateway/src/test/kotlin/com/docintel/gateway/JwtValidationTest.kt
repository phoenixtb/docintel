package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.docintel.gateway.support.MutableClock
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.time.Duration
import java.time.Instant

/**
 * Which tokens the gateway accepts, through the production security chain: signature, expiry,
 * issuer and audience are all checked, and the verification cache never outlives `exp`.
 * The gateway's clock is a [MutableClock], so expiry is tested without waiting.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(MutableClock.Config::class)
class JwtValidationTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @Autowired
    private lateinit var clock: MutableClock

    private val wireMock get() = GatewayTestInfra.wireMock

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
        clock.set(Instant.now())
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents")).willReturn(
                aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""{"content": []}""")
            )
        )
    }

    private fun listDocuments(token: String) =
        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(token) }
            .exchange()

    private fun assertRefusedWithoutReachingABackend(token: String) {
        listDocuments(token)
            .expectStatus().isUnauthorized
            .expectBody()
            .jsonPath("$.error.code").isEqualTo("UNAUTHORIZED")

        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `accepts a token with the configured issuer and the project id among its audiences`() {
        listDocuments(GatewayTestInfra.token(issuedAt = clock.instant()))
            .expectStatus().isOk

        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/internal/documents")))
    }

    @Test
    fun `refuses a token from another issuer with 401`() {
        assertRefusedWithoutReachingABackend(
            GatewayTestInfra.token(issuer = "http://other-idp.test", issuedAt = clock.instant())
        )
    }

    @Test
    fun `refuses a token whose audience does not include the project id with 401`() {
        assertRefusedWithoutReachingABackend(
            GatewayTestInfra.token(
                audience = listOf(GatewayTestInfra.WEB_CLIENT_ID, "another-project"),
                issuedAt = clock.instant(),
            )
        )
    }

    @Test
    fun `refuses a token without an audience with 401`() {
        assertRefusedWithoutReachingABackend(GatewayTestInfra.token(audience = null, issuedAt = clock.instant()))
    }

    @Test
    fun `refuses an expired token with 401`() {
        assertRefusedWithoutReachingABackend(
            GatewayTestInfra.token(issuedAt = clock.instant().minus(Duration.ofMinutes(10)), lifetime = Duration.ofMinutes(5))
        )
    }

    @Test
    fun `refuses a token the cache has already verified once it has expired`() {
        val token = GatewayTestInfra.token(issuedAt = clock.instant(), lifetime = Duration.ofMinutes(2))
        listDocuments(token).expectStatus().isOk

        // Past exp and past the validator's 60 s clock skew; the cache's 5-minute entry is still live.
        clock.advance(Duration.ofMinutes(3).plusSeconds(1))

        listDocuments(token).expectStatus().isUnauthorized
        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/internal/documents")))
    }
}
