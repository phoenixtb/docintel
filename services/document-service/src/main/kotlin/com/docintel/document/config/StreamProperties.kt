package com.docintel.document.config

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration

/** How document-service consumes Redis Streams (`messaging.streams.*`). Validated at startup. */
@Validated
@ConfigurationProperties(prefix = "messaging.streams")
data class StreamProperties(
    /** Off in local development and in tests, where nothing publishes to the streams. */
    val enabled: Boolean = true,
    /** This instance's name inside the consumer groups. */
    @field:NotBlank
    val consumerName: String = "document-service-1",
    /**
     * How long a delivered entry may stay unacknowledged before it is delivered again. Above
     * the longest a consumer legitimately works on one message, or it would be processed twice
     * at the same time.
     */
    val redeliverAfter: Duration = Duration.ofSeconds(60),
    /** How often the pending lists are looked at (`@Scheduled` reads the same key). */
    val reclaimInterval: Duration = Duration.ofSeconds(30),
    /**
     * Entries the listener container takes per read. An entry's idle time runs from the read,
     * not from the moment its turn comes, so a whole batch must be done within [redeliverAfter].
     */
    @field:Min(1) @field:Max(100)
    val readBatchSize: Int = 10,
    /** How long a processed entry's id is remembered; far above the time it can be redelivered. */
    val inboxRetention: Duration = Duration.ofDays(7),
    /** Deliveries of one entry before it is moved to the dead-letter stream. */
    @field:Min(1) @field:Max(100)
    val maxDeliveries: Int = 5,
    /** Pending entries looked at per stream in one pass. */
    @field:Min(1) @field:Max(1000)
    val reclaimBatchSize: Int = 100,
    /** Entries a dead-letter stream keeps; older ones are trimmed. */
    @field:Min(100)
    val deadLetterMaxLength: Long = 10_000,
    /**
     * Entries `documents.ready` keeps. Its consumer deletes what it acknowledges, so the stream
     * holds what waits or is being ingested and this is a ceiling on that backlog, not on
     * history. Past it Redis drops the oldest entries, consumed or not; the sweeper queues
     * their documents again. About 0.7 kB an entry.
     */
    @field:Min(1000)
    val documentsReadyMaxLength: Long = 50_000,
) {
    /** The length [topic] is trimmed to when this service publishes to it; null: not trimmed. */
    fun maxLengthOf(topic: String): Long? =
        if (topic == "documents.ready") documentsReadyMaxLength else null

    init {
        require(redeliverAfter >= Duration.ofSeconds(5)) { "messaging.streams.redeliver-after must be at least 5 s" }
        require(reclaimInterval >= Duration.ofSeconds(1)) { "messaging.streams.reclaim-interval must be at least 1 s" }
        require(inboxRetention >= Duration.ofHours(1)) { "messaging.streams.inbox-retention must be at least 1 h" }
        // An entry can come back until its last delivery; forgetting it sooner would repeat its effect.
        require(inboxRetention >= redeliverAfter.multipliedBy(maxDeliveries * 2L)) {
            "messaging.streams.inbox-retention must be at least twice redeliver-after × max-deliveries"
        }
    }
}

@Configuration
@EnableConfigurationProperties(StreamProperties::class)
class StreamPropertiesConfig
