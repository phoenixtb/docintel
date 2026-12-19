package com.docintel.gateway

import com.docintel.gateway.support.GatewayTestInfra
import com.docintel.gateway.support.GatewayTestInfra.SESSION_CLIENT_ID
import com.docintel.gateway.support.GatewayTestInfra.TOKEN_PATH
import com.docintel.gateway.support.MutableClock
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.delete
import com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.http.Fault
import com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseCookie
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.util.UriComponentsBuilder
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The browser session (ADR-0011, docs/contracts/browser-session.md) through the production
 * security chain, with WireMock as the IdP's token endpoint and key set: the gateway signs a
 * user in, keeps the tokens, and a request that carries only the cookie is authenticated,
 * authorised and forwarded exactly as one with a bearer token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(MutableClock.Config::class)
class BrowserSessionTest {

    @Autowired private lateinit var webTestClient: WebTestClient
    @Autowired private lateinit var clock: MutableClock

    private val wireMock get() = GatewayTestInfra.wireMock
    private val json = ObjectMapper()

    companion object {
        const val COOKIE = "DOCINTEL_SESSION"
        const val DOCUMENT = "/internal/documents/6f1c0d0e-0000-4000-8000-000000000001"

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
        wireMock.stubFor(delete(urlPathEqualTo(DOCUMENT)).willReturn(aResponse().withStatus(202)))
    }

    // ---- the IdP ------------------------------------------------------------------------------

    private fun tokenResponse(refreshToken: String, nonce: String? = null, subject: String = "user-1"): String =
        json.writeValueAsString(
            buildMap {
                put("access_token", GatewayTestInfra.token(subject = subject, issuedAt = clock.instant(),
                    extraClaims = mapOf("role" to "tenant_admin", "email" to "ada@acme.test", "name" to "Ada")))
                put("token_type", "Bearer")
                put("expires_in", 300)
                put("refresh_token", refreshToken)
                if (nonce != null) put("id_token", GatewayTestInfra.idToken(nonce, subject, clock.instant()))
            }
        )

