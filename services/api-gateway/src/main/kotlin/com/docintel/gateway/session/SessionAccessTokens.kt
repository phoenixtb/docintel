package com.docintel.gateway.session

import com.docintel.gateway.config.SessionProperties
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.authority.AuthorityUtils
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebSession
import reactor.core.publisher.Mono
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the gateway finds a request's access token: the `Authorization` header, or else the
 * browser session the request's cookie names (ADR-0011).
 *
 * Both end in the same place, a bearer token handed to the resource server, so a token from a
 * session passes exactly the checks a token from a header passes and nothing downstream can
 * tell them apart. A request with an `Authorization` header never uses the session.
 *
 * A session's access token is renewed when due. Requests of one session that arrive together
 * share one renewal: the IdP rotates refresh tokens, and a second use of the old one would be
 * refused and end the session. The renewed tokens are written to the session store before
 * the renewal is released, so the next request of the session loads them; waiting for the
 * response of the request that renewed would leave the old refresh token in the store for as
 * long as its backend call takes.
 *
 * What remains: a request that loaded the session just before that write and asks for its
 * token just after the release renews with the old refresh token, as does a request on another
 * gateway instance. The IdP then refuses, the tokens are removed from that request's copy of
 * the session and with it from the store: the session is signed out and the user signs in again.
 */
class SessionAccessTokens(
    private val manager: ReactiveOAuth2AuthorizedClientManager,
    private val properties: SessionProperties,
) : ServerAuthenticationConverter {

    private val log = LoggerFactory.getLogger(javaClass)
    private val header = ServerBearerTokenAuthenticationConverter()
    private val inFlight = ConcurrentHashMap<String, Mono<String>>()

    override fun convert(exchange: ServerWebExchange): Mono<Authentication> =
        if (exchange.request.headers.containsKey(HttpHeaders.AUTHORIZATION)) {
            header.convert(exchange)
        } else {
            forSession(exchange).map { BearerTokenAuthenticationToken(it) }
        }

    /** True when the request is one a session could authenticate: its cookie and no header. */
    fun namesSession(exchange: ServerWebExchange): Boolean =
        !exchange.request.headers.containsKey(HttpHeaders.AUTHORIZATION) &&
            exchange.request.cookies.containsKey(properties.cookieName)

    /** The session's access token, renewed if due; empty when the request has no signed-in session. */
    fun forSession(exchange: ServerWebExchange): Mono<String> {
        // Without the cookie there is no session to look up, and none is created by asking.
        if (!namesSession(exchange)) return Mono.empty()
        return exchange.session.flatMap { session ->
            if (!session.isStarted) {
                Mono.empty()
            } else {
                val id = session.id
                inFlight.computeIfAbsent(id) {
                    authorize(exchange)
                        .flatMap { token -> storeIfRenewed(exchange, session).thenReturn(token) }
                        .doFinally { inFlight.remove(id) }
                        .cache()
                }
            }
        }
    }

    private fun storeIfRenewed(exchange: ServerWebExchange, session: WebSession): Mono<Void> =
        if (exchange.attributes.remove(SessionTokenStore.STORED_IN_THIS_REQUEST) != null) session.save() else Mono.empty()

    private fun authorize(exchange: ServerWebExchange): Mono<String> {
        val request = OAuth2AuthorizeRequest.withClientRegistrationId(SessionProperties.REGISTRATION_ID)
            .principal(SESSION_PRINCIPAL)
            .attribute(ServerWebExchange::class.java.name, exchange)
            .build()
        return manager.authorize(request)
            .map { it.accessToken.tokenValue }
            .onErrorResume({ it is OAuth2AuthorizationException && it.error.errorCode in REFUSED }) { refused ->
                // The IdP refused the refresh token (expired, revoked, already used): the
                // manager has removed the tokens, so this request and later ones are signed out.
                log.info(
                    "Session sign-in ended: token renewal refused ({})",
                    (refused as OAuth2AuthorizationException).error.errorCode,
                )
                Mono.empty()
            }
            // Anything else (no answer, an error status, an unreadable answer) says nothing
            // about the session, which is kept.
            .onErrorMap({ it !is AuthenticationException }) { IdentityProviderUnavailableException(it) }
    }

    private companion object {
        /** The answers that mean the refresh token is no longer good (RFC 6749 §5.2). */
        val REFUSED = setOf(OAuth2ErrorCodes.INVALID_GRANT, OAuth2ErrorCodes.INVALID_TOKEN)

        /**
         * The tokens are found by session, not by principal; the manager only needs one that
         * is not null.
         */
        val SESSION_PRINCIPAL: Authentication = AnonymousAuthenticationToken(
            "session", "session", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"),
        )
    }
}

/**
 * The session's access token is due for renewal and the IdP could not be reached, so the
 * request can be neither authenticated nor refused: 503, and the session is kept.
 */
class IdentityProviderUnavailableException(cause: Throwable) :
    AuthenticationException("The identity provider could not be reached to renew the session", cause)
