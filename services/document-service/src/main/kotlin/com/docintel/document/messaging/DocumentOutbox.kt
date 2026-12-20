package com.docintel.document.messaging

import com.docintel.document.repository.OutboxRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID

/** Raised when an event was added to the outbox; delivered to [OutboxRelay] after the commit. */
data class OutboxQueued(val topic: String)

/**
 * The only way document-service announces a state change to other services: the event is stored
 * with the change, in its transaction, and [OutboxRelay] puts it on the stream afterwards. Code
 * that changes state never talks to Redis itself, so an event is neither lost when Redis is down
 * nor sent for a change that rolled back.
 */
@Component
class DocumentOutbox(
    private val outboxRepository: OutboxRepository,
    private val objectMapper: ObjectMapper,
    private val eventPublisher: ApplicationEventPublisher,
    private val clock: Clock,
    private val eventSpans: EventSpans,
) {
    /**
     * Queue `documents.ready` for a document. Must be called in the transaction that moved the
     * document to PROCESSING. An event still waiting for the same document is replaced.
     *
     * The event continues the trace of what caused it: the `files.available` entry being
     * handled, or the HTTP request (an upload, a reprocess). A sweep has none and starts one.
     */
    fun documentReady(event: DocumentReadyEvent) {
        val documentId = UUID.fromString(event.documentId)
        outboxRepository.discardFor(documentId, event.tenantId)
        outboxRepository.add(
            id = UUID.randomUUID(),
            tenantId = event.tenantId,
            topic = StreamTopics.DOCUMENTS_READY,
            aggregateId = documentId,
            payload = objectMapper.writeValueAsString(event),
            createdAt = clock.instant(),
            traceparent = eventSpans.traceparentForNewEvent(),
        )
        eventPublisher.publishEvent(OutboxQueued(StreamTopics.DOCUMENTS_READY))
    }

    /** The document is being deleted: what was not published for it never will be. */
    fun discardFor(documentId: UUID, tenantId: String) {
        outboxRepository.discardFor(documentId, tenantId)
    }

    fun discardForAll(documentIds: Collection<UUID>, tenantId: String) {
        if (documentIds.isNotEmpty()) outboxRepository.discardForAll(documentIds, tenantId)
    }
}
