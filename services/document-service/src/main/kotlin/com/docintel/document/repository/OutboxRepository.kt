package com.docintel.document.repository

import com.docintel.document.entity.OutboxEvent
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Repository
interface OutboxRepository : JpaRepository<OutboxEvent, UUID> {

    /**
     * Add an event. Only inside the transaction of the state change it announces: without one
     * the call fails, because an event that could commit alone is what the outbox exists to
     * prevent.
     */
    @Modifying(flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
        value = "INSERT INTO document_outbox (id, tenant_id, topic, aggregate_id, payload, created_at, attempts, traceparent) " +
            "VALUES (:id, :tenantId, :topic, :aggregateId, :payload, :createdAt, 0, :traceparent)",
        nativeQuery = true,
    )
    fun add(
        @Param("id") id: UUID,
        @Param("tenantId") tenantId: String,
        @Param("topic") topic: String,
        @Param("aggregateId") aggregateId: UUID,
        @Param("payload") payload: String,
        @Param("createdAt") createdAt: Instant,
        @Param("traceparent") traceparent: String?,
    ): Int

    /**
     * Rows that are due and that no relay holds, oldest first; rows another transaction has
     * locked are skipped, so two replicas never take the same one. Due: the back-off since the
     * last failed publish has passed (2^attempts seconds, at most 60). The caller sets the
     * lease with [lease] before it commits.
     */
    @Query(
        value = "SELECT * FROM document_outbox " +
            "WHERE (claimed_until IS NULL OR claimed_until < :now) " +
            "AND (last_attempt_at IS NULL " +
            "     OR last_attempt_at < CAST(:now AS timestamptz) - make_interval(secs => LEAST(power(2, LEAST(attempts, 6)), 60))) " +
            "ORDER BY created_at LIMIT :limit FOR UPDATE SKIP LOCKED",
        nativeQuery = true,
    )
    fun findDueForUpdate(@Param("now") now: Instant, @Param("limit") limit: Int): List<OutboxEvent>

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query("UPDATE OutboxEvent e SET e.claimedUntil = :until WHERE e.id IN :ids")
    fun lease(@Param("ids") ids: Collection<UUID>, @Param("until") until: Instant): Int

    /** The event is on the stream: remove it, if this relay still holds it. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("DELETE FROM OutboxEvent e WHERE e.id = :id AND e.claimedUntil = :held")
    fun removePublished(@Param("id") id: UUID, @Param("held") held: Instant): Int

    /** Publishing failed: count it and free the row for the back-off, if still held. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE OutboxEvent e SET e.attempts = e.attempts + 1, e.lastAttemptAt = :now, e.claimedUntil = NULL " +
        "WHERE e.id = :id AND e.claimedUntil = :held"
    )
    fun recordFailure(@Param("id") id: UUID, @Param("held") held: Instant, @Param("now") now: Instant): Int

    /**
     * Give back rows this relay claimed and did not get to (the pass ended at a failed
     * publish), without counting an attempt against them.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE OutboxEvent e SET e.claimedUntil = NULL WHERE e.id IN :ids AND e.claimedUntil = :held")
    fun release(@Param("ids") ids: Collection<UUID>, @Param("held") held: Instant): Int

    /** When the oldest waiting event was stored; null when nothing waits. */
    @Query("SELECT MIN(e.createdAt) FROM OutboxEvent e")
    fun oldestCreatedAt(): Instant?

    /**
     * Drop what is not published yet for a document: it is being deleted, or queued again (the
     * newer event replaces the older, so an outage does not end in two ingestions).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query("DELETE FROM OutboxEvent e WHERE e.aggregateId = :aggregateId AND e.tenantId = :tenantId")
    fun discardFor(@Param("aggregateId") aggregateId: UUID, @Param("tenantId") tenantId: String): Int

    /** As [discardFor], for every document of a tenant (delete-all). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query("DELETE FROM OutboxEvent e WHERE e.aggregateId IN :aggregateIds AND e.tenantId = :tenantId")
    fun discardForAll(@Param("aggregateIds") aggregateIds: Collection<UUID>, @Param("tenantId") tenantId: String): Int
}
