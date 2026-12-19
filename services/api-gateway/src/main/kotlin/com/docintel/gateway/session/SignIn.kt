package com.docintel.gateway.session

import com.docintel.gateway.config.SessionProperties
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.security.core.AuthenticationException
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers
import org.springframework.security.oauth2.client.web.server.DefaultServerOAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import org.springframework.security.web.server.WebFilterExchange
import org.springframework.security.web.server.authentication.ServerAuthenticationFailureHandler
import org.springframework.security.web.server.authentication.ServerAuthenticationSuccessHandler
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI

/** Names of what a browser session holds besides its tokens. */
object SessionAttributes {
    /** Where in the UI the user was going when sign-in started. */
    const val RETURN_PATH = "docintel.session.returnPath"
}

/**
 * A place in the web UI to send the user back to: a path on the UI's own origin and nothing
 * else. Whatever does not look like one becomes `/`, so the sign-in endpoints cannot be used
 * to redirect a user to another site.
 *
 * The value arrives URL-decoded and is later written into a `Location` header as it is, so
 * only characters that are valid there unencoded are accepted (no space, quote, brace, or
 * `%` that does not start an escape): a path of the UI that needs others is sent encoded.
 */
object ReturnPath {
    const val DEFAULT = "/"
    private const val MAX_LENGTH = 512

    fun of(requested: String?): String {
        if (requested == null || requested.length > MAX_LENGTH) return DEFAULT
        // One leading slash only: `//host` and `/\host` are other sites to a browser.
        if (!requested.startsWith("/") || requested.startsWith("//") || requested.startsWith("/\\")) return DEFAULT
        if (!ALLOWED.matches(requested)) return DEFAULT
        // The last word is the parser the redirect uses: a path, with no scheme or host.
        val uri = runCatching { URI(requested) }.getOrNull() ?: return DEFAULT
        if (uri.scheme != null || uri.rawAuthority != null) return DEFAULT
        return requested
    }

    private val ALLOWED = Regex("""^(?:[A-Za-z0-9/_.~!$&'()*+,;=:@?#-]|%[0-9A-Fa-f]{2})*$""")
}

/**
 * Starts a sign-in (`GET /oauth2/authorization/zitadel?return=/path`): the standard
 * authorization request, with PKCE although the client has a secret, and the return path
 * remembered in the session. Until the user is back the session lives only as long as a
 * sign-in may take, so an abandoned or scripted start leaves nothing behind for hours.
 */
class SignInRequests(
    registrations: ReactiveClientRegistrationRepository,
    private val properties: SessionProperties,
) : ServerOAuth2AuthorizationRequestResolver {

    private val delegate = DefaultServerOAuth2AuthorizationRequestResolver(registrations).apply {
        setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce())
    }

    override fun resolve(exchange: ServerWebExchange): Mono<OAuth2AuthorizationRequest> =
        delegate.resolve(exchange).flatMap { remember(exchange, it) }

    override fun resolve(exchange: ServerWebExchange, clientRegistrationId: String): Mono<OAuth2AuthorizationRequest> =
        delegate.resolve(exchange, clientRegistrationId).flatMap { remember(exchange, it) }

    private fun remember(exchange: ServerWebExchange, request: OAuth2AuthorizationRequest): Mono<OAuth2AuthorizationRequest> =
        exchange.session.map { session ->
            session.attributes[SessionAttributes.RETURN_PATH] =
                ReturnPath.of(exchange.request.queryParams.getFirst("return"))
            // A session that is signed in keeps its lifetime: anyone can make a browser open
            // this address, and that must not cut a user's session short.
            if (!SessionTokenStore.isSignedIn(session)) session.maxIdleTime = properties.loginTimeout
            request
        }
}

/**
 * The user is back from the IdP and the tokens are in the session. The session gets a new id
 * (the one from before sign-in is not the one that is signed in), its full lifetime and its
 * CSRF token, and the browser goes to the UI.
 *
 * The id changes first, before anything that can fail, and a failure after it ends the
 * session: whatever happens here, the id from before sign-in never names a signed-in session.
 *
 * The CSRF token is made here, not when the UI first asks for it: storing one gives the
 * session a new id, and at that point the UI's other requests would still carry the old one.
 */
class SignedIn(
    private val properties: SessionProperties,
    private val csrfTokens: ServerCsrfTokenRepository,
) : ServerAuthenticationSuccessHandler {

    override fun onAuthenticationSuccess(exchange: WebFilterExchange, authentication: Authentication): Mono<Void> =
        exchange.exchange.session.flatMap { session ->
            session.changeSessionId()
                .then(
                    Mono.defer {
                        val path = ReturnPath.of(session.attributes.remove(SessionAttributes.RETURN_PATH) as? String)
                        session.maxIdleTime = properties.idleTimeout
                        csrfTokens.generateToken(exchange.exchange)
                            .flatMap { csrfTokens.saveToken(exchange.exchange, it) }
                            .then(Mono.defer { redirect(exchange.exchange, properties.uiOrigin + path) })
                    }
                )
                .onErrorResume { failure ->
                    log.error("Sign-in could not be completed; the session is ended", failure)
                    session.invalidate()
                        .then(Mono.defer { redirect(exchange.exchange, "${properties.uiOrigin}/?signin=failed") })
                }
        }

    private val log = LoggerFactory.getLogger(javaClass)
}

/** Sign-in did not complete: back to the UI, which says so. The reason stays in the log. */
class SignInFailed(private val properties: SessionProperties) : ServerAuthenticationFailureHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun onAuthenticationFailure(exchange: WebFilterExchange, exception: AuthenticationException): Mono<Void> {
        val error = (exception as? OAuth2AuthenticationException)?.error
        val code = error?.errorCode ?: exception.javaClass.simpleName
        // The description names the check that failed (which claim, which key); it never
        // carries a token, a code or the client secret.
        log.warn("Sign-in failed: {} ({})", code, error?.description ?: "no description")
        return exchange.exchange.session
            // A session that is already signed in is left alone: the callback address can be
            // opened by any site, and that must not sign a user out.
            .flatMap { if (SessionTokenStore.isSignedIn(it)) Mono.empty() else it.invalidate() }
            .then(Mono.defer { redirect(exchange.exchange, "${properties.uiOrigin}/?signin=failed") })
    }
}

private fun redirect(exchange: ServerWebExchange, location: String): Mono<Void> {
    exchange.response.statusCode = HttpStatus.FOUND
    exchange.response.headers.location = URI.create(location)
    exchange.response.headers.cacheControl = "no-store"
    return exchange.response.setComplete()
}
