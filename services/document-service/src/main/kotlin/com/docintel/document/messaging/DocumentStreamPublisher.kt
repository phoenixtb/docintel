package com.docintel.document.messaging

import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

/**
 * Puts a payload on a Redis stream. Called by [OutboxRelay] only: code that changes state
 * queues its event in the outbox ([DocumentOutbox]) and never publishes directly.
 */
@Component
class DocumentStreamPublisher(
    private val redisTemplate: StringRedisTemplate,
) {
    /** Add [payload] (JSON) to [topic] in the `payload` field every consumer reads. */
    fun publish(topic: String, payload: String): RecordId {
        val record = StreamRecords.newRecord()
            .`in`(topic)
            .ofMap(mapOf("payload" to payload))
        return redisTemplate.opsForStream<String, String>().add(record)!!
    }
}
