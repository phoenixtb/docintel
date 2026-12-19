package com.docintel.document.messaging

import org.slf4j.MDC
import org.springframework.data.redis.connection.stream.MapRecord
import java.security.SecureRandom
import java.time.Instant

/**
 * What a stream entry says about its event besides the payload: stream fields `v`, `id`,
 * `occurredAt`, `traceparent` next to `payload` (docs/contracts/events.md). Fields, not a JSON
 * wrapper, so a consumer that reads only `payload` is unaffected by them.
 *
 * Read side: every part may be missing, entries written before the envelope have none.
 */
data class EventEnvelope(
    /** Identity of the event: the same however often it is published. */
    val id: String?,
    /** When the fact happened, not when it was published. */
    val occurredAt: Instant?,
    /** W3C trace context of the event. */
    val traceparent: String?,
    /** Major version of envelope and payload; null if the entry's `v` is not a number. */
    val version: Int? = VERSION,
) {
    /** False for an entry written by a newer producer: its payload may mean something else. */
    val supported: Boolean get() = version == VERSION

    /** As stream fields, with [payload]. Parts that are missing are left out. */
    fun fields(payload: String): Map<String, String> = buildMap {
        put("v", VERSION.toString())
        id?.let { put("id", it) }
        occurredAt?.let { put("occurredAt", it.toString()) }
        traceparent?.let { put("traceparent", it) }
        put("payload", payload)
    }

    companion object {
        const val VERSION = 1

        /** Longest event id the inbox stores; a longer one is not used as identity. */
        private const val MAX_ID_LENGTH = 64

        fun of(record: MapRecord<String, String, String>): EventEnvelope {
            val fields = record.value
            val rawVersion = fields["v"]
            return EventEnvelope(
                id = fields["id"]?.takeIf { it.isNotBlank() && it.length <= MAX_ID_LENGTH },
                occurredAt = fields["occurredAt"]?.let { runCatching { Instant.parse(it) }.getOrNull() },
                traceparent = fields["traceparent"]?.takeIf { EventTrace.traceIdOf(it) != null },
                // No `v`: written before the envelope, which is version 1.
                version = if (rawVersion == null) VERSION else rawVersion.toIntOrNull(),
            )
        }
    }
}

/**
 * The trace the current thread works under. A stream consumer sets it from the entry it handles;
 * an event queued meanwhile is published with the same trace, and log lines carry its id
 * (`traceId` in the MDC, the key the tracer uses for a request's lines). The tracer that follows
 * HTTP requests does not feed this holder: an event queued by a request or a scheduled job
 * starts a trace of its own here, so a request's trace ends at the outbox.
 */
object EventTrace {
    private const val MDC_KEY = "traceId"
    private val pattern = Regex("^00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}$")
    private val current = ThreadLocal<String?>()
    private val random = SecureRandom()

    /** The trace id of a well-formed `traceparent`, else null. All zeros is not an id (W3C). */
    fun traceIdOf(traceparent: String): String? =
        pattern.matchEntire(traceparent)?.groupValues
            ?.takeIf { parts -> parts[1].any { it != '0' } && parts[2].any { it != '0' } }
            ?.get(1)

    fun current(): String? = current.get()

    /** A new trace: random trace id and span id, sampled. */
    fun start(): String = "00-${hex(16)}-${hex(8)}-01"

    /** Run [block] under [traceparent] (none: the thread has no trace meanwhile). */
    fun <T> under(traceparent: String?, block: () -> T): T {
        val before = current.get()
        set(traceparent)
        try {
            return block()
        } finally {
            set(before)
        }
    }

    private fun set(traceparent: String?) {
        val traceId = traceparent?.let { traceIdOf(it) }
        if (traceId == null) {
            current.remove()
            MDC.remove(MDC_KEY)
        } else {
            current.set(traceparent)
            MDC.put(MDC_KEY, traceId)
        }
    }

    private fun hex(bytes: Int): String {
        val buffer = ByteArray(bytes).also { random.nextBytes(it) }
        return buffer.joinToString("") { "%02x".format(it) }
    }
}
