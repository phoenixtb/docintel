package com.docintel.document.sse

import com.docintel.document.config.StatusStreamProperties
import com.docintel.document.domain.AclSubject
import com.docintel.document.domain.Classification
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertFailsWith

/** A status connection is ended once it is as old as the identity it was opened with may be. */
class SseEmitterRegistryTest {

    private class MovableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    private val clock = MovableClock(Instant.parse("2026-01-01T00:00:00Z"))
    private val registry = SseEmitterRegistry(clock, StatusStreamProperties(maxAge = Duration.ofMinutes(15)))
    private val reader = AclSubject("tenant_user", Classification.INTERNAL, "u-1")

    @Test
    fun `the heartbeat ends a connection at its maximum age and leaves a younger one open`() {
        val old = registry.register("tenant-a", reader)
        clock.now += Duration.ofMinutes(10)
        val young = registry.register("tenant-a", reader)

        registry.sendHeartbeat()
        old.send("still open")

        clock.now += Duration.ofMinutes(5)
        registry.sendHeartbeat()

        assertFailsWith<IllegalStateException> { old.send("ended") }
        young.send("still open")
    }

    @Test
    fun `a maximum age below thirty seconds is refused at startup`() {
        assertFailsWith<IllegalArgumentException> { StatusStreamProperties(maxAge = Duration.ofSeconds(5)) }
    }
}
