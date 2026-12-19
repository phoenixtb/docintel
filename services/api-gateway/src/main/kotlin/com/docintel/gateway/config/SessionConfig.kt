package com.docintel.gateway.config

import com.docintel.gateway.session.SessionAccessTokens
import com.docintel.gateway.session.SessionTokenStore
import io.netty.channel.ChannelOption
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientProviderBuilder
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveAuthorizationCodeTokenResponseClient
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveRefreshTokenTokenResponseClient
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.InMemoryReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.web.DefaultReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator
import org.springframework.security.oauth2.client.oidc.authentication.ReactiveOidcIdTokenDecoderFactory
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.ClientAuthenticationMethod
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.converter.ClaimTypeConverter
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository
import org.springframework.security.web.server.csrf.WebSessionServerCsrfTokenRepository
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.server.session.CookieWebSessionIdResolver
import org.springframework.web.server.session.WebSessionIdResolver
import reactor.netty.http.client.HttpClient
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The parts of the browser session (ADR-0011): the gateway's registration as an OIDC client,
 * where a session's tokens are kept (the web session; its store is in [SessionStoreConfig]),
 * how they are renewed, and the cookie that names the session.
 */
@Configuration
@EnableConfigurationProperties(SessionProperties::class)
class SessionConfig {

    /**
     * Built by hand, not from `issuer-uri`: discovery would be fetched from the public issuer
     * URL, which the gateway cannot reach from inside the compose network. The issuer is set
     * so the id token's `iss` is checked; the keys are the ones access tokens are checked with.
     */
    @Bean
    fun clientRegistrationRepository(
        session: SessionProperties,
        jwt: JwtProperties,
    ): ReactiveClientRegistrationRepository = InMemoryReactiveClientRegistrationRepository(
        ClientRegistration.withRegistrationId(SessionProperties.REGISTRATION_ID)
            .clientId(session.clientId)
            .clientSecret(session.clientSecret)
            .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri(session.redirectUri)
            // offline_access: a refresh token, so the session outlives one access token.
            .scope("openid", "profile", "email", "offline_access")
            .authorizationUri(session.authorizationUri)
            .tokenUri(session.tokenUri)
            .jwkSetUri(jwt.jwkSetUri)
            .issuerUri(jwt.issuer)
            .userNameAttributeName("sub")
            .clientName("DocIntel")
            .build()
    )

    /** A session's tokens are attributes of that session and of nothing else. */
    @Bean
    fun authorizedClientRepository(
        registrations: ReactiveClientRegistrationRepository,
        clock: Clock,
    ): ServerOAuth2AuthorizedClientRepository = SessionTokenStore(registrations, clock)

    /**
     * Checks the id token at sign-in; picked up by `oauth2Login`. Spring's default checks the
     * same claims (times, issuer, subject, audience, authorized party) but fetches the keys with no timeout and reads the system clock; this one
     * fetches them through the bounded client and reads the injected clock.
     */
    @Bean
    fun idTokenDecoderFactory(
        session: SessionProperties,
        clock: Clock,
        addresses: BackendAddresses,
    ): ReactiveJwtDecoderFactory<ClientRegistration> {
        val keySetClient = tokenEndpointClient(session, addresses)
        val decoders = ConcurrentHashMap<String, ReactiveJwtDecoder>()
        return ReactiveJwtDecoderFactory { registration ->
            decoders.computeIfAbsent(registration.registrationId) {
                NimbusReactiveJwtDecoder.withJwkSetUri(registration.providerDetails.jwkSetUri)
                    .webClient(keySetClient)
                    .build()
                    .apply {
                        setJwtValidator(
                            DelegatingOAuth2TokenValidator(
                                JwtTimestampValidator().apply { setClock(clock) },
                                OidcIdTokenValidator(registration).apply { setClock(clock) },
                            )
                        )
                        setClaimSetConverter(
                            ClaimTypeConverter(ReactiveOidcIdTokenDecoderFactory.createDefaultClaimTypeConverters())
                        )
                    }
            }
        }
    }

    /** Calls to the IdP are outbound calls like any other: bounded. */
    private fun tokenEndpointClient(session: SessionProperties, addresses: BackendAddresses): WebClient =
        WebClient.builder().clientConnector(
            ReactorClientHttpConnector(
                addresses.bounded(HttpClient.create())
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT.toMillis().toInt())
                    .responseTimeout(session.tokenEndpointTimeout)
            )
        ).build()

    /** Exchanges the authorization code at sign-in; picked up by `oauth2Login`. */
    @Bean
    fun authorizationCodeTokenResponseClient(
        session: SessionProperties,
        addresses: BackendAddresses,
    ): ReactiveOAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> =
        WebClientReactiveAuthorizationCodeTokenResponseClient()
            .apply { setWebClient(tokenEndpointClient(session, addresses)) }

    /**
     * Returns a session's tokens, renewing the access token with the refresh token once it is
     * within [REFRESH_AHEAD] of expiry. A refresh the IdP refuses removes the tokens from the
     * session (the manager's default failure handler), which ends the sign-in.
     */
    @Bean
    fun authorizedClientManager(
        registrations: ReactiveClientRegistrationRepository,
        authorizedClients: ServerOAuth2AuthorizedClientRepository,
        session: SessionProperties,
        clock: Clock,
        addresses: BackendAddresses,
    ): ReactiveOAuth2AuthorizedClientManager {
        val refreshClient = WebClientReactiveRefreshTokenTokenResponseClient().apply {
            setWebClient(tokenEndpointClient(session, addresses))
        }
        val provider = ReactiveOAuth2AuthorizedClientProviderBuilder.builder()
            .refreshToken { it.accessTokenResponseClient(refreshClient).clock(clock).clockSkew(REFRESH_AHEAD) }
            .build()
        return DefaultReactiveOAuth2AuthorizedClientManager(registrations, authorizedClients).apply {
            setAuthorizedClientProvider(provider)
        }
    }

    /**
     * A session's CSRF token is one of its attributes; the UI reads it from `GET /auth/session`
     * and sends it back in [CSRF_HEADER].
     */
    @Bean
    fun csrfTokenRepository(): ServerCsrfTokenRepository =
        WebSessionServerCsrfTokenRepository().apply { setHeaderName(CSRF_HEADER) }

    @Bean
    fun sessionAccessTokens(manager: ReactiveOAuth2AuthorizedClientManager, session: SessionProperties) =
        SessionAccessTokens(manager, session)

    /**
     * The session cookie: unreadable by script, sent only to the gateway, and not on
     * cross-site subrequests. Lax, not Strict: the IdP's redirect back to the callback is a
     * cross-site navigation and must carry it.
     */
    @Bean
    fun webSessionIdResolver(session: SessionProperties): WebSessionIdResolver =
        CookieWebSessionIdResolver().apply {
            cookieName = session.cookieName
            addCookieInitializer { it.httpOnly(true).secure(session.cookieSecure).sameSite("Lax").path("/") }
        }

    companion object {
        const val CSRF_HEADER = "X-CSRF-Token"

        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)
        private val REFRESH_AHEAD: Duration = Duration.ofSeconds(30)
    }
}
