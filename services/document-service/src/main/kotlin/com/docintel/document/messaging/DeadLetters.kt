package com.docintel.document.messaging

import com.docintel.document.config.StreamProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * Moves a stream entry that will never be processed to the stream's dead-letter stream
 * (`<stream>.dlq`) and acknowledges it, so it stops being redelivered and is not lost either.
 *
 * Two ways in: the payload cannot be read at all (retrying cannot help), or the entry was
 * delivered [StreamProperties.maxDeliveries] times without success.
 */
@Component
class DeadLetters(
    private val redisTemplate: StringRedisTemplate,
    private val properties: StreamProperties,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        fun topicFor(stream: String) = "$stream.dlq"
    }

    /**
     * Copy [record] to the dead-letter stream (trimmed in the same command), then acknowledge
     * the original. In that order: if the copy fails the original stays pending and is tried
     * again; the reverse could lose it. If the acknowledgement fails the entry is dead-lettered
     * a second time later, so the dead-letter stream can hold an entry twice. The event's `id`
     * and `traceparent` go with it, so a dead letter can be traced back and replayed as it was.
     */
    fun deadLetter(stream: String, group: String, record: MapRecord<String, String, String>, reason: String, deliveries: Long = 1) {
        val ops = redisTemplate.opsForStream<String, String>()
        val dlq = topicFor(stream)
        val fields = mutableMapOf(
            "payload" to (record.value["payload"] ?: ""),
            "stream" to stream,
            "group" to group,
            "originalId" to record.id.value,
            "reason" to reason,
            "deliveries" to deliveries.toString(),
            "deadAt" to clock.instant().toString(),
        )
        for (name in listOf("id", "traceparent")) {
            record.value[name]?.takeIf { it.isNotBlank() }?.let { fields[name] = it.take(64) }
        }
        ops.add(
            StreamRecords.newRecord().`in`(dlq).ofMap(fields),
            XAddOptions.maxlen(properties.deadLetterMaxLength).approximateTrimming(true),
        )
        ops.acknowledge(stream, group, record.id)
        meterRegistry.counter("docintel.stream.dead_lettered", "stream", stream).increment()
        logger.error("Dead-lettered {} entry {} to {}: {}", stream, record.id, dlq, reason)
    }
}
