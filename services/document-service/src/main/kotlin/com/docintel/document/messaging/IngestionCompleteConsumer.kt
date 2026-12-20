package com.docintel.document.messaging

import com.docintel.document.service.DocumentService
import com.docintel.document.tenant.TenantContext
import com.docintel.document.tenant.TenantContextHolder
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.stream.StreamListener
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Consumes the [StreamTopics.INGESTION_COMPLETE] stream.
 *
 * Published by the ingestion-service after the Haystack pipeline completes
 * (or fails) for a given document. Updates the document record in PostgreSQL
 * to its final status (COMPLETED / FAILED) and sets chunk_count.
 */
@Component
class IngestionCompleteConsumer(
    private val documentService: DocumentService,
    private val redisTemplate: StringRedisTemplate,
    private val deadLetters: DeadLetters,
    private val inbox: StreamInbox,
    private val objectMapper: ObjectMapper,
    private val eventSpans: EventSpans,
) : StreamListener<String, MapRecord<String, String, String>> {

    private val logger = LoggerFactory.getLogger(IngestionCompleteConsumer::class.java)

    companion object {
        const val CONSUMER_GROUP = "document-service"
    }

    override fun onMessage(message: MapRecord<String, String, String>) {
        val envelope = EventEnvelope.of(message)
        // Handling the entry is a span of the trace it carries: log lines, calls made and events
        // queued meanwhile belong to that trace.
        eventSpans.handling(StreamTopics.INGESTION_COMPLETE, envelope.traceparent) { handle(message, envelope) }
    }

    private fun handle(message: MapRecord<String, String, String>, envelope: EventEnvelope) {
        if (!envelope.supported) {
            // A newer producer: the payload may mean something else. Kept, not guessed at.
            deadLetters.deadLetter(
                StreamTopics.INGESTION_COMPLETE, CONSUMER_GROUP, message, "unsupported version: ${message.value["v"]?.take(40)}"
            )
            return
        }
        val raw = message.value["payload"]
        if (raw.isNullOrBlank()) {
            // Nothing to retry and nothing to read: kept for inspection instead of dropped.
            deadLetters.deadLetter(StreamTopics.INGESTION_COMPLETE, CONSUMER_GROUP, message, "no payload")
            return
        }

        val event = try {
            objectMapper.readValue(raw, IngestionCompleteEvent::class.java)
        } catch (e: Exception) {
            deadLetters.deadLetter(StreamTopics.INGESTION_COMPLETE, CONSUMER_GROUP, message, "malformed payload: ${e.message?.take(200)}")
            return
        }

        try {
            TenantContextHolder.set(TenantContext(tenantId = event.tenantId, userRole = "tenant_user", userId = ""))
            val documentId = UUID.fromString(event.documentId)
            val attemptId = event.attemptId?.let { UUID.fromString(it) }
            var moved: Boolean? = null
            inbox.once(StreamTopics.INGESTION_COMPLETE, StreamInbox.keyOf(message, envelope)) {
                moved = if (event.status == "COMPLETED") {
                    documentService.markDocumentCompleted(documentId, event.tenantId, event.chunkCount, attemptId)
                } else {
                    documentService.markDocumentFailed(documentId, event.tenantId, event.errorMessage, attemptId)
                }
            }
            // Logged here, after the commit: inside, a failed commit would follow a success line.
            when {
                moved == null ->
                    logger.debug("ingestion.complete entry {} was processed before; skipped", message.id)
                moved == false ->
                    // Deleted, finished, or queued again since (the result names an attempt the
                    // document no longer waits for): the result is out of date.
                    logger.info(
                        "Ingestion result ignored, document is not waiting for it: document_id={} tenant={} status={} attempt={}",
                        event.documentId, event.tenantId, event.status, event.attemptId ?: "-"
                    )
                event.status == "COMPLETED" ->
                    logger.info(
                        "Document marked COMPLETED via stream: document_id={} tenant={} chunks={}",
                        event.documentId, event.tenantId, event.chunkCount
                    )
                else ->
                    logger.warn(
                        "Document marked FAILED via stream: document_id={} tenant={} error={}",
                        event.documentId, event.tenantId, event.errorMessage
                    )
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to process ingestion.complete message id={} document={}: {}",
                message.id, event.documentId, e.message, e
            )
            return
        } finally {
            TenantContextHolder.clear()
        }

        ack(message)
    }

    private fun ack(message: MapRecord<String, String, String>) {
        redisTemplate.opsForStream<String, String>()
            .acknowledge(StreamTopics.INGESTION_COMPLETE, CONSUMER_GROUP, message.id)
    }
}
