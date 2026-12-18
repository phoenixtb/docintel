package com.docintel.document.messaging

import com.docintel.document.config.OutboxProperties
import com.docintel.document.entity.OutboxEvent
import com.docintel.document.repository.OutboxRepository
import com.docintel.document.tenant.TenantContextHolder
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Puts outbox events on their stream and removes them.
 *
 * Delivery is at least once: a relay that stops between publishing and removing publishes the
 * event again after its lease, as a new stream entry with the same event `id`. Consumers must
 * tolerate a repeat (see docs/contracts/events.md).
 *
 * Safe with several replicas: a pass claims its rows with `FOR UPDATE SKIP LOCKED` and a lease,
 * commits, and publishes with no transaction open; the row is removed only by the relay that
 * still holds the lease.
 *
 * A pass ends at its first failed publish: the row is counted as failed, the rest of the batch
 * is given back, and the relay itself pauses with a back-off. During a Redis outage it therefore
 * costs one command timeout per pause, on one thread, instead of a timeout per waiting event.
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
    @Qualifier("outboxWakeUpExecutor") private val wakeUpExecutor: Executor,
    private val clock: Clock,
    meterRegistry: MeterRegistry,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val failures = meterRegistry.counter("docintel.outbox.publish.failures")
    private val pending = AtomicLong(0)
    private val oldestAgeSeconds = AtomicLong(0)

    /** One pass at a time in this instance; other instances are kept apart by the claim. */
    private val pass = ReentrantLock()
    /** A wake-up is already waiting to run: further commits need not schedule another. */
    private val wakeUpQueued = AtomicBoolean(false)
    /** After a failed publish: no pass before this moment. Guarded by [pass]. */
    private var pausedUntil: Instant = Instant.MIN
    private var failedPasses = 0

    companion object {
        /** Longest pause of the relay after consecutive failed passes. */
        val MAX_PAUSE: Duration = Duration.ofSeconds(30)
    }

    init {
        meterRegistry.gauge("docintel.outbox.pending", pending)
        meterRegistry.gauge("docintel.outbox.oldest.age.seconds", oldestAgeSeconds)
    }

    /**
     * An event was committed: relay it now instead of at the next poll. On the relay's own
     * thread, so the request that queued it does not wait for Redis; at most one wake-up is
     * queued, however many commits arrive. If a wake-up is lost (the service stops here), the
     * poll finds the row.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onQueued(event: OutboxQueued) {
        if (!wakeUpQueued.compareAndSet(false, true)) return
        wakeUpExecutor.execute {
            wakeUpQueued.set(false)
            relay()
        }
    }

    @Scheduled(fixedDelayString = "\${docintel.outbox.poll-interval:2s}", initialDelayString = "\${docintel.outbox.poll-interval:2s}")
    fun relay() {
        // A pass is running: it will see, or its successor's poll will see, what was just queued.
        if (!pass.tryLock()) return
        // No request on this thread, so row-level security would hide every row.
        TenantContextHolder.setUserRole("platform_admin")
        try {
            if (clock.instant().isBefore(pausedUntil)) return
            while (true) {
                val batch = claim()
                if (batch.isEmpty()) break
                if (!publishAll(batch)) break
                // A full batch means there may be more.
                if (batch.size < properties.batchSize) break
            }
        } catch (e: Exception) {
            logger.error("Outbox relay pass failed: {}", e.message, e)
        } finally {
            measure()
            TenantContextHolder.clear()
            pass.unlock()
        }
    }

    /** What waits and for how long, read on every pass, also a paused or failed one. */
    private fun measure() {
        try {
            pending.set(outboxRepository.count())
            oldestAgeSeconds.set(outboxRepository.oldestCreatedAt()?.let { Duration.between(it, clock.instant()).seconds } ?: 0)
        } catch (e: Exception) {
            logger.warn("Outbox: could not read the backlog: {}", e.message)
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
        traceparent = traceparent,
    )

    /** Whole milliseconds: the lease is compared for equality with what the database stored. */
    private fun leaseFrom(now: Instant): Instant = now.plus(properties.lease).truncatedTo(ChronoUnit.MILLIS)

    /**
     * Publish a claimed batch in order. Returns false when a publish failed: that row is counted
     * as failed, the rows after it are given back untouched, and the relay pauses. Trying them
     * too would cost a timeout each and outlast the lease.
     */
    private fun publishAll(batch: List<OutboxEvent>): Boolean {
        batch.forEachIndexed { index, event ->
            val held = event.claimedUntil!!
            try {
                streamPublisher.publish(
                    event.topic, event.payload,
                    // The row's id and time, not this publish's: a repeat is the same event.
                    EventEnvelope(id = event.id.toString(), occurredAt = event.createdAt, traceparent = event.traceparent),
                )
            } catch (e: Exception) {
                failures.increment()
                outboxRepository.recordFailure(event.id, held, clock.instant())
                val rest = batch.drop(index + 1).map { it.id }
                if (rest.isNotEmpty()) outboxRepository.release(rest, held)
                failedPasses++
                val pause = Duration.ofSeconds(1L shl minOf(failedPasses, 5)).coerceAtMost(MAX_PAUSE)
                pausedUntil = clock.instant().plus(pause)
                logger.warn(
                    "Outbox: publishing {} for document {} (tenant={}) failed, attempt {}; {} more given back, relay paused {} s: {}",
                    event.topic, event.aggregateId, event.tenantId, event.attempts + 1, rest.size, pause.seconds, e.message,
                )
                return false
            }
            if (outboxRepository.removePublished(event.id, held) == 0) {
                // Replaced or discarded meanwhile, or the lease ran out and another relay has
                // the row and will publish it again.
                logger.warn("Outbox: {} for document {} was published but its row was no longer held", event.topic, event.aggregateId)
            } else {
                logger.info("Published {}: document_id={} tenant={}", event.topic, event.aggregateId, event.tenantId)
            }
        }
        failedPasses = 0
        return true
    }
}
