package com.docintel.document.messaging

import com.docintel.document.config.StreamProperties
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Instant

class EventEnvelopeTest {

    private val trace = "00-${"ab".repeat(16)}-${"cd".repeat(8)}-01"

    private fun entry(vararg fields: Pair<String, String>): MapRecord<String, String, String> =
        StreamRecords.newRecord().`in`("files.available").withId(RecordId.of("5-0")).ofMap(mapOf(*fields))

    @Test
    fun `an entry written before the envelope is version 1 with nothing else known`() {
        val envelope = EventEnvelope.of(entry("payload" to "{}"))

        assertTrue(envelope.supported)
        assertNull(envelope.id)
        assertNull(envelope.occurredAt)
        assertNull(envelope.traceparent)
    }

    @Test
    fun `the envelope written is the envelope read`() {
        val written = EventEnvelope(id = "e-1", occurredAt = Instant.parse("2026-01-02T03:04:05.678Z"), traceparent = trace)
        val fields = written.fields("""{"a":1}""")

        assertEquals("""{"a":1}""", fields["payload"])
        assertEquals("1", fields["v"])
        assertEquals(written, EventEnvelope.of(entry(*fields.toList().toTypedArray())))
    }

    @Test
    fun `a newer or unreadable version is not supported`() {
        assertFalse(EventEnvelope.of(entry("v" to "2", "payload" to "{}")).supported)
        assertFalse(EventEnvelope.of(entry("v" to "one", "payload" to "{}")).supported)
        assertTrue(EventEnvelope.of(entry("v" to "1", "payload" to "{}")).supported)
    }

    @Test
    fun `what cannot be used is dropped, not passed on`() {
        val envelope = EventEnvelope.of(
            entry("id" to "x".repeat(65), "occurredAt" to "yesterday", "traceparent" to "not-a-trace", "payload" to "{}")
        )

        assertNull(envelope.id, "longer than the inbox key")
        assertNull(envelope.occurredAt)
        assertNull(envelope.traceparent)
        assertEquals("5-0", StreamInbox.keyOf(entry("payload" to "{}"), envelope))
    }

    @Test
    fun `a started trace is well formed and new every time`() {
        val first = EventTrace.start()

        assertEquals(32, EventTrace.traceIdOf(first)?.length)
        assertNotEquals(first, EventTrace.start())
        assertNull(EventTrace.traceIdOf("00-${"0".repeat(32)}-${"cd".repeat(8)}-01"), "all zeros is not a trace id")
        assertNull(EventTrace.traceIdOf("00-${"ab".repeat(16)}-${"0".repeat(16)}-01"))
    }

    @Test
    fun `a trace holds for the block, shows in the log context, and gives way to what was there before`() {
        val inner = EventTrace.start()

        EventTrace.under(trace) {
            assertEquals(trace, EventTrace.current())
            assertEquals("ab".repeat(16), MDC.get("traceId"))
            EventTrace.under(inner) { assertEquals(inner, EventTrace.current()) }
            assertEquals(trace, EventTrace.current())
            EventTrace.under(null) { assertNull(EventTrace.current()) }
        }

        assertNull(EventTrace.current())
        assertNull(MDC.get("traceId"))
    }

    @Test
    fun `documents ready is trimmed to its bound in the publish, other streams are not trimmed`() {
        val ops: StreamOperations<String, String, String> = mockk()
        val template: StringRedisTemplate = mockk()
        every { template.opsForStream<String, String>() } returns ops
        val options = slot<XAddOptions>()
        every { ops.add(any<MapRecord<String, String, String>>(), capture(options)) } returns RecordId.of("1-0")
        every { ops.add(any<MapRecord<String, String, String>>()) } returns RecordId.of("2-0")
        val publisher = DocumentStreamPublisher(template, StreamProperties(documentsReadyMaxLength = 1234))
        val envelope = EventEnvelope(id = "e-1", occurredAt = Instant.EPOCH, traceparent = trace)

        assertEquals("1-0", publisher.publish(StreamTopics.DOCUMENTS_READY, "{}", envelope).value)
        assertEquals("2-0", publisher.publish("some.other", "{}", envelope).value)

        assertEquals(1234L, options.captured.maxlen)
        assertTrue(options.captured.isApproximateTrimming)
    }
}
