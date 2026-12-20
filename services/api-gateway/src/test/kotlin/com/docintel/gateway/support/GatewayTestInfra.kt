package com.docintel.gateway.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.web.reactive.server.WebTestClient
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * Shared, JVM-wide test infrastructure for gateway integration tests:
 *  - one WireMock server standing in for the downstream services, OPA and the IdP's JWKS endpoint;
 *  - one real Redis (quota filter, /health);
 *  - an RSA key whose public half WireMock serves as the JWKS, so tests send real signed JWTs
 *    through the production JWT decoder.
 *
 * Containers start on first use and are removed by Testcontainers' reaper when the JVM exits.
 */
object GatewayTestInfra {

    /** The gateway's identity-signing key for the test run; backends would hold the public half. */
    val identityKey: ECKey = ECKeyGenerator(Curve.P_256).generate()

    /** Base64 PKCS#8 DER, the form INTERNAL_IDENTITY_PRIVATE_KEY has. */
    val identityPrivateKeyProperty: String =
        Base64.getEncoder().encodeToString(identityKey.toECPrivateKey().encoded)

    /**
     * The claims of the `X-Internal-Identity` token on a request WireMock received, after
     * checking its signature with the public half of [identityKey] as a backend does.
     */
    fun identityClaims(token: String?): JWTClaimsSet {
        assertNotNull(token, "no X-Internal-Identity header was forwarded")
        val jwt = SignedJWT.parse(token)
        assertEquals(JWSAlgorithm.ES256, jwt.header.algorithm)
        assertEquals(true, jwt.verify(ECDSAVerifier(identityKey.toECPublicKey())), "signature does not verify")
        return jwt.jwtClaimsSet
    }

    /** Issuer and audience the test profile requires (application-test.yml). */
    const val ISSUER = "http://idp.test"
    const val AUDIENCE = "docintel-project-test"
    const val WEB_CLIENT_ID = "web-client-test"
    private const val JWKS_PATH = "/oauth/v2/keys"
    const val OPA_ALLOW_PATH = "/v1/data/docintel/authz/allow"

    /** The browser-session client of the test profile and the IdP's token endpoint on WireMock. */
    const val SESSION_CLIENT_ID = "session-client-test"
    const val TOKEN_PATH = "/oauth/v2/token"

    // Same image as the redis service in docker-compose.yml and document-service's tests.
    val redis: GenericContainer<*> = GenericContainer(DockerImageName.parse("redis:7.4.0-alpine"))
        .withExposedPorts(6379)
        .waitingFor(Wait.forListeningPort())
        .apply { start() }

    /**
     * The session store: a second Redis with a password of its own, as in the stack, so a
     * session written to the shared Redis by mistake would be found there by a test.
     */
    const val SESSION_STORE_PASSWORD = "session-store-test"
    val sessionStore: GenericContainer<*> = GenericContainer(DockerImageName.parse("redis:7.4.0-alpine"))
        .withCommand("redis-server", "--requirepass", SESSION_STORE_PASSWORD)
        .withExposedPorts(6379)
        .waitingFor(Wait.forListeningPort())
        .apply { start() }

    val wireMock: WireMockServer = WireMockServer(WireMockConfiguration.options().dynamicPort())
        .apply { start() }

    private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("test-key").generate()

    /** Same key id as the published key but different key material: signatures must not verify. */
    val foreignKey: RSAKey = RSAKeyGenerator(2048).keyID("test-key").generate()

    /**
     * A key with an id the JWKS does not publish until a test calls [publishKeys] with it: a
     * token it signs makes the decoder refetch the JWKS, as after a key rotation at the IdP.
     */
    val rotatedKey: RSAKey = RSAKeyGenerator(2048).keyID("rotated-key").generate()

    val wireMockUrl: String get() = "http://localhost:${wireMock.port()}"

    /**
     * A port nothing listens on: analytics-service routes point here, so a request to them is
     * refused at connect. Its authority (127.0.0.1:port) differs from WireMock's
     * (localhost:port), so it has a circuit breaker of its own.
     */
    val closedPort: Int = ServerSocket(0).use { it.localPort }

    fun registerProperties(registry: DynamicPropertyRegistry) {
        registry.add("spring.data.redis.host") { redis.host }
        registry.add("spring.data.redis.port") { redis.getMappedPort(6379) }
        registry.add("docintel.security.jwt.jwk-set-uri") { "$wireMockUrl$JWKS_PATH" }
        registry.add("docintel.opa.url") { wireMockUrl }
        registry.add("docintel.session.token-uri") { "$wireMockUrl$TOKEN_PATH" }
        registry.add("docintel.session.store.host") { sessionStore.host }
        registry.add("docintel.session.store.port") { sessionStore.getMappedPort(6379) }
        registry.add("docintel.session.store.password") { SESSION_STORE_PASSWORD }
        registry.add("docintel.security.internal-identity.private-key") { identityPrivateKeyProperty }
        registry.add("DOCUMENT_SERVICE_URL") { wireMockUrl }
        registry.add("RAG_SERVICE_URL") { wireMockUrl }
        registry.add("ADMIN_SERVICE_URL") { wireMockUrl }
        registry.add("INGESTION_SERVICE_URL") { wireMockUrl }
        registry.add("DATA_LOADER_URL") { wireMockUrl }
        registry.add("ANALYTICS_SERVICE_URL") { "http://127.0.0.1:$closedPort" }
    }

