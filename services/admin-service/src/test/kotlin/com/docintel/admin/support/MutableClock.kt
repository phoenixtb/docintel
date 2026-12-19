package com.docintel.admin.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * A clock tests move by hand, so that waits (leases, backoff, the quiet period) need no sleep.
 * It starts at the real time, in whole milliseconds, and is the clock identity tokens are
 * verified against: a test that moves it signs its tokens at [instant] (TestIdentity.claims
 * `issuedAt`), not at the real time. Tests assert on differences from [instant], never on a
 * date.
 */
class MutableClock(private var now: Instant = realNow()) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    fun reset() {
        now = realNow()
    }

    private companion object {
        fun realNow(): Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)
    }
}

/** Import into a Spring test to make [MutableClock] the application's clock. */
@TestConfiguration
class MutableClockConfig {
    @Bean
    @Primary
    fun mutableClock(): MutableClock = MutableClock()
}
