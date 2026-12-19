package com.docintel.gateway.controller

import com.docintel.gateway.config.SessionProperties
import com.docintel.gateway.filter.CoarseRole
import com.docintel.gateway.session.SessionAccessTokens
import com.docintel.gateway.session.SessionTokenStore
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.server.csrf.CsrfToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono

/**
 * What the web UI asks the gateway about its session (docs/contracts/browser-session.md).
 * The UI never sees a token: it learns who is signed in, and gets the CSRF token it must send
 * back on requests that change something.
 */
@RestController
class SessionController(
    private val properties: SessionProperties,
    private val tokens: SessionAccessTokens,
) {

    /**
     * Who is signed in. `authenticated: false` when nobody is; an invalid token is a 401 like
     * anywhere else. The user is read from the validated access token, as the identity the
     * backends are sent is.
     */
    @GetMapping("/auth/session")
    fun session(exchange: ServerWebExchange): Mono<ResponseEntity<Map<String, Any?>>> =
        ReactiveSecurityContextHolder.getContext()
            .flatMap { Mono.justOrEmpty((it.authentication as? JwtAuthenticationToken)?.token) }
            .flatMap { jwt -> csrfToken(exchange).map { signedIn(jwt, it) }.defaultIfEmpty(signedIn(jwt, null)) }
            .defaultIfEmpty(mapOf("authenticated" to false))
            .map { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }

    /** Only a session needs a CSRF token; asking for one creates nothing for other callers. */
    private fun csrfToken(exchange: ServerWebExchange): Mono<String> {
        if (!tokens.namesSession(exchange)) return Mono.empty()
        return exchange.getAttribute<Mono<CsrfToken>>(CsrfToken::class.java.name)?.map { it.token } ?: Mono.empty()
    }

    private fun signedIn(jwt: Jwt, csrfToken: String?): Map<String, Any?> = mapOf(
        "authenticated" to true,
        "user" to mapOf(
            "id" to jwt.subject,
            "email" to (jwt.getClaimAsString("email") ?: ""),
            "name" to (jwt.getClaimAsString("name") ?: jwt.getClaimAsString("preferred_username") ?: ""),
            "tenantId" to jwt.getClaimAsString("tenant_id"),
            "role" to CoarseRole.fromClaim(jwt.claims["role"]).headerValue,
        ),
        "csrfToken" to csrfToken,
    )

    /**
     * Ends the session here and tells the UI where to send the browser to end it at the IdP
     * too. Without a signed-in session there is nothing to end at the IdP and the answer is
     * the UI's start page.
     *
     * The address names the client, not the id token: the IdP ends the session its own cookie
     * names, and an id token in the answer would be a token handed to page script.
     */
    @PostMapping("/auth/logout")
    fun logout(exchange: ServerWebExchange): Mono<ResponseEntity<Map<String, String>>> {
        val home = "${properties.uiOrigin}/"
        val answer = { url: String ->
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapOf("logoutUrl" to url))
        }
        if (!tokens.namesSession(exchange)) return Mono.just(answer(home))
        return exchange.session.flatMap { session ->
            val url = if (!SessionTokenStore.isSignedIn(session)) home else UriComponentsBuilder.fromUriString(properties.endSessionUri)
                .queryParam("client_id", "{clientId}")
                .queryParam("post_logout_redirect_uri", "{home}")
                .encode()
                .buildAndExpand(properties.clientId, home)
                .toUriString()
            session.invalidate().thenReturn(answer(url))
        }
    }
}
