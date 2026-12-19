package com.docintel.gateway.config

import com.docintel.gateway.error.writeErrorEnvelope
import com.docintel.gateway.session.IdentityProviderUnavailableException
import com.docintel.gateway.session.SessionAccessTokens
import com.docintel.gateway.session.SessionTokenStore
import com.docintel.gateway.session.SignInFailed
import com.docintel.gateway.session.SignInRequests
import com.docintel.gateway.session.SignedIn
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.context.WebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.ServerAuthenticationEntryPoint
import org.springframework.security.web.server.authentication.ServerAuthenticationEntryPointFailureHandler
import org.springframework.security.web.server.authentication.ServerAuthenticationFailureHandler
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.CorsConfigurationSource
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource

/**
 * The gateway's single security chain, the same in every profile:
 * - application port: every request needs a valid access token (JWT) except the gateway's own
 *   `/health`, its OpenAPI document and the session endpoints; the token comes in the
 *   `Authorization` header or from the browser session the request's cookie names
 *   ([SessionAccessTokens], ADR-0011); actuator is not served there;
 * - management port (`management.server.port`, not published by compose): actuator endpoints
 *   are open, anything else is denied.
 *
 * Both 401 paths, no token (exception handling) and a token the decoder refuses (resource
 * server), answer with the gateway's error envelope; so does the 503 when the IdP's keys are
 * unavailable.
 */
