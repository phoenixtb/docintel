package com.docintel.document.config

import com.docintel.document.messaging.DocumentProgressConsumer
import com.docintel.document.messaging.FilesAvailableConsumer
import com.docintel.document.messaging.IngestionCompleteConsumer
import com.docintel.document.messaging.PendingEntryReclaimer
import com.docintel.document.messaging.StreamBinding
import com.docintel.document.messaging.StreamInbox
import com.docintel.document.messaging.StreamTopics
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.EventListener
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.stream.StreamListener
import org.springframework.data.redis.stream.StreamMessageListenerContainer
import org.springframework.data.redis.stream.StreamMessageListenerContainer.StreamMessageListenerContainerOptions
import org.springframework.data.redis.stream.Subscription
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.util.ErrorHandler
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

@Configuration
class RedisStreamConfig {

    private val logger = LoggerFactory.getLogger(RedisStreamConfig::class.java)

    @Bean
    fun streamMessageListenerContainer(
        redisConnectionFactory: RedisConnectionFactory,
        properties: StreamProperties,
    ): StreamMessageListenerContainer<String, MapRecord<String, String, String>> {
        // Custom error handler keeps logs tidy (one line per error) and lets the
        // periodic health check (StreamConsumerStarter.healthCheck) recreate any
        // subscription Spring tears down on fatal errors like RedisCommandTimeoutException
        // (typically caused by laptop sleep/wake or a Redis blip).
        val errorHandler = ErrorHandler { throwable ->
            logger.warn("Redis stream consumer error (subscription will be recreated): {}", throwable.message)
        }

        val options: StreamMessageListenerContainerOptions<String, MapRecord<String, String, String>> =
            StreamMessageListenerContainerOptions.builder()
                .pollTimeout(Duration.ofSeconds(2))
                // Without a batch size one read takes every waiting entry; those still queued
                // in memory after redeliver-after would be claimed and processed a second time.
                .batchSize(properties.readBatchSize)
                .errorHandler(errorHandler)
                .build()
        return StreamMessageListenerContainer.create(redisConnectionFactory, options)
    }
}

/**
 * Wires consumers into the [StreamMessageListenerContainer] once the application
 * context is fully initialised. Ensures consumer groups exist (idempotent MKSTREAM)
 * before starting any listeners.
 *
 * Subscriptions are tracked and a periodic health check recreates any that
 * become inactive — this handles fatal errors like RedisCommandTimeoutException
 * (caused by laptop sleep/wake, brief Redis unavailability, etc.) which would
 * otherwise leave the consumer silently dead.
 *
 * Disabled when `messaging.streams.enabled=false` (e.g. in unit tests).
 */
@Component
@ConditionalOnProperty(name = ["messaging.streams.enabled"], havingValue = "true", matchIfMissing = true)
class StreamConsumerStarter(
    private val container: StreamMessageListenerContainer<String, MapRecord<String, String, String>>,
    private val filesAvailableConsumer: FilesAvailableConsumer,
    private val ingestionCompleteConsumer: IngestionCompleteConsumer,
    private val documentProgressConsumer: DocumentProgressConsumer,
    private val reclaimer: PendingEntryReclaimer,
    private val inbox: StreamInbox,
    private val properties: StreamProperties,
) {
    private val consumerName = properties.consumerName

    private val logger = LoggerFactory.getLogger(StreamConsumerStarter::class.java)

    // Track subscriptions so the health check can detect dead ones and recreate them.
    private val subscriptions = ConcurrentHashMap<String, Subscription>()

    internal fun bindings(): List<StreamBinding> = listOf(
        StreamBinding(
            "files_available", StreamTopics.FILES_AVAILABLE,
            FilesAvailableConsumer.CONSUMER_GROUP, filesAvailableConsumer,
        ),
        StreamBinding(
            "ingestion_complete", StreamTopics.INGESTION_COMPLETE,
            IngestionCompleteConsumer.CONSUMER_GROUP, ingestionCompleteConsumer,
        ),
        StreamBinding(
            "documents_progress", StreamTopics.DOCUMENTS_PROGRESS,
            DocumentProgressConsumer.CONSUMER_GROUP, documentProgressConsumer,
            redeliver = false,
        ),
    )

    @EventListener(ApplicationReadyEvent::class)
    fun start() {
        bindings().forEach { reclaimer.ensureGroup(it.stream, it.group) }
        bindings().forEach { subscribe(it) }
        container.start()
        logger.info(
            "Redis Stream consumers started (consumer='{}') — listening on: {}",
            consumerName, bindings().joinToString(", ") { it.stream },
        )
    }

    /**
     * Periodic liveness check for stream subscriptions. Spring's
     * `StreamMessageListenerContainer` cancels a subscription on certain errors
     * (notably `RedisCommandTimeoutException` after laptop sleep/wake) without
     * automatically recreating it — leaving the consumer silently dead. This
     * sweeper detects inactive subscriptions and re-subscribes them.
     *
     * Runs every 30s.
     */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    fun healthCheck() {
        bindings().forEach { binding ->
            val sub = subscriptions[binding.key]
            if (sub == null || !sub.isActive) {
                logger.warn(
                    "Stream subscription '{}' (stream={}) is inactive — recreating",
                    binding.key, binding.stream,
                )
                runCatching { sub?.cancel() }
                subscribe(binding)
            }
        }
    }

    /**
     * Redeliver what was received and never acknowledged, on every stream, and dead-letter what
     * keeps failing. See [PendingEntryReclaimer].
     */
    @Scheduled(fixedDelayString = "\${messaging.streams.reclaim-interval:30s}", initialDelayString = "\${messaging.streams.reclaim-interval:30s}")
    fun reclaimPending() {
        bindings().forEach { binding ->
            try {
                reclaimer.reclaim(binding)
            } catch (e: Exception) {
                logger.warn("Could not reclaim pending entries of '{}': {}", binding.stream, e.message)
            }
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    fun purgeInbox() {
        try {
            val purged = inbox.purge()
            if (purged > 0) logger.info("Forgot {} processed stream entries past the retention", purged)
        } catch (e: Exception) {
            logger.warn("Could not purge the stream inbox: {}", e.message)
        }
    }

    private fun subscribe(binding: StreamBinding) {
        try {
            val subscription = container.receive(
                Consumer.from(binding.group, consumerName),
                StreamOffset.create(binding.stream, ReadOffset.lastConsumed()),
                binding.listener,
            )
            subscriptions[binding.key] = subscription
            logger.info("Subscribed to stream '{}' as group '{}'", binding.stream, binding.group)
        } catch (e: Exception) {
            logger.error("Failed to subscribe to stream '{}': {}", binding.stream, e.message, e)
        }
    }
}
