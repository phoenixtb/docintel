package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.absent
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.request
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import com.github.tomakehurst.wiremock.verification.LoggedRequest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The gateway end to end, through the production security chain and route table:
 * real RS256 JWTs verified against a JWKS served by WireMock, OPA stubbed on WireMock,
 * a real Redis for the quota filter, and WireMock standing in for the backends.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GatewayIntegrationTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    private val wireMock get() = GatewayTestInfra.wireMock

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
        }
    }

    @Autowired
    private lateinit var circuitBreakers: CircuitBreakerRegistry

    @Autowired
    private lateinit var errorHandlers: List<org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler>

    @Autowired
    private lateinit var tenantFilter: com.docintel.gateway.filter.TenantFilter

    @Autowired
    private lateinit var identityFilter: com.docintel.gateway.filter.InternalIdentityFilter

    @Autowired
    private lateinit var opaFilter: com.docintel.gateway.filter.OpaAuthorizationFilter

    @Test
    fun `signs the identity after TenantFilter has set it and before OPA can refuse the request`() {
        // TenantFilter strips client-sent x-internal-* and sets the identity headers the token is
        // built from; a signer that ran first would sign what the client sent.
        assertTrue(tenantFilter.order < identityFilter.order, "TenantFilter must run first")
        assertTrue(identityFilter.order < opaFilter.order, "OPA runs after the signer")
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
        // Every WireMock-backed route shares one breaker; a failing test must not open it for the rest.
        GatewayTestInfra.resetCircuitBreakers(circuitBreakers)
    }

    private fun stubDocumentList() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"content": [], "totalElements": 0}""")
            )
        )
    }

    private fun identityOf(forwarded: LoggedRequest) =
        GatewayTestInfra.identityClaims(forwarded.getHeader("X-Internal-Identity"))

    @Test
    fun `routes a document list request to document-service`() {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.content").isArray
    }

    @Test
    fun `routes a document get request with its path parameter`() {
        val docId = "123e4567-e89b-12d3-a456-426614174000"
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/$docId")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"id": "$docId", "filename": "test.txt"}""")
            )
        )

        webTestClient.get()
            .uri("/api/v1/documents/$docId")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.id").isEqualTo(docId)
    }

    @Test
    fun `routes a reprocess to document-service with the domain hint`() {
        val docId = "123e4567-e89b-12d3-a456-426614174000"
        wireMock.stubFor(
            post(urlPathEqualTo("/internal/documents/$docId/reprocess")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"documentId": "$docId", "status": "PENDING"}""")
            )
        )

        webTestClient.post()
            .uri("/api/v1/documents/$docId/reprocess?domain=hr_policy")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.status").isEqualTo("PENDING")
        val forwarded = wireMock.findAll(
            postRequestedFor(urlPathEqualTo("/internal/documents/$docId/reprocess"))
                .withQueryParam("domain", equalTo("hr_policy")),
        ).single()
        assertEquals(listOf("document-service"), identityOf(forwarded).audience)
    }

    @Test
    fun `routes no other method to the reprocess path`() {
        val docId = "123e4567-e89b-12d3-a456-426614174000"

        webTestClient.get()
            .uri("/api/v1/documents/$docId/reprocess")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isNotFound
        wireMock.verify(0, anyRequestedFor(urlPathEqualTo("/internal/documents/$docId/reprocess")))
    }

    @Test
    fun `routes a query to rag-service`() {
        wireMock.stubFor(
            post(urlPathEqualTo("/query")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"answer": "Test answer", "sources": []}""")
            )
        )

        webTestClient.post()
            .uri("/api/v1/query")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"question": "What is the leave policy?"}""")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.answer").isEqualTo("Test answer")
    }

    @Test
    fun `passes query parameters to the downstream service`() {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents?status=COMPLETED&page=2")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk

        wireMock.verify(
            getRequestedFor(urlPathEqualTo("/internal/documents"))
                .withQueryParam("status", equalTo("COMPLETED"))
                .withQueryParam("page", equalTo("2"))
        )
    }

    @Test
    fun `streams a query response as server-sent events`() {
        wireMock.stubFor(
            post(urlPathEqualTo("/query/stream")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "text/event-stream")
                    .withBody("data: {\"token\": \"Hello\"}\n\n")
            )
        )

        webTestClient.post()
            .uri("/api/v1/query/stream")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"question": "Hi"}""")
            .exchange()
            .expectStatus().isOk
            .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
    }

    @Test
    fun `sends the tenant from the JWT claim, not from a client header`() {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers {
                it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme"))
                it.set("X-Tenant-Id", "victim")
            }
            .exchange()
            .expectStatus().isOk

        wireMock.verify(
            getRequestedFor(urlPathEqualTo("/internal/documents"))
                .withHeader("X-Tenant-Id", equalTo("acme"))
        )
    }

    @Test
    fun `does not forward a client-supplied X-User-Email the token has no claim for`() {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers {
                it.setBearerAuth(GatewayTestInfra.token())
                it.set("X-User-Email", "admin@victim.test")
            }
            .exchange()
            .expectStatus().isOk

        wireMock.verify(
            getRequestedFor(urlPathEqualTo("/internal/documents"))
                .withHeader("X-User-Email", absent())
        )
    }

    @Test
    fun `never forwards client-supplied role, department, org or internal-token headers`() {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers {
                it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme", subject = "user-7"))
                it.set("X-Request-Id", "req-forged")
                it.set("X-User-Role", "platform_admin")
                it.set("X-User-Department", "finance")
                it.set("X-Org-Id", "victim-org")
                it.set("X-Internal-Service-Token", "forged-token")
                // Headers the gateway never sets, one per reserved prefix: only stripping
                // (not an overwrite) can remove them.
                it.set("X-User-Clearance-Override", "secret")
                it.set("X-Tenant-Plan", "enterprise")
                it.set("X-Internal-Caller", "admin-service")
            }
            .exchange()
            .expectStatus().isOk

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents"))).single()
        assertEquals("tenant_user", forwarded.getHeader("X-User-Role"))
        assertFalse(forwarded.containsHeader("X-User-Department"))
        assertFalse(forwarded.containsHeader("X-Org-Id"))
        assertFalse(forwarded.containsHeader("X-User-Clearance-Override"))
        assertFalse(forwarded.containsHeader("X-Tenant-Plan"))
        assertFalse(forwarded.containsHeader("X-Internal-Caller"))
        assertFalse(forwarded.containsHeader("X-Internal-Service-Token"))
        val identity = identityOf(forwarded)
        assertEquals("tenant_user", identity.getStringClaim("role"))
        assertEquals("acme", identity.getStringClaim("tenant"))
        assertEquals("user-7", identity.subject)
        assertEquals("req-forged", identity.getStringClaim("rid"))
    }

    @Test
    fun `replaces a client request id outside the allowed shape before signing`() {
        stubDocumentList()

        // Only ids of [A-Za-z0-9._-]{1,64} reach backends, logs and the identity token.
        val response = webTestClient.get()
            .uri("/api/v1/documents")
            .headers {
                it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme", subject = "u7"))
                it.set("X-Request-Id", "x:victim")
            }
            .exchange()
            .expectStatus().isOk
            .returnResult(String::class.java)

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents"))).single()
        val requestId = forwarded.getHeader("X-Request-Id")
        assertEquals(requestId, UUID.fromString(requestId).toString())
        assertEquals(requestId, response.responseHeaders.getFirst("X-Request-Id"))
        assertEquals(requestId, identityOf(forwarded).getStringClaim("rid"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["platform_admin", "tenant_admin", "tenant_user"])
    fun `forwards the role claim of the token as X-User-Role`(role: String) {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers {
                it.setBearerAuth(GatewayTestInfra.token(extraClaims = mapOf("role" to role)))
                it.set("X-User-Role", "platform_admin")
            }
            .exchange()
            .expectStatus().isOk

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents"))).single()
        assertEquals(listOf(role), forwarded.header("X-User-Role").values())
        assertEquals(role, identityOf(forwarded).getStringClaim("role"))
    }

    @Test
    fun `signs the whole identity for the backend the route forwards to`() {
        stubDocumentList()
        val before = Instant.now().minusSeconds(1)

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers {
                it.setBearerAuth(
                    GatewayTestInfra.token(
                        tenantId = "acme",
                        subject = "user-7",
                        extraClaims = mapOf("role" to "tenant_admin", "clearance" to "confidential"),
                    )
                )
                it.set("X-Request-Id", "req-123")
            }
            .exchange()
            .expectStatus().isOk

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents"))).single()
        val identity = identityOf(forwarded)
        assertEquals("docintel-gateway", identity.issuer)
        assertEquals(listOf("document-service"), identity.audience)
        assertEquals("user-7", identity.subject)
        assertEquals("acme", identity.getStringClaim("tenant"))
        assertEquals("tenant_admin", identity.getStringClaim("role"))
        assertEquals("confidential", identity.getStringClaim("clearance"))
        assertEquals("req-123", identity.getStringClaim("rid"))
        assertEquals(forwarded.getHeader("X-User-Roles").split(",").filter { it.isNotBlank() }, identity.getStringListClaim("roles"))
        // Valid from now for one minute: long enough for the hop, too short to be worth stealing.
        assertTrue(identity.issueTime.toInstant() >= before)
        assertEquals(60, Duration.between(identity.issueTime.toInstant(), identity.expirationTime.toInstant()).seconds)
    }

    @Test
    fun `issues the token for a different audience on a route to another backend`() {
        wireMock.stubFor(get(urlPathEqualTo("/conversations")).willReturn(aResponse().withStatus(200).withBody("[]")))

        webTestClient.get()
            .uri("/api/v1/conversations")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isOk

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/conversations"))).single()
        assertEquals(listOf("rag-service"), identityOf(forwarded).audience)
    }

    @Test
    fun `rejects a request without a bearer token with 401`() {
        webTestClient.get()
            .uri("/api/v1/documents")
            .exchange()
            .expectStatus().isUnauthorized
            .expectBody()
            .jsonPath("$.code").isEqualTo("UNAUTHORIZED")

        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `rejects a token whose signature does not match the published key with 401`() {
        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token(signedBy = GatewayTestInfra.foreignKey)) }
            .exchange()
            .expectStatus().isUnauthorized

        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `writes the request id it returns into the 401 problem of a request without a token`() {
        val response = webTestClient.get().uri("/api/v1/documents").exchange().expectStatus().isUnauthorized

        val requestId = GatewayTestInfra.assertProblemRequestIdMatchesHeader(response)
        assertEquals(requestId, UUID.fromString(requestId).toString())
    }

    @Test
    fun `writes the request id it returns into the 401 problem of a refused token`() {
        val response = webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token(signedBy = GatewayTestInfra.foreignKey)) }
            .exchange()
            .expectStatus().isUnauthorized

        GatewayTestInfra.assertProblemRequestIdMatchesHeader(response)
    }

    @Test
    fun `keeps a well-formed client request id in a 401 problem and replaces a malformed one`() {
        val kept = webTestClient.get()
            .uri("/api/v1/documents")
            .header("X-Request-Id", "req-401")
            .exchange()
            .expectStatus().isUnauthorized
        assertEquals("req-401", GatewayTestInfra.assertProblemRequestIdMatchesHeader(kept))

        val replaced = webTestClient.get()
            .uri("/api/v1/documents")
            .header("X-Request-Id", "x:victim")
            .exchange()
            .expectStatus().isUnauthorized
        val requestId = GatewayTestInfra.assertProblemRequestIdMatchesHeader(replaced)
        assertEquals(requestId, UUID.fromString(requestId).toString())
    }

    // ---- Tenant lifecycle: long-running admin-service calls ---------------------------------
    // Each is delayed beyond the test profile's 2 s global response timeout; the routes'
    // 300 s timeout lets them through to the same backend path the catch-alls rewrite to.

    private val slowClient: WebTestClient
        get() = webTestClient.mutate().responseTimeout(Duration.ofSeconds(15)).build()

    private fun stubSlowAdmin(method: String, path: String) {
        wireMock.stubFor(
            request(method, urlPathEqualTo(path)).willReturn(aResponse().withStatus(200).withFixedDelay(3_000))
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["/api/v1/tenants/acme", "/api/v1/admin/tenants/acme"])
    fun `routes tenant deletion to admin-service's tenant path without the global response timeout`(path: String) {
        stubSlowAdmin("DELETE", "/internal/tenants/acme")

        slowClient.delete()
            .uri(path)
            .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme")) }
            .exchange()
            .expectStatus().isOk

        wireMock.verify(1, deleteRequestedFor(urlPathEqualTo("/internal/tenants/acme")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["/api/v1/tenants", "/api/v1/admin/tenants"])
    fun `routes tenant creation to admin-service's tenant path without the global response timeout`(path: String) {
        stubSlowAdmin("POST", "/internal/tenants")

        slowClient.post()
            .uri(path)
            .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme")) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"id": "beta"}""")
            .exchange()
            .expectStatus().isOk

        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/internal/tenants")))
    }

    @Test
    fun `rejects a token without a tenant_id claim with 403 before reaching any backend`() {
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = null)) }
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .jsonPath("$.code").isEqualTo("TENANT_CLAIM_MISSING")

        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `returns 403 when OPA denies the request`() {
        // A tenant no other test uses, so no cached OPA decision applies.
        GatewayTestInfra.stubOpa(allow = false)
        stubDocumentList()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = "opa-denied")) }
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .jsonPath("$.code").isEqualTo("FORBIDDEN")

        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `passes a downstream 404 through`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents/nonexistent")).willReturn(aResponse().withStatus(404))
        )

        webTestClient.get()
            .uri("/api/v1/documents/nonexistent")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isNotFound
    }

    @Test
    fun `passes a downstream 500 through`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents")).willReturn(
                aResponse().withStatus(500).withBody("""{"error": "Internal error"}""")
            )
        )

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().is5xxServerError
    }

    // ---- Non-normalised tenant paths ---------------------------------------------------------
    // OPA reads the tenant from the raw path, so a path whose tenant segment could resolve
    // differently downstream must never get as far as OPA or a backend. Spring Security's
    // StrictServerWebExchangeFirewall rejects these. Sent with java.net.http so that no client
    // normalises or re-encodes the path on the way.

    @LocalServerPort
    private var port: Int = 0

    private fun sendRaw(path: String): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
                .header("Authorization", "Bearer ${GatewayTestInfra.token(tenantId = "acme")}")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `routes a well-formed tenant path to admin-service`() {
        wireMock.stubFor(get(urlPathEqualTo("/internal/tenants/acme/users")).willReturn(aResponse().withStatus(200).withBody("[]")))

        val response = sendRaw("/api/v1/tenants/acme/users")

        assertEquals(200, response.statusCode())
        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/internal/tenants/acme/users")))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/api/v1/tenants/acme/../beta/users",
            "/api/v1/tenants/acme/./users",
            "/api/v1/tenants//beta/users",
            "/api/v1/tenants/acme;x=1/users",
            "/api/v1/tenants/acme%2F..%2Fbeta/users",
            "/api/v1/tenants/acme%2fusers",
            "/api/v1/tenants/%2E%2E/beta/users",
            "/api/v1/tenants/acme/%2e%2e/beta/users",
            "/api/v1/admin/cache/clear/acme/../beta",
        ]
    )
    fun `rejects a non-normalised tenant path before OPA or any backend`(path: String) {
        wireMock.stubFor(get(urlPathMatching("/internal/.*")).willReturn(aResponse().withStatus(200)))

        val response = sendRaw(path)

        assertEquals(400, response.statusCode())
        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
        wireMock.verify(0, postRequestedFor(urlPathEqualTo(GatewayTestInfra.OPA_ALLOW_PATH)))
        // The firewall sets the status and writes nothing; the gateway gives the refusal a body.
        assertEquals("application/problem+json", response.headers().firstValue("Content-Type").orElse(null))
        val problem = com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body())
        assertEquals("BAD_REQUEST", problem["code"].asText())
        assertEquals(response.headers().firstValue("X-Request-Id").orElse(null), problem["request_id"].asText())
    }

    // ---- Errors the framework would answer --------------------------------------------------

    @Test
    fun `a path no route serves is a 404 problem`() {
        val response = webTestClient.get().uri("/api/v9/nothing")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange().expectStatus().isNotFound

        GatewayTestInfra.assertProblemRequestIdMatchesHeader(response, code = "NOT_FOUND")
    }

    @Test
    fun `a request from an origin that is not allowed is a 403 problem`() {
        val response = webTestClient.get().uri("/api/v1/documents/stats")
            .header("Origin", "http://not-the-ui.test")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange().expectStatus().isForbidden

        GatewayTestInfra.assertProblemRequestIdMatchesHeader(response, code = "FORBIDDEN")
        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `the gateway's handler is the only one for unexpected errors`() {
        // Boot's own logs the whole URI; it must not exist beside the gateway's.
        assertEquals(
            listOf(com.docintel.gateway.error.UnexpectedErrorHandler::class.java.name),
            errorHandlers.map { it.javaClass.name },
        )
    }

    @Test
    fun `a backend's 404 without a body stays without one`() {
        wireMock.stubFor(get(urlPathEqualTo("/internal/documents/bodiless")).willReturn(aResponse().withStatus(404)))

        webTestClient.get().uri("/api/v1/documents/bodiless")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isNotFound
            .expectBody().isEmpty
    }
}
