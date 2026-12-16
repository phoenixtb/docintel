package com.docintel.document.messaging

import com.docintel.document.config.StreamProperties
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

/**
 * Puts an event on a Redis stream. Called by [OutboxRelay] only: code that changes state
 * queues its event in the outbox ([DocumentOutbox]) and never publishes directly.
 */
@Component
class DocumentStreamPublisher(
    private val redisTemplate: StringRedisTemplate,
    private val properties: StreamProperties,
) {
    /**
     * Add [payload] (JSON) to [topic] in the `payload` field every consumer reads, with
     * [envelope] as fields beside it. The stream is trimmed in the same command when it has a
     * bound ([StreamProperties.maxLengthOf]).
     */
    fun publish(topic: String, payload: String, envelope: EventEnvelope): RecordId {
        val record = StreamRecords.newRecord().`in`(topic).ofMap(envelope.fields(payload))
        val ops = redisTemplate.opsForStream<String, String>()
        val bound = properties.maxLengthOf(topic)
        return if (bound == null) {
            ops.add(record)!!
        } else {
            ops.add(record, XAddOptions.maxlen(bound).approximateTrimming(true))!!
        }
    }
}