    private fun stubToken(grantType: String, status: Int = 200, body: String, delay: Duration? = null) {
        wireMock.stubFor(
            post(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("grant_type=$grantType")).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)
                    .apply { if (delay != null) withFixedDelay(delay.toMillis().toInt()) }
            )
        )
    }

    // ---- the browser --------------------------------------------------------------------------

    private data class Started(val cookie: ResponseCookie, val state: String, val nonce: String, val location: String)

    private fun startSignIn(returnTo: String? = "/documents"): Started {
        val result = webTestClient.get()
            .uri { it.path("/oauth2/authorization/zitadel").apply { if (returnTo != null) queryParam("return", "{r}") }.build(returnTo) }
            .exchange()
            .expectStatus().isFound
            .expectBody().returnResult()
        val location = result.responseHeaders.location!!.toString()
        val query = queryOf(location)
        return Started(result.responseCookies.getFirst(COOKIE)!!, query.getValue("state"), query.getValue("nonce"), location)
    }

    /** The query parameters of [url], decoded. */
    private fun queryOf(url: String): Map<String, String> =
        UriComponentsBuilder.fromUriString(url).build().queryParams.toSingleValueMap()
            .mapValues { java.net.URLDecoder.decode(it.value, Charsets.UTF_8) }

    private fun comeBack(started: Started, state: String = started.state) =
        webTestClient.get()
            .uri { it.path("/login/oauth2/code/zitadel").queryParam("code", "code-1").queryParam("state", "{s}").build(state) }
            .cookie(COOKIE, started.cookie.value)
            .exchange()

    /** A whole sign-in; the value of the session cookie the browser ends up with. */
    private fun signIn(returnTo: String? = "/documents"): String {
        val started = startSignIn(returnTo)
        stubToken("authorization_code", body = tokenResponse("refresh-1", started.nonce))
        val back = comeBack(started).expectStatus().isFound.expectBody().returnResult()
        return back.responseCookies.getFirst(COOKIE)!!.value
    }

    private fun listDocuments(cookie: String?) =
        webTestClient.get().uri("/api/v1/documents")
            .apply { if (cookie != null) cookie(COOKIE, cookie) }
            .exchange()

    private fun session(cookie: String?): com.fasterxml.jackson.databind.JsonNode {
        val result = webTestClient.get().uri("/auth/session")
            .apply { if (cookie != null) cookie(COOKIE, cookie) }
            .exchange().expectStatus().isOk.expectBody().returnResult()
        // Asking never moves the session to another id: the UI's other requests carry this one.
        assertNull(result.responseCookies.getFirst(COOKIE)?.value?.takeIf { it.isNotEmpty() && it != cookie })
        return json.readTree(result.responseBody)
    }

    // ---- sign-in ------------------------------------------------------------------------------

    @Test
    fun `sign-in sends the browser to the IdP with a code request bound by PKCE, state and nonce`() {
        val started = startSignIn()

        assertTrue(started.location.startsWith("http://idp.test/oauth/v2/authorize?"), started.location)
        val query = queryOf(started.location)
        assertEquals("code", query["response_type"])
        assertEquals(SESSION_CLIENT_ID, query["client_id"])
        assertEquals("S256", query["code_challenge_method"])
        assertFalse(query["code_challenge"].isNullOrBlank())
        assertEquals("http://gateway.test/login/oauth2/code/zitadel", query["redirect_uri"])
        assertTrue(query.getValue("scope").split(" ").containsAll(listOf("openid", "offline_access")))
        assertFalse(started.location.contains("session-secret-test"))
    }

    @Test
    fun `the session cookie is unreadable by script, lax and for the whole gateway`() {
        val cookie = startSignIn().cookie

        assertTrue(cookie.isHttpOnly)
        assertEquals("Lax", cookie.sameSite)
        assertEquals("/", cookie.path)
        assertNull(cookie.domain)
    }

    @Test
    fun `coming back with the code leaves a signed-in session under a new id and returns to the UI page asked for`() {
        val started = startSignIn("/documents?tab=mine")
        stubToken("authorization_code", body = tokenResponse("refresh-1", started.nonce))

        val back = comeBack(started).expectStatus().isFound.expectBody().returnResult()

        assertEquals("http://ui.test/documents?tab=mine", back.responseHeaders.location.toString())
        val signedIn = back.responseCookies.getFirst(COOKIE)!!
        assertNotEquals(started.cookie.value, signedIn.value)
        assertTrue(signedIn.isHttpOnly)
        // The code was exchanged as the confidential client, with the PKCE verifier.
        wireMock.verify(
            1,
            postRequestedFor(urlPathEqualTo(TOKEN_PATH))
                .withBasicAuth(com.github.tomakehurst.wiremock.client.BasicCredentials(SESSION_CLIENT_ID, "session-secret-test"))
                .withRequestBody(containing("code=code-1"))
                .withRequestBody(containing("code_verifier="))
        )
        listDocuments(signedIn.value).expectStatus().isOk
        // The id from before sign-in is not signed in.
        listDocuments(started.cookie.value).expectStatus().isUnauthorized
    }

    @Test
    fun `a return target that is not a path of the UI becomes its start page`() {
        for (target in listOf("https://evil.test/", "//evil.test", "/\\evil.test", "documents", null)) {
            val started = startSignIn(target)
            stubToken("authorization_code", body = tokenResponse("refresh-1", started.nonce))

            val back = comeBack(started).expectStatus().isFound.expectBody().returnResult()

            assertEquals("http://ui.test/", back.responseHeaders.location.toString(), "return=$target")
        }
    }

    @Test
    fun `a callback with a state the session did not issue signs nobody in`() {
        val started = startSignIn()
        stubToken("authorization_code", body = tokenResponse("refresh-1", started.nonce))

        val back = comeBack(started, state = "forged").expectStatus().isFound.expectBody().returnResult()

        assertEquals("http://ui.test/?signin=failed", back.responseHeaders.location.toString())
        wireMock.verify(0, postRequestedFor(urlPathEqualTo(TOKEN_PATH)))
        listDocuments(started.cookie.value).expectStatus().isUnauthorized
    }

    @Test
    fun `an id token for another nonce signs nobody in`() {
        val started = startSignIn()
        stubToken("authorization_code", body = tokenResponse("refresh-1", nonce = "not-the-one-sent"))

        val back = comeBack(started).expectStatus().isFound.expectBody().returnResult()

        assertEquals("http://ui.test/?signin=failed", back.responseHeaders.location.toString())
        listDocuments(started.cookie.value).expectStatus().isUnauthorized
    }

    // ---- requests of a session ----------------------------------------------------------------

    @Test
    fun `a request with only the cookie reaches the backend with the signed identity and without the cookie`() {
        val cookie = signIn()

        listDocuments(cookie).expectStatus().isOk

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents"))).single()
        assertEquals("acme", forwarded.getHeader("X-Tenant-Id"))
        assertEquals("user-1", forwarded.getHeader("X-User-Id"))
        assertEquals("tenant_admin", forwarded.getHeader("X-User-Role"))
        assertEquals("user-1", GatewayTestInfra.identityClaims(forwarded.getHeader("X-Internal-Identity")).subject)
        assertFalse(forwarded.containsHeader(HttpHeaders.COOKIE))
        assertFalse(forwarded.containsHeader(HttpHeaders.AUTHORIZATION))
    }

    @Test
    fun `no cookie and no token is 401 and starts no session`() {
        val result = listDocuments(null).expectStatus().isUnauthorized.expectBody().returnResult()

        assertNull(result.responseCookies.getFirst(COOKIE))
        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `a cookie naming no session is 401`() {
        listDocuments("3f2b0a2e-1111-4222-8333-444455556666").expectStatus().isUnauthorized
        wireMock.verify(0, anyRequestedFor(urlPathMatching("/internal/.*")))
    }

    @Test
    fun `a bearer token is used as before, whatever cookie comes with it`() {
        val cookie = signIn()
        val other = GatewayTestInfra.token(subject = "machine-7", issuedAt = clock.instant())

        webTestClient.get().uri("/api/v1/documents").cookie(COOKIE, cookie).headers { it.setBearerAuth(other) }
            .exchange().expectStatus().isOk
        webTestClient.get().uri("/api/v1/documents").cookie(COOKIE, cookie).headers { it.setBearerAuth("not-a-token") }
            .exchange().expectStatus().isUnauthorized

        val forwarded = wireMock.findAll(getRequestedFor(urlPathEqualTo("/internal/documents"))).single()
        assertEquals("machine-7", forwarded.getHeader("X-User-Id"))
    }

    @Test
    fun `the generated login page is not served`() {
        webTestClient.get().uri("/login").exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `the id token is checked against the gateway's clock`() {
        // A day ahead of the machine: for the system clock this id token is issued in the future.
        clock.advance(Duration.ofDays(1))

        listDocuments(signIn()).expectStatus().isOk
    }

    // ---- renewal ------------------------------------------------------------------------------

    @Test
    fun `an access token past its time is renewed once, with the refresh token, and the new one is used`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", body = tokenResponse("refresh-2"))

        listDocuments(cookie).expectStatus().isOk
        listDocuments(cookie).expectStatus().isOk

        wireMock.verify(
            1,
            postRequestedFor(urlPathEqualTo(TOKEN_PATH))
                .withRequestBody(containing("grant_type=refresh_token"))
                .withRequestBody(containing("refresh_token=refresh-1"))
        )
        // Once: the renewed token is good for its own five minutes.
        wireMock.verify(1, postRequestedFor(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("grant_type=refresh_token")))
    }

    @Test
    fun `the next renewal uses the refresh token the last one returned`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", body = tokenResponse("refresh-2"))
        listDocuments(cookie).expectStatus().isOk

        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", body = tokenResponse("refresh-3"))
        listDocuments(cookie).expectStatus().isOk

        wireMock.verify(1, postRequestedFor(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("refresh_token=refresh-1")))
        wireMock.verify(1, postRequestedFor(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("refresh_token=refresh-2")))
    }

    @Test
    fun `a renewal is in the session store before the request that made it is answered`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", body = tokenResponse("refresh-2"))
        // The first request's backend is slow: its response, and with it the usual end-of-request
        // save of the session, comes long after the renewal.
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents")).inScenario("slow first").whenScenarioStateIs(STARTED)
                .willSetStateTo("answered once")
                .willReturn(aResponse().withStatus(200).withFixedDelay(1500).withBody("""{"content": []}"""))
        )
        wireMock.stubFor(
            get(urlPathEqualTo("/internal/documents")).inScenario("slow first").whenScenarioStateIs("answered once")
                .willReturn(aResponse().withStatus(200).withBody("""{"content": []}"""))
        )

        val first = CompletableFuture.supplyAsync { listDocuments(cookie).returnResult(String::class.java).status.value() }
        await().atMost(Duration.ofSeconds(5)).until {
            wireMock.countRequestsMatching(getRequestedFor(urlPathEqualTo("/internal/documents")).build()).count >= 1
        }
        // The second request loads the session from the store while the first is still open.
        listDocuments(cookie).expectStatus().isOk
        assertFalse(first.isDone, "the first request was meant to be still waiting for its backend")

        assertEquals(200, first.get())
        wireMock.verify(1, postRequestedFor(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("grant_type=refresh_token")))
    }

    @Test
    fun `requests of one session that arrive together share one renewal`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", body = tokenResponse("refresh-2"), delay = Duration.ofMillis(400))

        val answers = (1..6).map { CompletableFuture.supplyAsync { listDocuments(cookie).returnResult(String::class.java).status.value() } }
            .map { it.get() }

        assertEquals(List(6) { 200 }, answers)
        wireMock.verify(1, postRequestedFor(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("grant_type=refresh_token")))
    }

    @Test
    fun `a renewal the IdP refuses ends the sign-in`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", status = 400, body = """{"error": "invalid_grant"}""")

        listDocuments(cookie).expectStatus().isUnauthorized
        // Not tried again: the tokens are gone from the session.
        listDocuments(cookie).expectStatus().isUnauthorized

        wireMock.verify(1, postRequestedFor(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("grant_type=refresh_token")))
        assertFalse(session(cookie)["authenticated"].asBoolean())
    }

    @Test
    fun `an IdP that cannot be reached for a renewal is 503 and the session survives it`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        stubToken("refresh_token", status = 503, body = "")

        val refused = listDocuments(cookie).expectStatus().isEqualTo(503)
        GatewayTestInfra.assertEnvelopeRequestIdMatchesHeader(refused, "SERVICE_UNAVAILABLE")

        stubToken("refresh_token", body = tokenResponse("refresh-2"))
        listDocuments(cookie).expectStatus().isOk
    }

    @Test
    fun `a connection to the IdP that breaks during a renewal is 503 and the session survives it`() {
        val cookie = signIn()
        clock.advance(Duration.ofMinutes(6))
        wireMock.stubFor(
            post(urlPathEqualTo(TOKEN_PATH)).withRequestBody(containing("grant_type=refresh_token"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )

        listDocuments(cookie).expectStatus().isEqualTo(503)

        stubToken("refresh_token", body = tokenResponse("refresh-2"))
        listDocuments(cookie).expectStatus().isOk
    }

    // ---- what the session store holds ---------------------------------------------------------

    @Test
    fun `a session is kept in the gateway's own store, with its tokens and without the client's secret`() {
        signIn()
        fun dump(redis: org.testcontainers.containers.GenericContainer<*>, vararg auth: String): String {
            val cli = arrayOf("redis-cli", *auth, "--no-auth-warning")
            val keys = redis.execInContainer(*cli, "keys", "*").stdout.lines().filter { it.isNotBlank() }
            return keys.joinToString("\n") { key ->
                key + "\n" + redis.execInContainer(*cli, "hgetall", key).stdout
            }
        }

        val store = dump(GatewayTestInfra.sessionStore, "-a", GatewayTestInfra.SESSION_STORE_PASSWORD)
        assertTrue(store.contains("docintel:gateway:session:sessions:"), store.take(200))
        assertTrue(store.contains("refresh-1"), "the session's refresh token is what the store is for")
        assertFalse(store.contains("session-secret-test"), "the client secret in a session")
        assertFalse(store.contains("ClientRegistration"), "the client registration in a session")

        assertFalse(dump(GatewayTestInfra.redis).contains("docintel:gateway:session"), "a session in the shared Redis")
    }

    // ---- what the UI asks ---------------------------------------------------------------------

    @Test
    fun `the session endpoint says who is signed in and hands out the CSRF token, and no token`() {
        val cookie = signIn()

        val body = session(cookie)

        assertTrue(body["authenticated"].asBoolean())
        assertEquals("user-1", body["user"]["id"].asText())
        assertEquals("acme", body["user"]["tenantId"].asText())
        assertEquals("tenant_admin", body["user"]["role"].asText())
        assertEquals("ada@acme.test", body["user"]["email"].asText())
        assertEquals("Ada", body["user"]["name"].asText())
        assertFalse(body["csrfToken"].asText().isBlank())
        assertFalse(body.toString().contains("eyJ"), "a token in the session answer")
        assertFalse(body.toString().contains("refresh-1"))
    }

    @Test
    fun `nobody signed in is said so, and asking starts no session`() {
        val result = webTestClient.get().uri("/auth/session").exchange().expectStatus().isOk.expectBody().returnResult()

        assertFalse(json.readTree(result.responseBody)["authenticated"].asBoolean())
        assertNull(result.responseCookies.getFirst(COOKIE))
        assertEquals("no-store", result.responseHeaders.cacheControl)
    }

    @Test
    fun `a write by cookie needs the session's CSRF token, a write by bearer token does not`() {
        val cookie = signIn()
        val csrf = session(cookie)["csrfToken"].asText()
        val path = "/api/v1/documents/6f1c0d0e-0000-4000-8000-000000000001"

        val refused = webTestClient.delete().uri(path).cookie(COOKIE, cookie).exchange().expectStatus().isForbidden
        GatewayTestInfra.assertEnvelopeRequestIdMatchesHeader(refused, "CSRF_TOKEN_INVALID")
        webTestClient.delete().uri(path).cookie(COOKIE, cookie).header("X-CSRF-Token", "guessed")
            .exchange().expectStatus().isForbidden
        wireMock.verify(0, deleteRequestedFor(urlPathEqualTo(DOCUMENT)))

        webTestClient.delete().uri(path).cookie(COOKIE, cookie).header("X-CSRF-Token", csrf)
            .exchange().expectStatus().isAccepted
        webTestClient.delete().uri(path).headers { it.setBearerAuth(GatewayTestInfra.token(issuedAt = clock.instant())) }
            .exchange().expectStatus().isAccepted
        wireMock.verify(2, deleteRequestedFor(urlPathEqualTo(DOCUMENT)))
    }

    @Test
    fun `another session's CSRF token is refused`() {
        val cookie = signIn()
        val otherCsrf = session(signIn())["csrfToken"].asText()

        webTestClient.delete().uri("/api/v1/documents/6f1c0d0e-0000-4000-8000-000000000001")
            .cookie(COOKIE, cookie).header("X-CSRF-Token", otherCsrf)
            .exchange().expectStatus().isForbidden
    }

    @Test
    fun `sign-out ends the session, deletes the cookie and names the IdP's end-session address without any token`() {
        val cookie = signIn()
        val csrf = session(cookie)["csrfToken"].asText()

        webTestClient.post().uri("/auth/logout").cookie(COOKIE, cookie).exchange().expectStatus().isForbidden

        val answer = webTestClient.post().uri("/auth/logout").cookie(COOKIE, cookie).header("X-CSRF-Token", csrf)
            .exchange().expectStatus().isOk.expectBody().returnResult()
        val deleted = answer.responseCookies.getFirst(COOKIE)!!
        assertEquals("", deleted.value)
        assertEquals(Duration.ZERO, deleted.maxAge)
        val body = json.readTree(answer.responseBody)
        assertFalse(body.toString().contains("eyJ"), "a token in the sign-out answer")
        val logoutUrl = body["logoutUrl"].asText()
        assertTrue(logoutUrl.startsWith("http://idp.test/oidc/v1/end_session?"), logoutUrl)
        val query = queryOf(logoutUrl)
        assertEquals(setOf("client_id", "post_logout_redirect_uri"), query.keys)
        assertEquals("http://ui.test/", query["post_logout_redirect_uri"])
        assertEquals(SESSION_CLIENT_ID, query["client_id"])

        listDocuments(cookie).expectStatus().isUnauthorized
        assertFalse(session(cookie)["authenticated"].asBoolean())
    }

    @Test
    fun `sign-out without a session answers the UI's start page`() {
        webTestClient.post().uri("/auth/logout").exchange()
            .expectStatus().isOk
            .expectBody().jsonPath("$.logoutUrl").isEqualTo("http://ui.test/")
    }

    @Test
    fun `sign-out with the cookie of a session that is gone answers the UI's start page`() {
        webTestClient.post().uri("/auth/logout").cookie(COOKIE, "0b0e2c0a-0000-4000-8000-00000000dead").exchange()
            .expectStatus().isOk
            .expectBody().jsonPath("$.logoutUrl").isEqualTo("http://ui.test/")
    }

    @Test
    fun `a write with a cookie that names no signed-in session is 401, not a CSRF refusal`() {
        val path = "/api/v1/documents/6f1c0d0e-0000-4000-8000-000000000001"

        webTestClient.delete().uri(path).cookie(COOKIE, "0b0e2c0a-0000-4000-8000-00000000dead")
            .exchange().expectStatus().isUnauthorized
        // A sign-in that was started and not finished: a session, but nobody signed in.
        webTestClient.delete().uri(path).cookie(COOKIE, startSignIn().cookie.value)
            .exchange().expectStatus().isUnauthorized
        wireMock.verify(0, deleteRequestedFor(urlPathEqualTo(DOCUMENT)))
    }

    @Test
    fun `Spring's own sign-out address is not served`() {
        val cookie = signIn()
        val csrf = session(cookie)["csrfToken"].asText()

        webTestClient.post().uri("/logout").exchange().expectStatus().isUnauthorized
        webTestClient.post().uri("/logout").cookie(COOKIE, cookie).header("X-CSRF-Token", csrf)
            .exchange().expectStatus().isNotFound
        listDocuments(cookie).expectStatus().isOk
    }

    // ---- what any site can make a browser do --------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["/a b", "/%zz", "/x\"y", "/a{b}"])
    fun `a return target the redirect cannot carry ends at the start page, signed in under a new id only`(target: String) {
        val started = startSignIn(target)
        stubToken("authorization_code", body = tokenResponse("refresh-1", started.nonce))

        val back = comeBack(started).expectStatus().isFound.expectBody().returnResult()

        assertEquals("http://ui.test/", back.responseHeaders.location.toString())
        val signedIn = back.responseCookies.getFirst(COOKIE)!!.value
        assertNotEquals(started.cookie.value, signedIn)
        listDocuments(signedIn).expectStatus().isOk
        listDocuments(started.cookie.value).expectStatus().isUnauthorized
        assertFalse(session(started.cookie.value)["authenticated"].asBoolean())
    }

    @Test
    fun `a callback nobody asked for does not sign a signed-in user out`() {
        val cookie = signIn()

        webTestClient.get().uri("/login/oauth2/code/zitadel?code=x&state=y").cookie(COOKIE, cookie).exchange()
            .expectStatus().isFound
            .expectHeader().location("http://ui.test/?signin=failed")

        listDocuments(cookie).expectStatus().isOk
    }

    @Test
    fun `starting a sign-in again does not shorten a signed-in session`() {
        val cookie = signIn()

        webTestClient.get().uri("/oauth2/authorization/zitadel").cookie(COOKIE, cookie).exchange().expectStatus().isFound

        val ttl = GatewayTestInfra.sessionStore.execInContainer(
            "redis-cli", "-a", GatewayTestInfra.SESSION_STORE_PASSWORD, "--no-auth-warning",
            "ttl", "docintel:gateway:session:sessions:$cookie",
        ).stdout.trim().toLong()
        // The eight hours of a signed-in session, not the ten minutes a sign-in may take.
        assertTrue(ttl > Duration.ofHours(7).seconds, "ttl=$ttl")
    }
}
