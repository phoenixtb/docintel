package com.docintel.document.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

/**
 * An event waiting to be put on a stream (table `document_outbox`). Its [id] is the event's id
 * on the stream, the same on every publish of the row. Written in the transaction
 * of the state change it announces, removed by [com.docintel.document.messaging.OutboxRelay]
 * once published. Rows are inserted and changed with statements in
 * [com.docintel.document.repository.OutboxRepository], never through `save`: this class is only
 * what a claim reads back.
 */
@Entity
@Table(name = "document_outbox")
class OutboxEvent(
    @Id
    val id: UUID,

    @Column(name = "tenant_id", nullable = false)
    val tenantId: String,

    /** Stream the payload goes to, e.g. `documents.ready`. */
    @Column(name = "topic", nullable = false)
    val topic: String,

    /** The document the event is about. */
    @Column(name = "aggregate_id", nullable = false)
    val aggregateId: UUID,

    /** The JSON put on the stream as it is. */
    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    val payload: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant,

    @Column(name = "attempts", nullable = false)
    val attempts: Int = 0,

    @Column(name = "last_attempt_at")
    val lastAttemptAt: Instant? = null,

    /** Until when the relay that picked the row holds it; null or past: free to pick. */
    @Column(name = "claimed_until")
    val claimedUntil: Instant? = null,

    /** W3C trace context the event is published with. */
    @Column(name = "traceparent")
    val traceparent: String? = null,
)
