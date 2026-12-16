package com.docintel.gateway.config

import com.docintel.gateway.support.MutableClock
import org.junit.jupiter.api.Test
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class CachingReactiveJwtDecoderTest {

    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = MutableClock(now)

    /** Stands in for the verifying decoder: counts its calls, accepts listed tokens only. */
    private class CountingDecoder(private val accepted: Map<String, Jwt>) : ReactiveJwtDecoder {
        var calls = 0
        override fun decode(token: String): Mono<Jwt> {
            calls++
            return accepted[token]?.let { Mono.just(it) } ?: Mono.error(BadJwtException("refused"))
        }
    }

    private fun jwt(expiresAt: Instant?): Jwt = Jwt.withTokenValue("t")
        .header("alg", "RS256")
        .subject("user-1")
        .issuedAt(now)
        .apply { if (expiresAt != null) expiresAt(expiresAt) }
        .build()

    @Test
    fun `verifies a token once and serves it from the cache afterwards`() {
        val verified = jwt(expiresAt = now.plus(Duration.ofMinutes(5)))
        val delegate = CountingDecoder(mapOf("token-a" to verified))
        val decoder = CachingReactiveJwtDecoder(delegate, clock)

        assertSame(verified, decoder.decode("token-a").block())
        assertSame(verified, decoder.decode("token-a").block())

        assertEquals(1, delegate.calls)
    }

    @Test
    fun `verifies a cached token again once the clock passes its expiry`() {
        val delegate = CountingDecoder(mapOf("token-a" to jwt(expiresAt = now.plus(Duration.ofMinutes(2)))))
        val decoder = CachingReactiveJwtDecoder(delegate, clock)
        decoder.decode("token-a").block()

        clock.advance(Duration.ofMinutes(2))
        decoder.decode("token-a").block()

        assertEquals(2, delegate.calls)
    }

    @Test
    fun `never caches a refused token`() {
        val delegate = CountingDecoder(emptyMap())
        val decoder = CachingReactiveJwtDecoder(delegate, clock)

        repeat(2) { assertFailsWith<BadJwtException> { decoder.decode("token-x").block() } }

        assertEquals(2, delegate.calls)
    }

    @Test
    fun `keys the cache by the whole token`() {
        val delegate = CountingDecoder(
            mapOf(
                "token-a" to jwt(expiresAt = now.plus(Duration.ofMinutes(5))),
                "token-b" to jwt(expiresAt = now.plus(Duration.ofMinutes(5))),
            )
        )
        val decoder = CachingReactiveJwtDecoder(delegate, clock)

        decoder.decode("token-a").block()
        decoder.decode("token-b").block()

        assertEquals(2, delegate.calls)
    }
}
