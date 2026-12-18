package com.docintel.document.messaging

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.config.StreamProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.stream.StreamListener
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Redelivery and dead-lettering against a real Redis: what a consumer received and never
 * acknowledged is delivered again once it has been idle long enough, and moved to the
 * dead-letter stream once it has been delivered too often.
 *
 * Every test works on its own stream. "Idle long enough" is produced by telling Redis the
 * entry's idle time (XCLAIM … IDLE … JUSTID, which changes neither owner nor delivery count),
 * never by waiting.
 */
class PendingEntryReclaimerIntegrationTest : BaseIntegrationTest() {

    @Autowired private lateinit var redis: StringRedisTemplate

    private val group = "document-service"
    private val crashed = "instance-that-died"
    private val now = Instant.parse("2026-12-16T10:00:00Z")
    private val properties = StreamProperties(
        consumerName = "instance-under-test",
        redeliverAfter = Duration.ofSeconds(60),
        maxDeliveries = 3,
        deadLetterMaxLength = 100,
    )

    private lateinit var stream: String
    private lateinit var meters: SimpleMeterRegistry
    private lateinit var reclaimer: PendingEntryReclaimer

    @BeforeEach
    fun newStream() {
        stream = "test.reclaim.${UUID.randomUUID()}"
        meters = SimpleMeterRegistry()
        val deadLetters = DeadLetters(redis, properties, meters, Clock.fixed(now, ZoneOffset.UTC))
        reclaimer = PendingEntryReclaimer(redis, deadLetters, properties)
        reclaimer.ensureGroup(stream, group)
    }

    @Test
    fun `an entry whose consumer died is delivered again and leaves the pending list once acknowledged`() {
        val id = publish("""{"n":1}""")
        deliverTo(crashed)
        idleFor(id, Duration.ofMinutes(5))
        val listener = Recording(acknowledge = true)

        val handled = reclaimer.reclaim(binding(listener))

        assertEquals(1, handled)
        assertEquals(listOf("""{"n":1}"""), listener.payloads)
        assertEquals(0, pendingCount())
    }

    @Test
    fun `an entry delivered a moment ago is left to the consumer that holds it`() {
        publish("""{"n":1}""")
        deliverTo(crashed)
        val listener = Recording(acknowledge = true)

        val handled = reclaimer.reclaim(binding(listener))

        assertEquals(0, handled)
        assertTrue(listener.payloads.isEmpty())
        assertEquals(crashed, pending().single().consumerName)
    }

    @Test
    fun `a redelivered entry belongs to this instance and its idle time starts again`() {
        val id = publish("""{"n":1}""")
        deliverTo(crashed)
        idleFor(id, Duration.ofMinutes(5))

        reclaimer.reclaim(binding(Recording(acknowledge = false)))

        val entry = pending().single()
        assertEquals("instance-under-test", entry.consumerName)
        assertEquals(2, entry.totalDeliveryCount)
        // A second instance looking now sees an entry that is not idle and leaves it alone.
        assertEquals(0, reclaimer.reclaim(binding(Recording(acknowledge = false))))
    }

    @Test
    fun `an entry that keeps failing is dead-lettered after the delivery limit and never delivered again`() {
        val id = publish("""{"n":"poison"}""")
        deliverTo(crashed) // delivery 1
        val listener = Recording(acknowledge = false)

        repeat(2) { // deliveries 2 and 3
            idleFor(id, Duration.ofMinutes(5))
            reclaimer.reclaim(binding(listener))
        }
        assertEquals(2, listener.payloads.size)
        assertEquals(0, deadLetterEntries().size)

        idleFor(id, Duration.ofMinutes(5))
        reclaimer.reclaim(binding(listener))

        assertEquals(2, listener.payloads.size, "the limit is three deliveries; there is no fourth")
        assertEquals(0, pendingCount())
        val dead = deadLetterEntries().single().value
        assertEquals("""{"n":"poison"}""", dead["payload"])
        assertEquals(stream, dead["stream"])
        assertEquals(group, dead["group"])
        assertEquals(id.value, dead["originalId"])
        assertEquals("3", dead["deliveries"])
        assertEquals("not processed after 3 deliveries", dead["reason"])
        assertEquals(now.toString(), dead["deadAt"])
        assertEquals(1.0, meters.counter("docintel.stream.dead_lettered", "stream", stream).count())

        idleFor(id, Duration.ofMinutes(5)) // nothing left to age: the entry is acknowledged
        assertEquals(0, reclaimer.reclaim(binding(listener)))
    }

