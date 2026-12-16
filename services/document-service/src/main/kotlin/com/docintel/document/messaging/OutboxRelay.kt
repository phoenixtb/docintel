package com.docintel.document.messaging

import com.docintel.document.config.OutboxProperties
import com.docintel.document.entity.OutboxEvent
import com.docintel.document.repository.OutboxRepository
import com.docintel.document.tenant.TenantContextHolder
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Puts outbox events on their stream and removes them.
 *
 * Delivery is at least once: a relay that stops between publishing and removing publishes the
 * event again after its lease. Consumers must tolerate a repeat (see docs/contracts/events.md).
 *
 * Safe with several replicas: a pass claims its rows with `FOR UPDATE SKIP LOCKED` and a lease,
 * commits, and publishes with no transaction open; the row is removed only by the relay that
 * still holds the lease.
 *
 * A failed publish is retried with back-off for as long as it takes. There is no dead letter:
 * the event is the only way its document gets ingested, and a document that cannot be ingested
 * is ended by the sweeper's attempt cap, not here.
 */
@Component
class OutboxRelay(
    private val outboxRepository: OutboxRepository,
    private val streamPublisher: DocumentStreamPublisher,
    private val properties: OutboxProperties,
    private val transactions: TransactionTemplate,
    private val taskScheduler: TaskScheduler,
    private val clock: Clock,
    meterRegistry: MeterRegistry,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val pending = AtomicLong(0)
    private val failures = meterRegistry.counter("docintel.outbox.publish.failures")

    init {
        meterRegistry.gauge("docintel.outbox.pending", pending)
    }

    /**
     * An event was committed: relay it now instead of at the next poll. On the scheduler's
     * thread, so the request that queued it does not wait for Redis. If this wake-up is lost
     * (the service stops here), the poll finds the row.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onQueued(event: OutboxQueued) {
        taskScheduler.schedule({ relay() }, clock.instant())
    }

    @Scheduled(fixedDelayString = "\${docintel.outbox.poll-interval:2s}", initialDelayString = "\${docintel.outbox.poll-interval:2s}")
    fun relay() {
        // No request on this thread, so row-level security would hide every row.
        TenantContextHolder.setUserRole("platform_admin")
        try {
            while (true) {
                val batch = claim()
                if (batch.isEmpty()) break
                batch.forEach { publish(it) }
                // A full batch means there may be more; a failed row is not due again yet.
                if (batch.size < properties.batchSize) break
            }
            pending.set(outboxRepository.count())
        } catch (e: Exception) {
            logger.error("Outbox relay pass failed: {}", e.message, e)
        } finally {
            TenantContextHolder.clear()
        }
    }

    private fun claim(): List<OutboxEvent> = transactions.execute {
        val now = clock.instant()
        val due = outboxRepository.findDueForUpdate(now, properties.batchSize)
        if (due.isEmpty()) return@execute emptyList<OutboxEvent>()
        val until = leaseFrom(now)
        outboxRepository.lease(due.map { it.id }, until)
        due.map { it.heldUntil(until) }
    }!!

    /** The row as this relay holds it; what was read is detached once the lease is written. */
    private fun OutboxEvent.heldUntil(until: Instant) = OutboxEvent(
        id = id, tenantId = tenantId, topic = topic, aggregateId = aggregateId, payload = payload,
        createdAt = createdAt, attempts = attempts, lastAttemptAt = lastAttemptAt, claimedUntil = until,
    )

    /** Whole milliseconds: the lease is compared for equality with what the database stored. */
    private fun leaseFrom(now: Instant): Instant = now.plus(properties.lease).truncatedTo(ChronoUnit.MILLIS)

    private fun publish(event: OutboxEvent) {
        val held = event.claimedUntil!!
        try {
            streamPublisher.publish(event.topic, event.payload)
        } catch (e: Exception) {
            failures.increment()
            logger.warn(
                "Outbox: publishing {} for document {} (tenant={}) failed, attempt {}: {}",
                event.topic, event.aggregateId, event.tenantId, event.attempts + 1, e.message,
            )
            outboxRepository.recordFailure(event.id, held, clock.instant())
            return
        }
        if (outboxRepository.removePublished(event.id, held) == 0) {
            // The lease ran out and another relay has the row: it will publish it again.
            logger.warn("Outbox: {} for document {} was published but is no longer held; it may be published twice", event.topic, event.aggregateId)
        } else {
            logger.info("Published {}: document_id={} tenant={}", event.topic, event.aggregateId, event.tenantId)
        }
    }
}
