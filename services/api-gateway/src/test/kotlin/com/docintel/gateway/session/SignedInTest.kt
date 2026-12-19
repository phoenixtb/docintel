package com.docintel.gateway.session

import com.docintel.gateway.config.SessionProperties
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.web.server.WebFilterExchange
import org.springframework.security.web.server.csrf.CsrfToken
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository
import org.springframework.security.web.server.csrf.WebSessionServerCsrfTokenRepository
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The end of a sign-in: a new session id whatever happens, and no session if it cannot finish. */
class SignedInTest {

    private val properties = SessionProperties(
        clientId = "client-1", clientSecret = "secret-1", publicUrl = "http://gateway.test",
        authorizationUri = "http://idp.test/authorize", tokenUri = "http://idp.test/token",
        endSessionUri = "http://idp.test/end", uiOrigin = "http://ui.test",
        store = SessionProperties.Store(host = "store", password = "pw"),
    )

    private val user = TestingAuthenticationToken("user-1", "n/a")

    /** A browser back from the IdP: its session already holds the tokens. */
    private fun callback(): MockServerWebExchange =
        MockServerWebExchange.from(MockServerHttpRequest.get("/login/oauth2/code/zitadel")).also { exchange ->
            val session = exchange.session.block()!!
            session.attributes[SessionTokenStore.TOKENS] = hashMapOf("accessToken" to "at-1")
            session.attributes[SessionAttributes.RETURN_PATH] = "/documents"
            session.start()
        }

    private fun finish(exchange: ServerWebExchange, csrfTokens: ServerCsrfTokenRepository) =
        SignedIn(properties, csrfTokens).onAuthenticationSuccess(WebFilterExchange(exchange) { Mono.empty() }, user).block()

    @Test
    fun `gives the session a new id, its CSRF token and the way back to the page asked for`() {
        val exchange = callback()
        val before = exchange.session.block()!!.id

        finish(exchange, WebSessionServerCsrfTokenRepository())

        val session = exchange.session.block()!!
        assertNotEquals(before, session.id)
        assertEquals(properties.idleTimeout, session.maxIdleTime)
        assertTrue(session.attributes.containsKey(SessionTokenStore.TOKENS))
        assertEquals("http://ui.test/documents", exchange.response.headers.location.toString())
    }

    @Test
    fun `ends the session when the sign-in cannot be finished`() {
        val exchange = callback()
        val failing = object : ServerCsrfTokenRepository by WebSessionServerCsrfTokenRepository() {
            override fun saveToken(exchange: ServerWebExchange, token: CsrfToken?): Mono<Void> =
                Mono.error(IllegalStateException("the store did not answer"))
        }

        finish(exchange, failing)

        val session = exchange.session.block()!!
        assertTrue(session.isExpired)
        assertFalse(session.attributes.containsKey(SessionTokenStore.TOKENS))
        assertEquals("http://ui.test/?signin=failed", exchange.response.headers.location.toString())
    }
}
