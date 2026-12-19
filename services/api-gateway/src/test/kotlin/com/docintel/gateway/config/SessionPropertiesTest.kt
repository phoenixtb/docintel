package com.docintel.gateway.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** A session configuration that could not sign anyone in, or could leak, stops the gateway. */
class SessionPropertiesTest {

    private fun properties(
        clientId: String = "client-1",
        clientSecret: String = "secret-1",
        publicUrl: String = "https://api.example.com",
        authorizationUri: String = "https://id.example.com/oauth/v2/authorize",
        tokenUri: String = "http://zitadel-oidc/oauth/v2/token",
        endSessionUri: String = "https://id.example.com/oidc/v1/end_session",
        uiOrigin: String = "https://app.example.com",
        cookieName: String = "DOCINTEL_SESSION",
        store: SessionProperties.Store = store(),
    ) = SessionProperties(
        clientId = clientId, clientSecret = clientSecret, publicUrl = publicUrl,
        authorizationUri = authorizationUri, tokenUri = tokenUri, endSessionUri = endSessionUri,
        uiOrigin = uiOrigin, cookieName = cookieName, store = store,
    )

    private fun store(host: String = "gateway-redis", port: Int = 6379, password: String = "store-pw-1") =
        SessionProperties.Store(host = host, port = port, password = password)

    @Test
    fun `a complete configuration gives the callback address registered at the IdP and a secure cookie`() {
        val session = properties(publicUrl = "https://api.example.com/")

        assertEquals("https://api.example.com/login/oauth2/code/zitadel", session.redirectUri)
        assertEquals(true, session.cookieSecure)
    }

    @Test
    fun `the secret is not part of the printed form`() {
        assertFalse(properties(clientSecret = "s3cr3t-value").toString().contains("s3cr3t-value"))
    }

    @Test
    fun `the session store's password is not part of the printed form`() {
        assertFalse(properties(store = store(password = "st0re-value")).toString().contains("st0re-value"))
        assertFalse(store(password = "st0re-value").toString().contains("st0re-value"))
    }

    @Test
    fun `a session store without a host, a password or a real port is refused`() {
        assertFailsWith<IllegalArgumentException> { store(host = " ") }
        assertFailsWith<IllegalArgumentException> { store(password = "") }
        assertFailsWith<IllegalArgumentException> { store(port = 0) }
        // The default is no store at all: forgetting to configure one stops the gateway.
        assertFailsWith<IllegalArgumentException> { SessionProperties.Store() }
    }

    @Test
    fun `a missing client id or secret is refused`() {
        assertFailsWith<IllegalArgumentException> { properties(clientId = " ") }
        assertFailsWith<IllegalArgumentException> { properties(clientSecret = "") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "/oauth/v2/authorize", "ftp://id.example.com/x", "https://user:pw@id.example.com/x", "https://"])
    fun `an address that is not an http(s) URL is refused`(value: String) {
        assertFailsWith<IllegalArgumentException> { properties(authorizationUri = value) }
        assertFailsWith<IllegalArgumentException> { properties(tokenUri = value) }
        assertFailsWith<IllegalArgumentException> { properties(endSessionUri = value) }
        assertFailsWith<IllegalArgumentException> { properties(publicUrl = value) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["https://app.example.com/", "https://app.example.com/ui", "https://app.example.com?x=1", ""])
    fun `a UI origin with a path or query is refused`(value: String) {
        assertFailsWith<IllegalArgumentException> { properties(uiOrigin = value) }
    }

    @Test
    fun `a cookie name with separators is refused`() {
        assertFailsWith<IllegalArgumentException> { properties(cookieName = "a;b") }
    }
}
