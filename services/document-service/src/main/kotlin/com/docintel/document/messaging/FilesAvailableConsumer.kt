package com.docintel.document.messaging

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
    private val objectMapper: ObjectMapper,
) : StreamListener<String, MapRecord<String, String, String>> {

    private val logger = LoggerFactory.getLogger(FilesAvailableConsumer::class.java)

    companion object {
        const val CONSUMER_GROUP = "document-service"
    }

    override fun onMessage(message: MapRecord<String, String, String>) {
        val raw = message.value["payload"]
        if (raw.isNullOrBlank()) {
            logger.warn("Received files.available message with no payload: id={}", message.id)
            ack(message)
            return
        }

        val event = try {
            objectMapper.readValue(raw, FilesAvailableEvent::class.java)
        } catch (e: Exception) {
            logger.error("Malformed files.available payload id={}: {}", message.id, e.message)
            ack(message)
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

            val (doc, isDuplicate) = documentService.registerFromPath(request, event.tenantId)

            if (!isDuplicate) {
                // registerFromPath has queued it too, in the same transaction (outbox).
                logger.info(
                    "Registered + queued for ingestion: document_id={} tenant={} file={}",
                    doc.id, event.tenantId, event.filename
                )
            } else {
                logger.debug(
                    "Dedup hit on files.available: document_id={} tenant={} file={}",
                    doc.id, event.tenantId, event.filename
                )
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to process files.available message id={} file={}: {}",
                message.id, event.filename, e.message, e
            )
            // Intentionally do NOT ack — the message will be redelivered (pending-entry list).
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
