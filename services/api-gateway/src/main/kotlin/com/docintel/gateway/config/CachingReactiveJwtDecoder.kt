package com.docintel.gateway.config

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import org.slf4j.LoggerFactory
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import reactor.core.publisher.Mono
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.Base64

/**
 * Skips the RSA verification for a token that [delegate] has already accepted.
 *
 * The web UI sends the same access token on every call for its whole lifetime, so verifying
 * it once is enough: the cache is keyed by the SHA-256 of the raw token, and only tokens the
 * delegate accepted (signature, timestamps, issuer, audience) are ever stored.
 *
 * A cached token is served only while its `exp` is after [clock]'s now. The delegate allows
 * 60 s of clock skew; the cache allows none, so an expired token always goes back to the
 * delegate and is refused there once the skew has passed.
 */
class CachingReactiveJwtDecoder(
    private val delegate: ReactiveJwtDecoder,
    private val clock: Clock,
    maximumSize: Long = 10_000,
    expireAfterWrite: Duration = Duration.ofMinutes(5),
) : ReactiveJwtDecoder {

    private val log = LoggerFactory.getLogger(javaClass)

    private val cache: Cache<String, Jwt> = Caffeine.newBuilder()
        .maximumSize(maximumSize)
        .expireAfterWrite(expireAfterWrite)
        .build()

    override fun decode(token: String): Mono<Jwt> {
        val key = token.sha256()
        val cached = cache.getIfPresent(key)
        if (cached != null && cached.expiresAt?.isAfter(clock.instant()) == true) {
            log.trace("JWT cache hit")
            return Mono.just(cached)
        }
        return delegate.decode(token).doOnNext { jwt -> cache.put(key, jwt) }
    }

    private fun String.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}
