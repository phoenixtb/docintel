package com.docintel.gateway.session

import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.OAuth2RefreshToken
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebSession
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Keeps a session's tokens as attributes of that session: the token values and their times,
 * as strings, and nothing else.
 *
 * Spring's own session repository stores the whole `OAuth2AuthorizedClient`, which carries
 * the client registration and with it the client secret; every session would then hold a
 * copy of the secret. Here the registration is joined back in from configuration on load.
 *
 * Times are taken from the injected clock when a token is stored, so "is it due for renewal"
 * compares two readings of the same clock.
 */
class SessionTokenStore(
    private val registrations: ReactiveClientRegistrationRepository,
    private val clock: Clock,
) : ServerOAuth2AuthorizedClientRepository {

    override fun <T : OAuth2AuthorizedClient> loadAuthorizedClient(
        clientRegistrationId: String,
        principal: Authentication?,
        exchange: ServerWebExchange,
    ): Mono<T> = exchange.session.flatMap { session ->
        val stored = stored(session) ?: return@flatMap Mono.empty<T>()
        registrations.findByRegistrationId(clientRegistrationId).map { registration ->
            val access = OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER,
                stored.getValue(ACCESS_TOKEN),
                Instant.ofEpochMilli(stored.getValue(ISSUED_AT).toLong()),
                Instant.ofEpochMilli(stored.getValue(EXPIRES_AT).toLong()),
            )
            val refresh = stored[REFRESH_TOKEN]?.let { OAuth2RefreshToken(it, null) }
            @Suppress("UNCHECKED_CAST")
            OAuth2AuthorizedClient(registration, stored.getValue(PRINCIPAL), access, refresh) as T
        }
    }

    override fun saveAuthorizedClient(
        authorizedClient: OAuth2AuthorizedClient,
        principal: Authentication?,
        exchange: ServerWebExchange,
    ): Mono<Void> = exchange.session.doOnNext { session ->
        val access = authorizedClient.accessToken
        val lifetime = Duration.between(access.issuedAt ?: Instant.EPOCH, access.expiresAt ?: Instant.EPOCH)
            // An access token must end after it begins, or it cannot be read back.
            .coerceAtLeast(Duration.ofMillis(1))
        val now = clock.instant()
        val stored = HashMap<String, String>()
        stored[PRINCIPAL] = authorizedClient.principalName
        stored[ACCESS_TOKEN] = access.tokenValue
        stored[ISSUED_AT] = now.toEpochMilli().toString()
        stored[EXPIRES_AT] = now.plus(lifetime).toEpochMilli().toString()
        authorizedClient.refreshToken?.let { stored[REFRESH_TOKEN] = it.tokenValue }
        session.attributes[TOKENS] = stored
        exchange.attributes[STORED_IN_THIS_REQUEST] = true
    }.then()

    override fun removeAuthorizedClient(
        clientRegistrationId: String,
        principal: Authentication?,
        exchange: ServerWebExchange,
    ): Mono<Void> = exchange.session.doOnNext { it.attributes.remove(TOKENS) }.then()

    companion object {
        /** The session attribute; a session that has it is signed in. */
        const val TOKENS = "docintel.session.tokens"

        /** Exchange attribute: tokens were stored while this request was handled. */
        const val STORED_IN_THIS_REQUEST = "docintel.session.tokensStored"

        private const val PRINCIPAL = "principal"
        private const val ACCESS_TOKEN = "accessToken"
        private const val ISSUED_AT = "issuedAt"
        private const val EXPIRES_AT = "expiresAt"
        private const val REFRESH_TOKEN = "refreshToken"

        private val REQUIRED = setOf(PRINCIPAL, ACCESS_TOKEN, ISSUED_AT, EXPIRES_AT)

        fun isSignedIn(session: WebSession): Boolean = stored(session) != null

        /** The stored tokens, or null when there are none or they are not what this class wrote. */
        private fun stored(session: WebSession): Map<String, String>? {
            val raw = session.attributes[TOKENS] as? Map<*, *> ?: return null
            val entries = raw.entries.mapNotNull { (k, v) -> if (k is String && v is String) k to v else null }.toMap()
            if (!entries.keys.containsAll(REQUIRED)) return null
            val issuedAt = entries.getValue(ISSUED_AT).toLongOrNull()
            val expiresAt = entries.getValue(EXPIRES_AT).toLongOrNull()
            return entries.takeIf { issuedAt != null && expiresAt != null && expiresAt > issuedAt }
        }
    }
}