@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    @Bean
    fun securityWebFilterChain(
        http: ServerHttpSecurity,
        corsSource: CorsConfigurationSource,
        jwtDecoder: ReactiveJwtDecoder,
        registrations: ReactiveClientRegistrationRepository,
        authorizedClients: ServerOAuth2AuthorizedClientRepository,
        sessionTokens: SessionAccessTokens,
        session: SessionProperties,
        csrfTokens: ServerCsrfTokenRepository,
    ): SecurityWebFilterChain {
        val unauthorized = ServerAuthenticationEntryPoint { exchange, _ ->
            writeErrorEnvelope(
                exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing or invalid access token."
            )
        }
        return http
            // Nothing about a request's authentication is kept between requests: each one is
            // authenticated from its token, whether that came in a header or from the session.
            .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
            .requestCache { it.requestCache(NoOpServerRequestCache.getInstance()) }
            // A browser sends the session cookie by itself, so a request that changes
            // something and is authenticated by it must also carry the token only the UI
            // can read (GET /auth/session). A request with a bearer token is not such a request.
            .csrf { csrf ->
                csrf
                    .csrfTokenRepository(csrfTokens)
                    // The header carries the token as issued: the UI gets it from JSON, not from
                    // a page the BREACH masking of the default handler is meant for.
                    .csrfTokenRequestHandler(ServerCsrfTokenRequestAttributeHandler())
                    // Only a signed-in session can authenticate a request, so only then is
                    // there something to protect; a cookie naming no such session is a 401.
                    .requireCsrfProtectionMatcher { exchange ->
                        if (exchange.request.method in SAFE_METHODS || !sessionTokens.namesSession(exchange)) {
                            ServerWebExchangeMatcher.MatchResult.notMatch()
                        } else {
                            exchange.session.flatMap {
                                if (SessionTokenStore.isSignedIn(it)) {
                                    ServerWebExchangeMatcher.MatchResult.match()
                                } else {
                                    ServerWebExchangeMatcher.MatchResult.notMatch()
                                }
                            }
                        }
                    }
                    .accessDeniedHandler { exchange, _ ->
                        writeErrorEnvelope(
                            exchange, HttpStatus.FORBIDDEN, "CSRF_TOKEN_INVALID",
                            "The request needs the session's CSRF token in $CSRF_HEADER.",
                        )
                    }
            }
            .cors { it.configurationSource(corsSource) }
            // Sign-out is POST /auth/logout (SessionController); Spring's own /logout would
            // answer and end nothing, since no security context is kept.
            .logout { it.disable() }
            // Sign-in for the browser session (ADR-0011). It leaves the tokens in the session
            // and no security context: the session's requests are then authenticated like any
            // other, by SessionAccessTokens and the resource server below.
            .oauth2Login { login ->
                login
                    .clientRegistrationRepository(registrations)
                    .authorizedClientRepository(authorizedClients)
                    .authorizationRequestResolver(SignInRequests(registrations, session))
                    .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                    .authenticationSuccessHandler(SignedIn(session, csrfTokens))
                    .authenticationFailureHandler(SignInFailed(session))
            }
            .exceptionHandling { handling ->
                handling
                    .authenticationEntryPoint(unauthorized)
                    .accessDeniedHandler { exchange, _ ->
                        writeErrorEnvelope(
                            exchange, HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied."
                        )
                    }
            }
            .oauth2ResourceServer { oauth2 ->
                oauth2
                    .authenticationEntryPoint(unauthorized)
                    .authenticationFailureHandler(tokenFailureHandler(unauthorized))
                    .bearerTokenConverter(sessionTokens)
                    .jwt { it.jwtDecoder(jwtDecoder) }
            }
            .authorizeExchange { auth ->
                auth
                    .matchers(AndServerWebExchangeMatcher(MANAGEMENT_SERVER, ACTUATOR_PATHS)).permitAll()
                    .matchers(MANAGEMENT_SERVER).denyAll()
                    .pathMatchers("/health", "/openapi.json").permitAll()
                    // Answer for themselves whether anyone is signed in.
                    .pathMatchers(HttpMethod.GET, "/auth/session").permitAll()
                    .pathMatchers(HttpMethod.POST, "/auth/logout").permitAll()
                    .anyExchange().authenticated()
            }
            .build()
    }

    /**
     * A refused token answers 401 through [unauthorized]. When the IdP's keys could not be
     * fetched ([KeySetUnavailableException]), or a session's token was due for renewal and the
     * IdP could not be reached ([IdentityProviderUnavailableException]), the token was never
     * checked, so the client is not at fault: 503 `SERVICE_UNAVAILABLE`. Anything else keeps Spring Security's default (an
     * unexpected decoder error is rethrown, Boot's 500).
     */
    private fun tokenFailureHandler(unauthorized: ServerAuthenticationEntryPoint): ServerAuthenticationFailureHandler {
        val default = ServerAuthenticationEntryPointFailureHandler(unauthorized)
        return ServerAuthenticationFailureHandler { webFilterExchange, exception ->
            val idpUnavailable = generateSequence<Throwable>(exception) { it.cause?.takeIf { cause -> cause !== it } }
                .take(10)
                .any { it is KeySetUnavailableException || it is IdentityProviderUnavailableException }
            if (idpUnavailable) {
                log.error("Token not checked: the identity provider is unavailable", exception)
                writeErrorEnvelope(
                    webFilterExchange.exchange,
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "SERVICE_UNAVAILABLE",
                    "The identity provider is unavailable.",
                )
            } else {
                default.onAuthenticationFailure(webFilterExchange, exception)
            }
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(SecurityConfig::class.java)

        val ACTUATOR_PATHS = PathPatternParserServerWebExchangeMatcher("/actuator/**")

        const val CSRF_HEADER = SessionConfig.CSRF_HEADER
        val SAFE_METHODS = setOf(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE)

        /**
         * A request that arrived on the management port. In WebFlux the management server's
         * handler also sees the parent context's handler mappings and this filter chain, so
         * without this rule it would proxy API routes too.
         */
        val MANAGEMENT_SERVER = ServerWebExchangeMatcher { exchange ->
            val context = exchange.applicationContext
            if (context != null && WebServerApplicationContext.hasServerNamespace(context, "management")) {
                ServerWebExchangeMatcher.MatchResult.match()
            } else {
                ServerWebExchangeMatcher.MatchResult.notMatch()
            }
        }
    }

    @Bean
    fun corsConfigurationSource(
        @Value("\${docintel.cors.allowed-origins:http://localhost:3001}") allowedOriginsRaw: String
    ): CorsConfigurationSource {
        val origins = allowedOriginsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val configuration = CorsConfiguration().apply {
            allowedOrigins = origins
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            // "*" with credentials: Spring echoes the requested headers, X-CSRF-Token among them.
            allowedHeaders = listOf("*")
            exposedHeaders = listOf(
                "X-Tenant-Id", "X-Request-Id",
                "X-RateLimit-Limit", "X-RateLimit-Remaining", "Retry-After"
            )
            allowCredentials = true
            maxAge = 3600L
        }
        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration("/**", configuration)
        }
    }
}
