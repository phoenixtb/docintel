package com.docintel.document.messaging

import com.docintel.document.dto.DocumentAclDto

/**
 * Centralised stream topic names and event payload data classes shared by all
 * producers/consumers within document-service.
 *
 * Keep in sync with docintel_common.messaging (Python) TOPIC_* constants.
 */
object StreamTopics {
    const val FILES_AVAILABLE    = "files.available"
    const val DOCUMENTS_READY    = "documents.ready"
    const val INGESTION_COMPLETE = "ingestion.complete"
    const val DOCUMENTS_PROGRESS = "documents.progress"
}

/** Published by data-loader when a file is uploaded to the object store and ready for registration. */
data class FilesAvailableEvent(
    val objectPath: String,
    val contentHash: String,
    val tenantId: String,
    val filename: String,
    val contentType: String = "application/octet-stream",
    val fileSize: Long = 0L,
    val dataSourceId: String? = null,
    val domainHint: String = "auto",
    val metadata: Map<String, String> = emptyMap()
)

/** Published by document-service after a document record is persisted; consumed by ingestion-service. */
data class DocumentReadyEvent(
    val documentId: String,
    val tenantId: String,
    val bucket: String,
    val objectPath: String,
    val filename: String,
    val domainHint: String = "auto",
    val metadata: Map<String, String> = emptyMap(),
    /** The ingestion run this event belongs to; ingestion echoes it in its result. */
    val attemptId: String? = null,
    /** Who may read the document; ingestion stamps it on every chunk. */
    val acl: DocumentAclDto? = null,
)

/** Published by ingestion-service on completion; consumed by document-service to update status. */
data class IngestionCompleteEvent(
    val documentId: String,
    val tenantId: String,
    val chunkCount: Int,
    val domain: String,
    val status: String,            // "COMPLETED" | "FAILED"
    val errorMessage: String? = null,
    /** `attemptId` of the `documents.ready` this answers; absent from producers that predate it. */
    val attemptId: String? = null,
)