    @Test
    fun `a listener that throws leaves its entry pending and does not stop the rest of the pass`() {
        val bad = publish("bad")
        val good = publish("good")
        deliverTo(crashed)
        idleFor(bad, Duration.ofMinutes(5))
        idleFor(good, Duration.ofMinutes(5))
        val ops = redis.opsForStream<String, String>()
        val seen = mutableListOf<String>()
        val listener = StreamListener<String, MapRecord<String, String, String>> { record ->
            seen += record.value.getValue("payload")
            if (record.value["payload"] == "bad") throw IllegalStateException("cannot process")
            ops.acknowledge(stream, group, record.id)
        }

        reclaimer.reclaim(StreamBinding("test", stream, group, listener))

        assertEquals(listOf("bad", "good"), seen)
        assertEquals(listOf(bad.value), pending().map { it.idAsString })
    }

    @Test
    fun `a stream that is not redelivered has its stale entries dropped without calling the listener`() {
        val id = publish("""{"stage":"Embedding"}""")
        publish("""{"stage":"Storing"}""")
        deliverTo(crashed)
        idleFor(id, Duration.ofMinutes(5)) // the second entry is still fresh
        val listener = Recording(acknowledge = true)

        val handled = reclaimer.reclaim(StreamBinding("progress", stream, group, listener, redeliver = false))

        assertEquals(1, handled)
        assertTrue(listener.payloads.isEmpty())
        assertEquals(1, pendingCount())
        assertEquals(0, redis.opsForStream<String, String>().size(DeadLetters.topicFor(stream)))
    }

    @Test
    fun `of two instances that saw the same idle entry only the first claim gets it`() {
        val id = publish("""{"n":1}""")
        deliverTo(crashed)
        idleFor(id, Duration.ofMinutes(5))
        val ops = redis.opsForStream<String, String>()

        // Both read the pending list while the entry was idle; then both claim on that condition.
        val first = ops.claim(stream, group, "instance-a", properties.redeliverAfter, id)
        val second = ops.claim(stream, group, "instance-b", properties.redeliverAfter, id)

        assertEquals(1, first.size)
        assertTrue(second.isEmpty())
        assertEquals("instance-a", pending().single().consumerName)
    }

    @Test
    fun `a pending entry whose stream entry was deleted is forgotten, not delivered`() {
        val id = publish("""{"n":1}""")
        deliverTo(crashed)
        idleFor(id, Duration.ofMinutes(5))
        redis.opsForStream<String, String>().delete(stream, id)
        val listener = Recording(acknowledge = true)

        reclaimer.reclaim(binding(listener))

        // Redis drops the dangling pending entry on the claim; nothing is left to try again.
        assertTrue(listener.payloads.isEmpty())
        assertEquals(0, pendingCount())
        assertEquals(0, redis.opsForStream<String, String>().size(DeadLetters.topicFor(stream)))
    }

    @Test
    fun `a new consumer group starts at the end of its stream, and creating it again does not move it`() {
        val fresh = "test.reclaim.fresh.${UUID.randomUUID()}"
        val ops = redis.opsForStream<String, String>()
        fun add(payload: String) = ops.add(StreamRecords.newRecord().`in`(fresh).ofMap(mapOf("payload" to payload)))
        fun read() = ops.read(
            Consumer.from(group, "c1"), StreamReadOptions.empty().count(10),
            StreamOffset.create(fresh, ReadOffset.lastConsumed()),
        )!!.map { it.value["payload"] }
        add("history")

        reclaimer.ensureGroup(fresh, group)
        add("new")
        assertEquals(listOf("new"), read())

        add("newer")
        reclaimer.ensureGroup(fresh, group)
        assertEquals(listOf("newer"), read())
    }

