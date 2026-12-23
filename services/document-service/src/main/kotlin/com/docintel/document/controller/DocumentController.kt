package com.docintel.document.controller

import com.docintel.document.domain.AclDecision
import com.docintel.document.domain.AclRefusal
import com.docintel.document.domain.AclSubject
import com.docintel.document.domain.ChunkWrite
import com.docintel.document.domain.Classification
import com.docintel.document.domain.AcceptedFileTypes
import com.docintel.document.domain.DocumentAcl
import com.docintel.identity.TenantId
import com.docintel.document.dto.*
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.error.UnsupportedSortException
import com.docintel.document.service.AclConflictException
import com.docintel.document.service.DocumentQuotaExceededException
import com.docintel.document.service.CheckpointRead
import com.docintel.document.service.CheckpointState
import com.docintel.document.service.DocumentService
import com.docintel.document.service.IngestCheckpointService
import com.docintel.document.service.UnsupportedFileTypeException
import com.docintel.document.service.cleanup.CleanupJobService
import com.docintel.document.sse.CleanupSseRegistry
import com.docintel.document.sse.SseEmitterRegistry
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import com.docintel.document.error.RefusedException
import com.docintel.document.error.notFound
import com.docintel.document.error.refused

/** Error code of a chunk write or run check for a run the document no longer waits for. */
const val INGEST_RUN_SUPERSEDED = "INGEST_RUN_SUPERSEDED"

/** The `acl` of an upload is not an ACL: unknown field, classification, role or user id. */
const val ACL_INVALID = "ACL_INVALID"

/** The requested ACL would not let the uploader read the document. */
const val ACL_EXCLUDES_UPLOADER = "ACL_EXCLUDES_UPLOADER"

/** An ACL was asked for by a caller that is not a user (a service token). */
const val ACL_REQUIRES_USER = "ACL_REQUIRES_USER"

/** The requested classification is above the uploader's clearance. */
const val CLASSIFICATION_ABOVE_CLEARANCE = "CLASSIFICATION_ABOVE_CLEARANCE"

/** The same content is already stored with another ACL. */
const val ACL_CONFLICT = "ACL_CONFLICT"

/** An upload's file is of a type uploads may not have. */
const val UNSUPPORTED_FILE_TYPE = "UNSUPPORTED_FILE_TYPE"

