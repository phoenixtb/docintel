package com.docintel.gateway.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock a test sets and advances; replaces the gateway's `Clock` bean via [Config]. */
class MutableClock(private var now: Instant) : Clock() {

    fun set(instant: Instant) {
        now = instant
    }

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    @TestConfiguration
    class Config {
        @Bean
        @Primary
        fun mutableClock(): MutableClock = MutableClock(Instant.now())
    }
}
