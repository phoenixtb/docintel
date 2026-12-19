package com.docintel.gateway.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration

/**
 * The browser session the gateway holds (`docintel.session.*`, ADR-0011): the gateway is the
 * OIDC client, the tokens stay in its session store, the browser gets a cookie.
 *
 * Every address is required and checked at startup: a blank one would start a gateway whose
 * sign-in fails at the first user.
 *
 * @property clientId the confidential client "DocIntel Web Session" at the IdP.
 * @property clientSecret its secret; never logged ([toString] leaves it out).
 * @property publicUrl the gateway as the browser reaches it; the IdP redirects back to
 *   `<publicUrl>/login/oauth2/code/zitadel`.
 * @property authorizationUri the IdP's authorization endpoint as the browser reaches it.
 * @property tokenUri the IdP's token endpoint as the gateway reaches it (internal network).
 * @property endSessionUri the IdP's end-session endpoint as the browser reaches it.
 * @property uiOrigin where the web UI is served; sign-in and sign-out return there and nowhere else.
 * @property cookieSecure `Secure` on the cookie; false only where the gateway is served over
 *   plain http (the local stack).
 * @property idleTimeout a session unused this long is gone.
 * @property loginTimeout how long a sign-in may take between leaving for the IdP and returning.
 * @property tokenEndpointTimeout bound on one call to the token endpoint or the IdP's key set.
 * @property store the Redis that holds the sessions; the gateway's own, not the shared one.
 */
@ConfigurationProperties("docintel.session")
data class SessionProperties(
    val clientId: String = "",
    val clientSecret: String = "",
    val publicUrl: String = "",
    val authorizationUri: String = "",
    val tokenUri: String = "",
    val endSessionUri: String = "",
    val uiOrigin: String = "",
    val cookieName: String = "DOCINTEL_SESSION",
    val cookieSecure: Boolean = true,
    val idleTimeout: Duration = Duration.ofHours(8),
    val loginTimeout: Duration = Duration.ofMinutes(10),
    val tokenEndpointTimeout: Duration = Duration.ofSeconds(5),
    val store: Store = Store(),
) {
    init {
        require(clientId.isNotBlank()) { "docintel.session.client-id must be set (SESSION_CLIENT_ID)" }
        require(clientSecret.isNotBlank()) { "docintel.session.client-secret must be set (SESSION_CLIENT_SECRET)" }
        requireHttpUrl("public-url", publicUrl)
        requireHttpUrl("authorization-uri", authorizationUri)
        requireHttpUrl("token-uri", tokenUri)
        requireHttpUrl("end-session-uri", endSessionUri)
        requireHttpUrl("ui-origin", uiOrigin)
        require(URI(uiOrigin).let { it.path.isNullOrEmpty() && it.query == null && it.fragment == null }) {
            "docintel.session.ui-origin must be an origin (scheme://host[:port]), without a path"
        }
        require(Regex("^[A-Za-z0-9_-]{1,64}$").matches(cookieName)) { "docintel.session.cookie-name is not a cookie name" }
        require(idleTimeout >= Duration.ofMinutes(1)) { "docintel.session.idle-timeout must be at least 1 min" }
        require(loginTimeout >= Duration.ofMinutes(1)) { "docintel.session.login-timeout must be at least 1 min" }
        require(!tokenEndpointTimeout.isNegative && !tokenEndpointTimeout.isZero) {
            "docintel.session.token-endpoint-timeout must be positive"
        }
    }

    /**
     * @property password of the session store; never logged ([toString] leaves it out).
     * @property commandTimeout bound on one command to the store.
     */
    data class Store(
        val host: String = "",
        val port: Int = 6379,
        val password: String = "",
        val commandTimeout: Duration = Duration.ofSeconds(2),
    ) {
        init {
            require(host.isNotBlank()) { "docintel.session.store.host must be set (SESSION_REDIS_HOST)" }
            require(port in 1..65535) { "docintel.session.store.port is not a port" }
            require(password.isNotBlank()) { "docintel.session.store.password must be set (SESSION_REDIS_PASSWORD)" }
            require(!commandTimeout.isNegative && !commandTimeout.isZero) {
                "docintel.session.store.command-timeout must be positive"
            }
        }

        override fun toString(): String = "Store(host=$host, port=$port)"
    }

    val redirectUri: String get() = "${publicUrl.trimEnd('/')}/login/oauth2/code/$REGISTRATION_ID"

    override fun toString(): String = "SessionProperties(clientId=$clientId, publicUrl=$publicUrl, uiOrigin=$uiOrigin, store=$store)"

    companion object {
        /** The one client registration; part of the callback path registered at the IdP. */
        const val REGISTRATION_ID = "zitadel"

        private fun requireHttpUrl(name: String, value: String) {
            val uri = runCatching { URI(value) }.getOrNull()
            require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
                "docintel.session.$name must be an http(s) URL"
            }
        }
    }
}