    @Test
    fun `dead-lettering an unreadable entry keeps it for inspection and acknowledges it`() {
        val id = publish("{not json")
        val record = deliverTo("instance-under-test").single()
        val deadLetters = DeadLetters(redis, properties, meters, Clock.fixed(now, ZoneOffset.UTC))

        deadLetters.deadLetter(stream, group, record, "malformed payload: boom")

        assertEquals(0, pendingCount())
        val dead = deadLetterEntries().single().value
        assertEquals("{not json", dead["payload"])
        assertEquals(id.value, dead["originalId"])
        assertEquals("1", dead["deliveries"])
        assertEquals("malformed payload: boom", dead["reason"])
    }

    @Test
    fun `a dead letter keeps the event id and trace of its entry`() {
        val trace = "00-${"ab".repeat(16)}-${"cd".repeat(8)}-01"
        redis.opsForStream<String, String>().add(
            StreamRecords.newRecord().`in`(stream).ofMap(mapOf("v" to "9", "id" to "event-3", "traceparent" to trace, "payload" to "{}"))
        )
        val record = deliverTo("instance-under-test").single()
        val deadLetters = DeadLetters(redis, properties, meters, Clock.fixed(now, ZoneOffset.UTC))

        deadLetters.deadLetter(stream, group, record, "unsupported version: 9")

        val dead = deadLetterEntries().single().value
        assertEquals("event-3", dead["id"])
        assertEquals(trace, dead["traceparent"])
        assertEquals("{}", dead["payload"])
    }

    @Test
    fun `the dead-letter stream is trimmed to about its configured length`() {
        val deadLetters = DeadLetters(redis, properties, meters, Clock.fixed(now, ZoneOffset.UTC))
        repeat(350) { publish("p$it") }
        val records = redis.opsForStream<String, String>().read(
            Consumer.from(group, "instance-under-test"), StreamReadOptions.empty().count(1000),
            StreamOffset.create(stream, ReadOffset.lastConsumed()),
        )!!

        records.forEach { deadLetters.deadLetter(stream, group, it, "test") }

        // Approximate trimming removes whole internal nodes, so the bound is "about", not "exactly".
        val kept = redis.opsForStream<String, String>().size(DeadLetters.topicFor(stream))!!
        assertTrue(kept in 100..300, "kept $kept")
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private inner class Recording(private val acknowledge: Boolean) : StreamListener<String, MapRecord<String, String, String>> {
        val payloads = mutableListOf<String>()
        override fun onMessage(message: MapRecord<String, String, String>) {
            payloads += message.value.getValue("payload")
            if (acknowledge) redis.opsForStream<String, String>().acknowledge(stream, group, message.id)
        }
    }

    private fun binding(listener: StreamListener<String, MapRecord<String, String, String>>) =
        StreamBinding("test", stream, group, listener)

    private fun publish(payload: String): RecordId =
        redis.opsForStream<String, String>().add(StreamRecords.newRecord().`in`(stream).ofMap(mapOf("payload" to payload)))!!

    /** First delivery: the consumer reads everything new and acknowledges nothing. */
    private fun deliverTo(consumer: String): List<MapRecord<String, String, String>> =
        redis.opsForStream<String, String>().read(
            Consumer.from(group, consumer), StreamReadOptions.empty().count(100),
            StreamOffset.create(stream, ReadOffset.lastConsumed()),
        )!!

    /** Tell Redis the entry has been idle for [idle], keeping its owner and delivery count. */
    private fun idleFor(id: RecordId, idle: Duration) {
        val owner = pending().firstOrNull { it.id == id }?.consumerName ?: return
        redis.execute { connection ->
            connection.streamCommands().xClaimJustId(
                stream.toByteArray(Charsets.UTF_8), group, owner,
                XClaimOptions.minIdle(Duration.ZERO).ids(id).idle(idle),
            )
        }
    }

    private fun pending() =
        redis.opsForStream<String, String>().pending(stream, group, Range.unbounded<String>(), 100).toList()

    private fun pendingCount() = redis.opsForStream<String, String>().pending(stream, group)!!.totalPendingMessages

    private fun deadLetterEntries() =
        redis.opsForStream<String, String>().range(DeadLetters.topicFor(stream), Range.unbounded<String>())!!
}
