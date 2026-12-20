package com.docintel.document.messaging

import com.docintel.document.dto.DocumentResponse
import com.docintel.document.dto.FromPathRequest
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
 * Consumes the [StreamTopics.FILES_AVAILABLE] stream.
 *
 * Produced by the data-loader service after a file is uploaded to the object store.
 * For each message:
 *   1. Register the document record via [DocumentService.registerFromPath]
 *      (dedup-safe — returns existing if content_hash already known).
 *      A new document is queued for ingestion in the same transaction: it moves to
 *      PROCESSING and its [StreamTopics.DOCUMENTS_READY] event goes to the outbox.
 *   2. Acknowledge the message to remove it from the pending-entry list.
 */
@Component
class FilesAvailableConsumer(
    private val documentService: DocumentService,
    private val redisTemplate: StringRedisTemplate,
    private val deadLetters: DeadLetters,
    private val inbox: StreamInbox,
    private val objectMapper: ObjectMapper,
    private val eventSpans: EventSpans,
) : StreamListener<String, MapRecord<String, String, String>> {

    private val logger = LoggerFactory.getLogger(FilesAvailableConsumer::class.java)

    companion object {
        const val CONSUMER_GROUP = "document-service"
    }

    override fun onMessage(message: MapRecord<String, String, String>) {
        val envelope = EventEnvelope.of(message)
        // Handling the entry is a span of the trace it carries: log lines, calls made and events
        // queued meanwhile belong to that trace.
        eventSpans.handling(StreamTopics.FILES_AVAILABLE, envelope.traceparent) { handle(message, envelope) }
    }

    private fun handle(message: MapRecord<String, String, String>, envelope: EventEnvelope) {
        if (!envelope.supported) {
            // A newer producer: the payload may mean something else. Kept, not guessed at.
            deadLetters.deadLetter(
                StreamTopics.FILES_AVAILABLE, CONSUMER_GROUP, message, "unsupported version: ${message.value["v"]?.take(40)}"
            )
            return
        }
        val raw = message.value["payload"]
        if (raw.isNullOrBlank()) {
            // Nothing to retry and nothing to read: kept for inspection instead of dropped.
            deadLetters.deadLetter(StreamTopics.FILES_AVAILABLE, CONSUMER_GROUP, message, "no payload")
            return
        }

        val event = try {
            objectMapper.readValue(raw, FilesAvailableEvent::class.java)
        } catch (e: Exception) {
            deadLetters.deadLetter(StreamTopics.FILES_AVAILABLE, CONSUMER_GROUP, message, "malformed payload: ${e.message?.take(200)}")
            return
        }

        try {
            // Stream consumers run outside the HTTP filter chain — tenant context must be
            // set explicitly so TenantAwareDataSource can apply the correct RLS session vars.
            TenantContextHolder.set(TenantContext(tenantId = event.tenantId, userRole = "tenant_user", userId = ""))
            val request = FromPathRequest(
                contentHash  = event.contentHash,
                objectPath   = event.objectPath,
                filename     = event.filename,
                contentType  = event.contentType,
                fileSize     = event.fileSize,
                dataSourceId = event.dataSourceId?.let { UUID.fromString(it) },
                metadata     = event.metadata,
                domainHint   = event.domainHint,
            )

            // Once per entry: a repeat must not register again a document that failed or was
            // deleted since the first delivery.
            var registered: Pair<DocumentResponse, Boolean>? = null
            inbox.once(StreamTopics.FILES_AVAILABLE, StreamInbox.keyOf(message, envelope)) {
                registered = documentService.registerFromPath(request, event.tenantId)
            }
            // Logged here, after the commit: inside, a failed commit would follow a success line.
            val outcome = registered
            if (outcome == null) {
                logger.debug("files.available entry {} was processed before; skipped", message.id)
            } else if (!outcome.second) {
                // registerFromPath has queued it too, in the same transaction (outbox).
                logger.info(
                    "Registered + queued for ingestion: document_id={} tenant={} file={}",
                    outcome.first.id, event.tenantId, event.filename
                )
            } else {
                logger.debug(
                    "Dedup hit on files.available: document_id={} tenant={} file={}",
                    outcome.first.id, event.tenantId, event.filename
                )
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to process files.available message id={} file={}: {}",
                message.id, event.filename, e.message, e
            )
            // Not acknowledged: PendingEntryReclaimer delivers it again, and dead-letters it
            // after the delivery limit.
            return
        } finally {
            TenantContextHolder.clear()
        }

        ack(message)
    }

    private fun ack(message: MapRecord<String, String, String>) {
        redisTemplate.opsForStream<String, String>()
            .acknowledge(StreamTopics.FILES_AVAILABLE, CONSUMER_GROUP, message.id)
    }
}