@RestController
@RequestMapping("/internal/documents")
class DocumentController(
    private val documentService: DocumentService,
    private val cleanupJobService: CleanupJobService,
    private val cleanupSseRegistry: CleanupSseRegistry,
    private val objectMapper: ObjectMapper,
    private val sseRegistry: SseEmitterRegistry,
    private val checkpoints: IngestCheckpointService,
) {
    private val logger = LoggerFactory.getLogger(DocumentController::class.java)

    private companion object {
        /** What a document list may be ordered by: fields its response shows. */
        val LIST_SORT_FIELDS = setOf("createdAt", "updatedAt", "filename", "fileSize", "status", "chunkCount", "contentType", "classification")
    }

    /** Strict for the ACL: a misspelt field must not be read as "no restriction". */
    private val aclReader = objectMapper.copy()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
        .configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, false)
        .configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, true)
        .configure(JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true)

    /**
     * Upload a new document (browser multipart upload path).
     *
     * Computes content hash → dedup check → stores to the object store at its content-addressable key
     * → triggers async ingestion. Deduplicated documents return 200 (already exists),
     * new documents return 201.
     */
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun uploadDocument(
        @RequestParam("file") file: MultipartFile,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestParam("domain", defaultValue = "auto") domain: String,
        @RequestParam("metadata", required = false) metadataJson: String?,
        @RequestParam("acl", required = false) aclJson: String?,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
        @RequestHeader("Idempotency-Key", required = false) idempotencyKey: String?
    ): ResponseEntity<Any> {
        // An upload that names no ACL gets the default; one that names any is checked against
        // the uploader's signed identity (the headers here are the verified ones).
        val uploader = subject(role, clearance, userId)
        val acl = if (aclJson == null) null else when (val decision = requestedAcl(aclJson, uploader)) {
            is AclDecision.Granted -> decision.acl
            is AclDecision.Refused -> return aclRefused(decision)
        }
        val metadata = parseMetadata(metadataJson).toMutableMap()
        if (domain.isNotBlank() && domain != "auto") {
            metadata[DocumentService.DOMAIN_HINT_KEY] = domain
        }
        idempotencyKey?.let { metadata["idempotency_key"] = it }

        // Stores the file, registers the document and queues it for ingestion (outbox).
        val (document, deduplicated) = try {
            documentService.uploadDocument(file, tenantId, metadata, domain, acl, uploader)
        } catch (e: AclConflictException) {
            return refused(
                HttpStatus.CONFLICT, ACL_CONFLICT,
                "This content is already stored with an access list that differs from the one asked for or does not include you; it was kept.",
            )
        } catch (e: UnsupportedFileTypeException) {
            // The detail names what is accepted, never what was sent.
            return refused(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, UNSUPPORTED_FILE_TYPE,
                "Files of this type are not accepted. Accepted: ${AcceptedFileTypes.described()}.",
            )
        } catch (e: DocumentQuotaExceededException) {
            // 403, not 429: waiting does not free a unit, deleting a document does.
            return refused(
                HttpStatus.FORBIDDEN, "DOCUMENT_QUOTA_EXCEEDED",
                "The tenant's document quota (${e.limit}) is used up; delete documents to upload more.",
            )
        }

        val status = if (deduplicated) HttpStatus.OK else HttpStatus.CREATED
        return ResponseEntity.status(status).body(document)
    }

    /**
     * The caller as an ACL sees it, from the verified identity headers. A service caller has
     * no clearance, so it reads nothing through the endpoints that take a reader.
     */
    private fun subject(role: String?, clearance: String?, userId: String?) =
        AclSubject(role, Classification.ofWire(clearance), userId)

    /** The `acl` form field: a JSON object of [DocumentAclDto], nothing else. */
    private fun requestedAcl(aclJson: String, uploader: AclSubject): AclDecision {
        val dto = runCatching { aclReader.readValue<DocumentAclDto>(aclJson) }.getOrNull()
            ?: return AclDecision.Refused(
                AclRefusal.INVALID,
                "acl must be a JSON object with classification, allowedRoles and allowedUsers.",
            )
        return DocumentAcl.requested(dto.classification, dto.allowedRoles, dto.allowedUsers, uploader)
    }

    private fun aclRefused(refusal: AclDecision.Refused): ResponseEntity<Any> {
        val (status, code) = when (refusal.reason) {
            AclRefusal.INVALID -> HttpStatus.BAD_REQUEST to ACL_INVALID
            AclRefusal.EXCLUDES_UPLOADER -> HttpStatus.BAD_REQUEST to ACL_EXCLUDES_UPLOADER
            AclRefusal.REQUIRES_USER -> HttpStatus.FORBIDDEN to ACL_REQUIRES_USER
            AclRefusal.ABOVE_CLEARANCE -> HttpStatus.FORBIDDEN to CLASSIFICATION_ABOVE_CLEARANCE
        }
        return refused(status, code, refusal.message)
    }

    /**
     * Register a document that already exists in the object store (data-loader path).
     *
     * Called by data-loader after it has uploaded file bytes to the content-addressable
     * object key. Performs dedup check → creates DB record → triggers async ingestion.
     *
     * Returns 200 for deduplicated documents, 201 for new ones.
     */
    @PostMapping("/from-path")
    fun registerFromPath(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestBody request: FromPathRequest
    ): ResponseEntity<FromPathResponse> {
        val (document, deduplicated) = documentService.registerFromPath(request, tenantId)

        val status = if (deduplicated) HttpStatus.OK else HttpStatus.CREATED
        return ResponseEntity.status(status).body(FromPathResponse(document = document, deduplicated = deduplicated))
    }

    @GetMapping("/{id}")
    fun getDocument(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Roles", defaultValue = "") rolesHeader: String,
        @RequestParam("include_chunks", defaultValue = "false") includeChunks: Boolean,
        @RequestParam("tenant_id", required = false) tenantOverride: String?,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
    ): ResponseEntity<DocumentDetailResponse> {
        val effectiveTenant = resolveAdminTenantOverride(tenantId, tenantOverride, rolesHeader)
            ?: throw crossTenantRefused()
        val document = documentService.getDocument(id, effectiveTenant, includeChunks, subject(role, clearance, userId))
            ?: throw noDocument()
        return ResponseEntity.ok(document)
    }

    @GetMapping
    fun listDocuments(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Roles", defaultValue = "") rolesHeader: String,
        @RequestParam("status", required = false) status: ProcessingStatus?,
        @RequestParam("tenant_id", required = false) tenantOverride: String?,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
        @PageableDefault(size = 20) pageable: Pageable
    ): ResponseEntity<Page<DocumentResponse>> {
        // The sort goes into the query as written: a field outside the list is a caller's mistake
        // (the repository would fail on a name it does not know) or a way to order documents by
        // what the response does not show.
        if (pageable.sort.any { it.property !in LIST_SORT_FIELDS }) throw UnsupportedSortException(LIST_SORT_FIELDS)
        val effectiveTenant = resolveAdminTenantOverride(tenantId, tenantOverride, rolesHeader)
            ?: throw crossTenantRefused()
        val documents = documentService.listDocuments(effectiveTenant, status, pageable, subject(role, clearance, userId))
        return ResponseEntity.ok(documents)
    }

    @GetMapping("/stats")
    fun getDocumentStats(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Roles", defaultValue = "") rolesHeader: String,
        @RequestParam("tenant_id", required = false) tenantOverride: String?,
    ): ResponseEntity<Any> {
        val effectiveTenant = resolveAdminTenantOverride(tenantId, tenantOverride, rolesHeader)
            ?: return refused(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cross-tenant stats requires documents:delete_all role")
        return ResponseEntity.ok(documentService.getStats(effectiveTenant))
    }

    @DeleteMapping("/{id}")
    fun deleteDocument(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
    ): ResponseEntity<Void> {
        val queued = documentService.markForDeletion(id, tenantId, subject(role, clearance, userId))
        if (!queued) throw noDocument()
        return ResponseEntity.accepted().build()
    }

    @GetMapping("/{id}/chunks")
    fun getDocumentChunks(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
    ): ResponseEntity<List<ChunkResponse>> {
        val chunks = documentService.getDocumentChunks(id, tenantId, subject(role, clearance, userId))
            ?: throw noDocument()
        return ResponseEntity.ok(chunks)
    }

    @PostMapping("/{id}/reprocess")
    fun reprocessDocument(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestParam("domain", defaultValue = "auto") domain: String,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
    ): ResponseEntity<ProcessingResult> {
        return try {
            documentService.reprocessDocument(id, tenantId, domain, subject(role, clearance, userId))
                ?.let { ResponseEntity.ok(it) }
                ?: throw noDocument()
        } catch (e: IllegalArgumentException) {
            throw noDocument()
        }
    }

    // ---- Ingestion runs (called by ingestion-service only) ------------------------------------
    //
    // A run is named by the attemptId of its documents.ready event. Only the run the document
    // waits for writes chunks; any other gets 409 INGEST_RUN_SUPERSEDED and stops.

    /** 204 while [attemptId] is the document's run, 409 once it is not (or the document is gone). */
    @GetMapping("/{id}/ingest-runs/{attemptId}")
    fun checkIngestRun(
        @PathVariable id: UUID,
        @PathVariable attemptId: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): ResponseEntity<Any> =
        if (documentService.isCurrentIngestRun(id, tenantId, attemptId)) ResponseEntity.noContent().build()
        else superseded()

    /** Replaces the document's chunks (text path). The status is left to [IngestionCompleteConsumer]. */
    @PostMapping("/{id}/chunks/bulk")
    fun bulkPersistChunks(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestParam("attemptId") attemptId: UUID,
        @RequestBody chunks: List<ChunkPersistRequest>
    ): ResponseEntity<Any> = chunkWriteResponse(id, documentService.bulkPersistChunks(id, tenantId, attemptId, chunks))

    /** Adds one shard's chunks (sharded PDF path), after removing the chunks other runs left. */
    @PostMapping("/{id}/chunks/append")
    fun appendChunks(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestParam("attemptId") attemptId: UUID,
        @RequestBody chunks: List<ChunkPersistRequest>
    ): ResponseEntity<Any> =
        chunkWriteResponse(id, documentService.appendChunks(id, tenantId, attemptId, chunks))

    /**
     * Records how far the run got (sharded PDF path, after each shard). 204; 409 once the run
     * no longer owns the document; a finished document's run saves nothing.
     */
    @PutMapping("/{id}/ingest-runs/{attemptId}/checkpoint")
    fun saveCheckpoint(
        @PathVariable id: UUID,
        @PathVariable attemptId: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestBody body: IngestCheckpointRequest,
    ): ResponseEntity<Any> {
        val malformed = body.problem()
        if (malformed != null) return refused(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", malformed)
        val state = CheckpointState(body.lastCompletedPage!!, body.chunkCount!!, body.totalPages!!, body.domain)
        return if (checkpoints.save(id, tenantId, attemptId, state)) ResponseEntity.noContent().build() else superseded()
    }

    /** The run's checkpoint: 200; 404 `CHECKPOINT_NOT_FOUND` when it saved none; 409 once superseded. */
    @GetMapping("/{id}/ingest-runs/{attemptId}/checkpoint")
    fun checkpoint(
        @PathVariable id: UUID,
        @PathVariable attemptId: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): ResponseEntity<Any> = when (val read = checkpoints.find(id, tenantId, attemptId)) {
        is CheckpointRead.Found -> ResponseEntity.ok(
            IngestCheckpointDto(read.state.lastCompletedPage, read.state.chunkCount, read.state.totalPages, read.state.domain)
        )
        CheckpointRead.None -> refused(HttpStatus.NOT_FOUND, "CHECKPOINT_NOT_FOUND", "This ingestion run has saved no checkpoint.")
        CheckpointRead.Superseded -> superseded()
    }

    private fun chunkWriteResponse(id: UUID, result: ChunkWrite): ResponseEntity<Any> = when (result) {
        is ChunkWrite.Saved -> ResponseEntity.ok(mapOf("saved" to result.count, "documentId" to id.toString()))
        ChunkWrite.Superseded -> superseded()
    }

    private fun superseded(): ResponseEntity<Any> =
        refused(HttpStatus.CONFLICT, INGEST_RUN_SUPERSEDED, "The document no longer waits for this ingestion run.")

    @DeleteMapping("/all")
    fun deleteAllDocuments(
        @RequestHeader("X-Tenant-Id") tenantId: String
    ): ResponseEntity<Map<String, Any>> {
        val count = documentService.deleteAllDocuments(tenantId)
        return ResponseEntity.ok(mapOf("deleted" to count, "tenant_id" to tenantId))
    }

    // ==========================================================================
    // DataSource endpoints
    // ==========================================================================

    @PostMapping("/data-sources")
    fun createDataSource(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestBody request: DataSourceRequest
    ): ResponseEntity<DataSourceResponse> {
        val dataSource = documentService.createDataSource(tenantId, request)
        return ResponseEntity.status(HttpStatus.CREATED).body(dataSource)
    }

    @GetMapping("/data-sources/{id}")
    fun getDataSource(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String
    ): ResponseEntity<DataSourceResponse> {
        val dataSource = documentService.getDataSource(id, tenantId) ?: throw noDataSource()
        return ResponseEntity.ok(dataSource)
    }

    @GetMapping("/data-sources")
    fun listDataSources(
        @RequestHeader("X-Tenant-Id") tenantId: String
    ): ResponseEntity<List<DataSourceResponse>> {
        return ResponseEntity.ok(documentService.listDataSources(tenantId))
    }

    @PostMapping("/data-sources/{id}/complete")
    fun completeDataSource(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestParam("document_count", defaultValue = "0") documentCount: Int
    ): ResponseEntity<DataSourceResponse> {
        return try {
            ResponseEntity.ok(documentService.completeDataSource(id, tenantId, documentCount))
        } catch (e: IllegalArgumentException) {
            throw noDataSource()
        }
    }

    @PostMapping("/data-sources/{id}/fail")
    fun failDataSource(
        @PathVariable id: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String
    ): ResponseEntity<DataSourceResponse> {
        return try {
            ResponseEntity.ok(documentService.failDataSource(id, tenantId))
        } catch (e: IllegalArgumentException) {
            throw noDataSource()
        }
    }

    // ==========================================================================
    // Cleanup — filter-based preview and async bulk delete
    // ==========================================================================

    private fun resolveEffectiveTenant(
        tenantId: String,
        filters: CleanupFiltersRequest,
        rolesHeader: String,
    ): Pair<String, ResponseEntity<*>?> {
        val target = filters.targetTenantId
        if (target != null && target != tenantId) {
            val roles = rolesHeader.split(",").map { it.trim() }
            if ("documents:delete_all" !in roles) {
                return Pair(
                    tenantId,
                    refused(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cross-tenant cleanup requires the documents:delete_all role"),
                )
            }
            if (!TenantId.isValid(target)) {
                return Pair(
                    tenantId,
                    refused(HttpStatus.BAD_REQUEST, "TENANT_ID_INVALID", "targetTenantId is not a tenant id."),
                )
            }
            return Pair(target, null)
        }
        return Pair(tenantId, null)
    }

    /**
     * Dry-run: returns the count of documents matching the given filters that the caller may read.
     * No documents are modified.
     */
    @PostMapping("/cleanup/preview")
    fun previewCleanup(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Roles", defaultValue = "") rolesHeader: String,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
        @RequestBody filters: CleanupFiltersRequest,
    ): ResponseEntity<*> {
        val (effectiveTenant, err) = resolveEffectiveTenant(tenantId, filters, rolesHeader)
        if (err != null) return err
        val count = documentService.previewCleanup(effectiveTenant, filters, subject(role, clearance, userId))
        return ResponseEntity.ok(CleanupPreviewResponse(matchCount = count, tenantId = effectiveTenant))
    }

    /**
     * Start an async cleanup job. Returns 202 immediately with a job ID.
     * Subscribe to GET .../cleanup/jobs/{jobId}/events for progress.
     * Rejects with 409 if another job is already active for this tenant.
     */
    @PostMapping("/cleanup/jobs")
    fun startCleanupJob(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Roles", defaultValue = "") rolesHeader: String,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
        @RequestBody filters: CleanupFiltersRequest,
    ): ResponseEntity<*> {
        val (effectiveTenant, err) = resolveEffectiveTenant(tenantId, filters, rolesHeader)
        if (err != null) return err
        return try {
            val response = cleanupJobService.startJob(effectiveTenant, filters, subject(role, clearance, userId))
            ResponseEntity.status(HttpStatus.ACCEPTED).body(response)
        } catch (e: IllegalStateException) {
            refused(HttpStatus.CONFLICT, "CONFLICT", e.message ?: "Conflict.")
        }
    }

    /**
     * SSE stream for cleanup job progress.
     * Emits [cleanup_progress] events and a final [cleanup_complete] event.
     */
    @GetMapping("/cleanup/jobs/{jobId}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun cleanupJobEvents(
        @PathVariable jobId: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): SseEmitter {
        val status = cleanupJobService.getJobStatus(jobId, tenantId) ?: throw noCleanupJob()
        val emitter = cleanupSseRegistry.register(jobId.toString())
        // Race-condition guard: if job already finished before client connected, replay final state.
        if (status.status.isTerminal()) {
            cleanupSseRegistry.replayFinal(jobId.toString(), status, emitter)
        }
        return emitter
    }

    /** Get the current status snapshot of a cleanup job. */
    @GetMapping("/cleanup/jobs/{jobId}")
    fun getCleanupJobStatus(
        @PathVariable jobId: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): ResponseEntity<*> {
        return ResponseEntity.ok(
            cleanupJobService.getJobStatus(jobId, tenantId)
                ?: throw noCleanupJob(),
        )
    }

    /** Cooperative cancel — already-deleted documents stay deleted. */
    @DeleteMapping("/cleanup/jobs/{jobId}")
    fun cancelCleanupJob(
        @PathVariable jobId: UUID,
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): ResponseEntity<*> {
        val cancelled = cleanupJobService.cancelJob(jobId, tenantId)
        if (!cancelled) throw noCleanupJob()
        return ResponseEntity.ok(mapOf("cancelled" to true, "jobId" to jobId))
    }

    // ==========================================================================
    // Private helpers
    // ==========================================================================

    // One sentence for a document that does not exist and one the caller may not read: the
    // answer must not tell them apart (docs/contracts/document-acl.md).
    private fun noDocument() = notFound("DOCUMENT_NOT_FOUND", "The document does not exist.")

    private fun noDataSource() = notFound("DATA_SOURCE_NOT_FOUND", "The data source does not exist.")

    private fun noCleanupJob() = notFound("CLEANUP_JOB_NOT_FOUND", "The cleanup job does not exist.")

    private fun crossTenantRefused() =
        RefusedException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Another tenant's documents require the documents:delete_all role.")

    /**
     * Resolves effective tenant for read/stats endpoints.
     * Returns tenantId unchanged when no override is requested.
     * Returns tenantOverride if caller holds documents:delete_all.
     * Returns null (403) if cross-tenant override is requested without the required role.
     */
    private fun resolveAdminTenantOverride(tenantId: String, tenantOverride: String?, rolesHeader: String): String? {
        if (tenantOverride == null || tenantOverride == tenantId) return tenantId
        val roles = rolesHeader.split(",").map { it.trim() }
        if ("documents:delete_all" !in roles) return null
        return tenantOverride
    }

    // ==========================================================================
    // SSE — real-time document status updates
    // ==========================================================================

    /**
     * SSE endpoint: streams document lifecycle events to the UI.
     *
     * On connect:  sends a `current_state` snapshot of all in-flight (PENDING /
     *              PROCESSING) documents so the client can reconcile immediately
     *              without a separate REST call — covering the race between "user
     *              starts upload" and "SSE connection opens".
     *
     * Live events: `document_status` events are pushed at every status transition
     *              (PENDING → PROCESSING → COMPLETED / FAILED).
     *
     * Each event carries an `id:` field and `retry: 3000` so the browser's
     * built-in EventSource reconnect logic works correctly.  The gateway route
     * for this path sets response-timeout=-1 so the connection is not dropped
     * while idle between events.
     */
    @GetMapping("/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun documentStatusEvents(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestHeader("X-User-Role", required = false) role: String?,
        @RequestHeader("X-User-Clearance", required = false) clearance: String?,
        @RequestHeader("X-User-Id", required = false) userId: String?,
    ): SseEmitter {
        val reader = subject(role, clearance, userId)
        val emitter = sseRegistry.register(tenantId, reader)

        val snapshot = documentService.listInFlight(tenantId, reader).map { doc ->
            mapOf(
                "documentId"   to doc.id.toString(),
                "status"       to doc.status.name,
                "stage"        to stageLabel(doc.status.name),
                "filename"     to doc.filename,
                "chunkCount"   to doc.chunkCount,
                "errorMessage" to doc.errorMessage,
            )
        }
        sseRegistry.sendSnapshot(emitter, snapshot)

        return emitter
    }

    private fun stageLabel(status: String) = when (status) {
        "PENDING"    -> "Queued"
        "PROCESSING" -> "Processing"
        "COMPLETED"  -> "Indexed"
        "FAILED"     -> "Failed"
        else         -> status
    }

    private fun parseMetadata(metadataJson: String?): Map<String, String> {
        if (metadataJson == null) return emptyMap()
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            objectMapper.readValue(metadataJson, Map::class.java)
                .mapKeys { it.key.toString() }
                .mapValues { it.value.toString() }
        }.getOrDefault(emptyMap())
    }
}
