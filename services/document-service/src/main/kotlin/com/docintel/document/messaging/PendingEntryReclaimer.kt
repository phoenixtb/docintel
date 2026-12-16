package com.docintel.document.messaging

import com.docintel.document.config.StreamProperties
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.stream.StreamListener
import org.springframework.stereotype.Component

/**
 * A stream this service consumes: which group reads it and who handles an entry.
 *
 * [redeliver] is false for a stream whose entries are worthless late (progress): one left
 * unacknowledged is dropped, not handed to the listener again.
 */
data class StreamBinding(
    val key: String,
    val stream: String,
    val group: String,
    val listener: StreamListener<String, MapRecord<String, String, String>>,
    val redeliver: Boolean = true,
)

/**
 * Delivers again what a consumer received and did not acknowledge.
 *
 * A consumer group hands each entry out once; an entry whose handler failed, or whose instance
 * died, stays in the group's pending list for ever unless somebody claims it. This does: an
 * entry idle for [StreamProperties.redeliverAfter] is claimed for this instance and handed to
 * the stream's listener again, and one that has been delivered
 * [StreamProperties.maxDeliveries] times goes to the dead-letter stream instead.
 *
 * Safe with several replicas: the claim carries the idle time as a condition, so of two
 * instances that see the same entry only the first gets it.
 */
@Component
class PendingEntryReclaimer(
    private val redisTemplate: StringRedisTemplate,
    private val deadLetters: DeadLetters,
    private val properties: StreamProperties,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Create the consumer group, and the stream (MKSTREAM), if they do not exist. A new group
     * starts at the end of its stream: the streams are not trimmed, and reading one from the
     * beginning would process its whole history again.
     */
    fun ensureGroup(stream: String, group: String) {
        try {
            redisTemplate.execute { connection ->
                connection.streamCommands()
                    .xGroupCreate(stream.toByteArray(Charsets.UTF_8), group, ReadOffset.latest(), true)
            }
            logger.info("Created consumer group '{}' on stream '{}'", group, stream)
        } catch (e: Exception) {
            // Lettuce wraps BUSYGROUP in a generic "Error in execution": check the cause chain.
            val msg = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            if (msg.contains("BUSYGROUP")) {
                logger.debug("Consumer group '{}' on stream '{}' already exists", group, stream)
            } else {
                logger.warn("Could not create group '{}' on '{}': {}", group, stream, msg)
            }
        }
    }

    /** One pass over [binding]'s pending list. Returns how many entries were redelivered, dead-lettered or dropped. */
    fun reclaim(binding: StreamBinding): Int {
        val ops = redisTemplate.opsForStream<String, String>()
        val pending = ops.pending(binding.stream, binding.group, Range.unbounded<String>(), properties.reclaimBatchSize.toLong())
        var handled = 0
        for (entry in pending) {
            if (entry.elapsedTimeSinceLastDelivery < properties.redeliverAfter) continue
            if (!binding.redeliver) {
                // Late progress would show a finished document as processing again.
                ops.acknowledge(binding.stream, binding.group, entry.id)
                logger.debug("Dropped stale {} entry {}", binding.stream, entry.id)
                handled++
                continue
            }
            // Conditional on the idle time: another instance that claimed it first leaves nothing here.
            val claimed = ops.claim(binding.stream, binding.group, properties.consumerName, properties.redeliverAfter, entry.id)
            for (record in claimed) {
                handled++
                if (entry.totalDeliveryCount >= properties.maxDeliveries) {
                    try {
                        deadLetters.deadLetter(
                            binding.stream, binding.group, record,
                            "not processed after ${entry.totalDeliveryCount} deliveries", entry.totalDeliveryCount,
                        )
                    } catch (e: Exception) {
                        // Stays pending and is dead-lettered by a later pass; the rest of this one goes on.
                        logger.error("Could not dead-letter {} entry {}: {}", binding.stream, record.id, e.message)
                    }
                } else {
                    logger.info(
                        "Redelivering {} entry {} (delivery {}, last held by {})",
                        binding.stream, record.id, entry.totalDeliveryCount + 1, entry.consumerName,
                    )
                    try {
                        binding.listener.onMessage(record)
                    } catch (e: Exception) {
                        // Stays pending; the next pass counts one more delivery.
                        logger.error("Redelivery of {} entry {} failed: {}", binding.stream, record.id, e.message, e)
                    }
                }
            }
        }
        return handled
    }
}