    /** Closes every upstream circuit breaker, so failures provoked by one test do not leak into the next. */
    fun resetCircuitBreakers(registry: CircuitBreakerRegistry) {
        registry.allCircuitBreakers.forEach { it.reset() }
    }

    /** Clears every stub and request log, then re-adds the JWKS and OPA-allow stubs. */
    fun resetStubs() {
        wireMock.resetAll()
        publishKeys(signingKey)
        stubOpa(allow = true)
    }

    /** Serves the public halves of [keys] as the IdP's JWKS. */
    fun publishKeys(vararg keys: RSAKey) {
        wireMock.stubFor(
            get(urlPathEqualTo(JWKS_PATH)).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(JWKSet(keys.map { it.toPublicJWK() }).toString())
            )
        )
    }

    /** Makes the IdP's JWKS endpoint answer [status], as during an IdP outage. */
    fun failKeySet(status: Int) {
        wireMock.stubFor(get(urlPathEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(status)))
    }

    /**
     * Asserts that a gateway problem document carries the same request id as the response's
     * X-Request-Id header, and that it is a real id ("-" means none was found); with [code],
     * also the document's code. Returns the id.
     */
    fun assertProblemRequestIdMatchesHeader(response: WebTestClient.ResponseSpec, code: String? = null): String {
        val result = response.expectBody().returnResult()
        val header = result.responseHeaders.getFirst("X-Request-Id")
        val error = ObjectMapper().readTree(result.responseBody)
        assertEquals("application/problem+json", result.responseHeaders.contentType?.toString())
        if (code != null) assertEquals(code, error["code"].asText())
        val body = error["request_id"].asText()
        assertNotNull(header, "X-Request-Id response header")
        assertNotEquals("-", body)
        assertEquals(header, body)
        return body
    }

    fun stubOpa(allow: Boolean) {
        wireMock.stubFor(
            post(urlPathEqualTo(OPA_ALLOW_PATH)).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"result": $allow}""")
            )
        )
    }

    /**
     * A JWT signed with the key behind the stubbed JWKS, accepted by the test profile's issuer and
     * audience checks unless told otherwise. Pass null for tenantId or audience to leave that
     * claim out, and null for lifetime to leave out `exp`. Like a Zitadel token, `aud` lists the
     * client id next to the project id.
     */
    fun token(
        tenantId: String? = "acme",
        subject: String = "user-1",
        extraClaims: Map<String, Any> = emptyMap(),
        signedBy: RSAKey = signingKey,
        issuer: String = ISSUER,
        audience: List<String>? = listOf(WEB_CLIENT_ID, AUDIENCE),
        issuedAt: Instant = Instant.now(),
        lifetime: Duration? = Duration.ofMinutes(5),
    ): String {
        val claims = JWTClaimsSet.Builder()
            .subject(subject)
            .issuer(issuer)
            .issueTime(Date.from(issuedAt))
            .apply { if (lifetime != null) expirationTime(Date.from(issuedAt.plus(lifetime))) }
            .claim("roles", listOf("documents:r", "query:execute"))
            .apply { if (audience != null) audience(audience) }
            .apply { if (tenantId != null) claim("tenant_id", tenantId) }
            .apply { extraClaims.forEach { (name, value) -> claim(name, value) } }
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256)
            .keyID(signedBy.keyID)
            .type(JOSEObjectType.JWT)
            .build()
        return SignedJWT(header, claims).apply { sign(RSASSASigner(signedBy)) }.serialize()
    }

    /** The id token the IdP returns with the code exchange: for the session client, echoing [nonce]. */
    fun idToken(nonce: String, subject: String = "user-1", issuedAt: Instant = Instant.now()): String {
        val claims = JWTClaimsSet.Builder()
            .subject(subject)
            .issuer(ISSUER)
            .audience(SESSION_CLIENT_ID)
            .issueTime(Date.from(issuedAt))
            .expirationTime(Date.from(issuedAt.plus(Duration.ofHours(12))))
            .claim("nonce", nonce)
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.keyID).type(JOSEObjectType.JWT).build()
        return SignedJWT(header, claims).apply { sign(RSASSASigner(signingKey)) }.serialize()
    }
}
