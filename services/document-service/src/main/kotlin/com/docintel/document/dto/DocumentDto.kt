package com.docintel.document.dto

import com.docintel.document.entity.DataSourceStatus
import com.docintel.document.entity.ProcessingStatus
import java.time.Instant
import java.util.UUID

data class DocumentResponse(
    val id: UUID,
    val filename: String,
    val contentType: String?,
    val fileSize: Long,
    val chunkCount: Int,
    val status: ProcessingStatus,
    val metadata: Map<String, String>,
    val acl: DocumentAclDto,
    val createdAt: Instant,
    val updatedAt: Instant
)

/**
 * Who may read a document ([com.docintel.document.domain.DocumentAcl]). The same shape is the
 * `acl` field of an upload and of `documents.ready`. In a request every field is optional.
 */
data class DocumentAclDto(
    val classification: String? = null,
    val allowedRoles: List<String?>? = null,
    val allowedUsers: List<String?>? = null,
)

data class DocumentDetailResponse(
    val id: UUID,
    val filename: String,
    val contentType: String?,
    val fileSize: Long,
    val chunkCount: Int,
    val status: ProcessingStatus,
    val metadata: Map<String, String>,
    val acl: DocumentAclDto,
    val errorMessage: String?,
    val chunks: List<ChunkResponse>?,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class ChunkResponse(
    val id: UUID,
    val chunkIndex: Int,
    val content: String,
    val startChar: Int,
    val endChar: Int,
    val tokenCount: Int,
    val metadata: Map<String, Any>
)

data class DocumentUploadRequest(
    val tenantId: String,
    val metadata: Map<String, String> = emptyMap()
)

data class ProcessingResult(
    val documentId: UUID,
    val chunkCount: Int,
    val status: ProcessingStatus,
    val errorMessage: String? = null
)

/**
 * Request to register a document that already exists in the object store.
 * Used by data-loader after it has uploaded file bytes to the content-addressable key.
 *
 * [objectPath] is the key inside the tenant bucket: docs/{content_hash}/original.{ext}
 */
data class FromPathRequest(
    val objectPath: String,
    val contentHash: String,
    val filename: String,
    val fileSize: Long = 0,
    val contentType: String? = null,
    val dataSourceId: UUID? = null,
    val metadata: Map<String, String> = emptyMap(),
    val domainHint: String = "auto"
)

/**
 * Response for dedup scenarios: wraps the existing or newly created document
 * plus a flag indicating whether it was a dedup hit.
 */
data class FromPathResponse(
    val document: DocumentResponse,
    val deduplicated: Boolean
)

/**
 * Single chunk record sent by ingestion-service via the bulk persist API.
 * Replaces the direct psycopg2 INSERT that ingestion-service used to perform.
 */
data class ChunkPersistRequest(
    val chunkId: UUID,
    val chunkIndex: Int,
    val content: String,
    val startChar: Int = 0,
    val endChar: Int = 0,
    val tokenCount: Int = 0,
    val metadata: Map<String, Any> = emptyMap()
)

/** A sharded PDF run's progress: pages 0..[lastCompletedPage] done (-1: none yet), [chunkCount] chunks written. */
data class IngestCheckpointDto(
    val lastCompletedPage: Int,
    val chunkCount: Int,
    val totalPages: Int,
    val domain: String? = null,
)

/** [IngestCheckpointDto] as sent: nullable, so that a missing number is refused rather than read as 0. */
data class IngestCheckpointRequest(
    val lastCompletedPage: Int? = null,
    val chunkCount: Int? = null,
    val totalPages: Int? = null,
    val domain: String? = null,
) {
    /** What is wrong with it, or null. */
    fun problem(): String? = when {
        lastCompletedPage == null || chunkCount == null || totalPages == null ->
            "lastCompletedPage, chunkCount and totalPages are required."
        totalPages < 1 -> "totalPages must be at least 1."
        lastCompletedPage < -1 || lastCompletedPage >= totalPages -> "lastCompletedPage must be from -1 to totalPages - 1."
        chunkCount < 0 -> "chunkCount must not be negative."
        domain != null && (domain.isBlank() || domain.length > 64) -> "domain must be 1 to 64 characters."
        else -> null
    }
}

data class DocumentStatsResponse(
    val totalDocuments: Long,
    val totalChunks: Long,
    val totalBytes: Long,
    val byStatus: Map<String, Long>,
    val byDomain: Map<String, Long>,
    val bySource: Map<String, Long>,
    val lastUploadedAt: Instant?,
)

data class DataSourceRequest(
    val sourceType: String,
    val sourceConfig: Map<String, Any?> = emptyMap()
)

data class DataSourceResponse(
    val id: UUID,
    val tenantId: String,
    val sourceType: String,
    val sourceConfig: Map<String, Any?>,
    val status: DataSourceStatus,
    val documentCount: Int,
    val createdAt: Instant,
    val completedAt: Instant?
)
