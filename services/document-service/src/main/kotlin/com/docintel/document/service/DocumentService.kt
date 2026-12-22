package com.docintel.document.service

import com.docintel.document.domain.ChunkWrite
import com.docintel.document.domain.AclSubject
import com.docintel.document.domain.DocumentAcl
import com.docintel.document.domain.DocumentLifecycle
import com.docintel.document.dto.*
import com.docintel.document.entity.Chunk
import com.docintel.document.entity.DataSource
import com.docintel.document.entity.DataSourceStatus
import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.messaging.DocumentReadyEvent
import com.docintel.document.messaging.DocumentOutbox
import com.docintel.document.repository.ChunkRepository
import com.docintel.document.repository.DataSourceRepository
import com.docintel.document.repository.DeletionTaskRepository
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.IngestCheckpointRepository
import com.docintel.document.sse.DocumentStatusEvent
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** An upload asked for an ACL other than the one the same, already stored content has. */
class AclConflictException(val documentId: UUID) : RuntimeException("Document $documentId is stored with another ACL")

@Service
class DocumentService(
    private val documentRepository: DocumentRepository,
    private val dataSourceRepository: DataSourceRepository,
    private val chunkRepository: ChunkRepository,
    private val deletionTaskRepository: DeletionTaskRepository,
    private val storageService: StorageService,
    private val vectorStoreClient: VectorStoreClient,
    private val outbox: DocumentOutbox,
    private val eventPublisher: ApplicationEventPublisher,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
    private val documentQuota: DocumentQuota,
    private val checkpoints: IngestCheckpointRepository,
) {
    private val logger = LoggerFactory.getLogger(DocumentService::class.java)

    companion object {
        /** Where the domain hint asked for with an upload or a reprocess is kept. */
        const val DOMAIN_HINT_KEY = "domain_hint"
        /** Maximum IDs fetched in a single cleanup snapshot. Protects memory on huge tenants. */
        const val MAX_SNAPSHOT_IDS = 10_000

        /** Documents marked per query when a whole tenant is deleted. */
        const val DELETE_ALL_PAGE_SIZE = 200

        /** A running ingestion's stale window is restarted at most this often. */
        val HEARTBEAT_INTERVAL: Duration = Duration.ofSeconds(30)

        /**
         * Derive a deterministic UUID and full content hash from SHA-256(tenantId + fileBytes).
         *
         * UUID uses the first 16 bytes of the digest (128-bit space; effectively collision-free).
         * The full 64-char hex digest is returned separately and stored in content_hash
         * for observability and secondary dedup lookups.
         *
         * @return Pair(documentId UUID, contentHash 64-char hex string)
         */
        fun computeContentId(tenantId: String, fileBytes: ByteArray): Pair<UUID, String> {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(tenantId.toByteArray(Charsets.UTF_8))
            digest.update(fileBytes)
            val hash = digest.digest()
            val hex = hash.joinToString("") { "%02x".format(it) }
            val uuid = uuidFromHashBytes(hash)
            return Pair(uuid, hex)
        }

        /**
         * Reconstruct a document UUID from its 64-char content_hash hex string.
         * Used by from-path endpoint where the hash is provided by the data-loader.
         */
        fun uuidFromContentHash(contentHash: String): UUID {
            require(contentHash.length >= 32) { "content_hash must be at least 32 hex chars" }
            val bytes = ByteArray(16) { i ->
                ((Character.digit(contentHash[i * 2], 16) shl 4) + Character.digit(contentHash[i * 2 + 1], 16)).toByte()
            }
            return uuidFromHashBytes(bytes)
        }

        private fun uuidFromHashBytes(hash: ByteArray): UUID = UUID(
            ByteBuffer.wrap(hash, 0, 8).long,
            ByteBuffer.wrap(hash, 8, 8).long
        )
    }

    /**
     * Store an uploaded file, register its document and queue it for ingestion.
     *
     * The object-store PUT runs before the transaction, never inside it: no database
     * transaction or row lock is held across the remote call. Registering and queueing are then
     * one transaction, so the document is never saved without its `documents.ready` event. If
     * that transaction fails, the object stays behind at its content-addressed key; the same
     * upload overwrites it and deleting the document removes it.
     *
     * Same content again (the id is its hash):
     *  - PENDING, PROCESSING, COMPLETED → the existing document, second value true (duplicate)
     *  - FAILED, DELETING → the upload starts the document over (see [register])
     *
     * [acl] is what the uploader asked for, already checked against who they are; null when
     * the upload named none. A duplicate keeps the ACL it has: an upload asking for another
     * one is refused ([AclConflictException]) and never answered as if it had been applied.
     * A FAILED or DELETING document started over takes the ACL asked for only from an
     * [uploader] its stored ACL lets read it: holding the bytes of a document is no right to
     * lower its classification.
     *
     * An upload that adds a document (a new one, or a DELETING one started over) is refused
     * with [DocumentQuotaExceededException] when the tenant holds its quota of documents: looked
     * at before the PUT, so a refusal usually stores nothing, and decided under the tenant's quota
     * lock in the registering transaction. A duplicate, or a FAILED document started over, is
     * counted already and never refused for the quota.
     *
     * A file of a type uploads may not have is refused first ([UnsupportedFileTypeException]).
     */
    fun uploadDocument(
        file: MultipartFile,
        tenantId: String,
        metadata: Map<String, String> = emptyMap(),
        domainHint: String = "auto",
        acl: DocumentAcl? = null,
        uploader: AclSubject? = null,
    ): Pair<DocumentResponse, Boolean> {
        // First: a file of another type is not read, not answered as a duplicate, not stored.
        StorageService.validateFileExtension(file.originalFilename)
        val fileBytes = file.bytes
        val (documentId, contentHash) = computeContentId(tenantId, fileBytes)

        // Unlocked look first, so a duplicate costs no PUT. Decided again under the lock below.
        val known = documentRepository.findByIdAndTenantId(documentId, tenantId)
        if (known != null) {
            if (known.status !in DocumentLifecycle.RESTARTED_BY_UPLOAD) {
                refuseAnotherAcl(known, acl, uploader)
                logger.info("Dedup hit ({}): document_id={} tenant={}", known.status, documentId, tenantId)
                return Pair(known.toResponse(), true)
            }
            // Refused before the PUT, so a refusal leaves no object behind.
            refuseStartingOver(known, acl, uploader)
        }
        // Read whenever the upload may add a document: a FAILED row seen here can be DELETING
        // by the time the row is locked. Redis is a remote call: never inside the transaction.
        val quota = documentQuota.limitOf(tenantId)
        if (quota != null && (known == null || known.status == ProcessingStatus.DELETING)) {
            documentQuota.refuseIfFull(tenantId, quota, underLock = false)
        }

        // Object-store PUT is idempotent for content-addressable keys.
        val filePath = storageService.storeFile(file, tenantId, contentHash)
        val safeFilename = java.nio.file.Paths.get(file.originalFilename ?: "unknown").fileName.toString()

        return transactions.execute {
            // The tenant's quota lock before the row lock, the only order anything takes them in.
            // An upload of the same content that held it first has committed its row by now, and
            // this one is answered as a duplicate, not counted against the quota.
            if (quota != null) documentQuota.lock(tenantId)
            val existing = documentRepository.findForUpdate(documentId, tenantId)
            if (existing != null && existing.status !in DocumentLifecycle.RESTARTED_BY_UPLOAD) {
                // Another upload of the same content got here while this one was storing the file.
                refuseAnotherAcl(existing, acl, uploader)
                logger.info("Dedup hit ({}): document_id={} tenant={}", existing.status, documentId, tenantId)
                return@execute Pair(existing.toResponse(), true)
            }
            if (existing != null) refuseStartingOver(existing, acl, uploader)
            if (quota != null && (existing == null || existing.status == ProcessingStatus.DELETING)) {
                documentQuota.refuseIfFull(tenantId, quota, underLock = true)
            }
            register(
                existing,
                NewDocument(
                    id = documentId,
                    tenantId = tenantId,
                    filename = safeFilename,
                    contentType = file.contentType,
                    fileSize = file.size,
                    filePath = filePath,
                    metadata = metadata,
                    contentHash = contentHash,
                    dataSourceId = null,
                    acl = acl,
                ),
            )
            processDocument(documentId, tenantId, domainHint)
            Pair(documentRepository.findByIdAndTenantId(documentId, tenantId)!!.toResponse(), false)
        }!!
    }

    /** What an upload knows about the document it registers. */
    private data class NewDocument(
        val id: UUID,
        val tenantId: String,
        val filename: String,
        val contentType: String?,
        val fileSize: Long,
        val filePath: String,
        val metadata: Map<String, String>,
        val contentHash: String,
        val dataSourceId: UUID?,
        /** Null when the upload named none: a new document gets the default, one started over keeps its own. */
        val acl: DocumentAcl? = null,
    )

    /** The same content is stored already; it keeps its ACL, so asking for another is an error. */
    private fun refuseAnotherAcl(stored: Document, requested: DocumentAcl?, uploader: AclSubject?) {
        if (requested != null && requested != stored.acl) throw AclConflictException(stored.id)
        // Holding the bytes is no right to the stored document: an uploader its ACL shuts out
        // is not handed it (its name, status, ACL) as "already there". Uploads without an
        // identity are the service's own (from-path) and are not answered to a user.
        if (uploader != null && !stored.acl.permits(uploader)) throw AclConflictException(stored.id)
    }

    /**
     * A FAILED or DELETING document is started over by an upload: an uploader the stored ACL
     * shuts out neither changes it nor is handed the document, and a caller without identity
     * keeps the ACL as it is.
     */
    private fun refuseStartingOver(stored: Document, requested: DocumentAcl?, uploader: AclSubject?) {
        val shutOut = uploader != null && !stored.acl.permits(uploader)
        val changesWithoutIdentity = uploader == null && requested != null && requested != stored.acl
        if (shutOut || changesWithoutIdentity) throw AclConflictException(stored.id)
    }

    /**
     * Save an uploaded document as PENDING: a new row, or the [existing] one started over.
     *
     * The id is the content hash, so uploading the same bytes again finds the same row. Starting
     * over is allowed from FAILED and DELETING only (the caller checked, holding the row lock),
     * and changes the loaded row in place: a second instance with the same id would carry no
     * version and overwrite whatever happened to the row since it was read.
     */
    private fun register(existing: Document?, upload: NewDocument): Document {
        val now = clock.instant()
        if (existing == null) {
            return documentRepository.save(
                Document(
                    id = upload.id,
                    tenantId = upload.tenantId,
                    filename = upload.filename,
                    contentType = upload.contentType,
                    fileSize = upload.fileSize,
                    filePath = upload.filePath,
                    status = ProcessingStatus.PENDING,
                    metadata = upload.metadata,
                    contentHash = upload.contentHash,
                    dataSourceId = upload.dataSourceId,
                    createdAt = now,
                    updatedAt = now,
                ).also { it.acl = upload.acl ?: DocumentAcl.DEFAULT }
            )
        }

        // DELETING: a deletion is queued for this id. Void it first, or it would later destroy
        // the vectors and rows of the document this upload brings back.
        cancelQueuedDeletion(existing.status, upload.id, upload.tenantId)
        logger.info("Re-processing {} document: document_id={} tenant={}", existing.status, upload.id, upload.tenantId)
        existing.apply {
            filename = upload.filename
            contentType = upload.contentType
            fileSize = upload.fileSize
            filePath = upload.filePath
            metadata = upload.metadata
            dataSourceId = upload.dataSourceId
            status = ProcessingStatus.PENDING
            chunkCount = 0
            errorMessage = null
            ingestAttempts = 0
            updatedAt = now
        }
        // An upload that names no ACL never widens the one the document had.
        upload.acl?.let { existing.acl = it }
        return documentRepository.save(existing)
    }

    /**
     * Void any queued deletion for [documentId] before a re-upload resurrects it.
     * Only relevant when the existing row is DELETING (FAILED rows never queued one).
     */
    private fun cancelQueuedDeletion(status: ProcessingStatus, documentId: UUID, tenantId: String) {
        if (status != ProcessingStatus.DELETING) return
        val cancelled = deletionTaskRepository.cancelPendingForDocument(documentId, tenantId)
        if (cancelled > 0) {
            logger.info(
                "Cancelled {} queued deletion task(s) for re-uploaded document {} (tenant={})",
                cancelled, documentId, tenantId
            )
        }
    }

    /**
     * Register a document that already exists in the object store at its content-addressable key.
     *
     * Called internally by data-loader after it has uploaded file bytes. The document_id
     * is derived from content_hash (same algorithm as uploadDocument) so dedup is automatic.
     */
    @Transactional
    fun registerFromPath(request: FromPathRequest, tenantId: String): Pair<DocumentResponse, Boolean> {
        val documentId = uuidFromContentHash(request.contentHash)

        val existing = documentRepository.findForUpdate(documentId, tenantId)
        if (existing != null && existing.status !in DocumentLifecycle.RESTARTED_BY_UPLOAD) {
            logger.info("Dedup hit ({}) from-path: document_id={} tenant={}", existing.status, documentId, tenantId)
            return Pair(existing.toResponse(), true)
        }

        val saved = register(
            existing,
            NewDocument(
                id = documentId,
                tenantId = tenantId,
                filename = request.filename,
                contentType = request.contentType,
                fileSize = request.fileSize,
                filePath = request.objectPath,
                metadata = request.metadata,
                contentHash = request.contentHash,
                dataSourceId = request.dataSourceId,
            ),
        )
        // Queued in the same transaction as the registration: never one without the other.
        processDocument(saved.id, tenantId, request.domainHint)
        return Pair(documentRepository.findByIdAndTenantId(documentId, tenantId)!!.toResponse(), false)
    }

    /**
     * Queue a document for ingestion: move it to PROCESSING and store its `documents.ready`
     * event in the outbox, in one transaction (the caller's, when there is one). The relay puts
     * the event on the stream after the commit; if Redis is down the event waits there and the
     * document stays PROCESSING.
     *
     * Nothing is queued when the move is refused (the document was deleted or has finished).
     *
     * Without a [domainHint] the event carries the one stored with the document
     * (`metadata.domain_hint`, `auto` if none): what the sweeper wants, which queues a run
     * again and must not replace a stored hint. The HTTP upload and a reprocess store theirs;
     * a document registered from a path does not, and is queued again with `auto`.
     */
    fun processDocument(
        documentId: UUID,
        tenantId: String,
        domainHint: String? = null
    ): ProcessingResult = transactions.execute {
        documentRepository.findByIdAndTenantId(documentId, tenantId)
            ?: throw IllegalArgumentException("Document not found: $documentId")
        if (!markDocumentProcessing(documentId, tenantId)) {
            val current = documentRepository.findByIdAndTenantId(documentId, tenantId)?.status ?: ProcessingStatus.DELETING
            logger.info("Not queued for ingestion, document is {}: document_id={} tenant={}", current, documentId, tenantId)
            return@execute ProcessingResult(documentId = documentId, chunkCount = 0, status = current)
        }
        // The event is built from the row as it is after the move, which decides the attempt:
        // a new run's id, or the one a run in progress has. The move also waited for a
        // reprocess that was changing the stored hint, so what was read before it may be old.
        val doc = documentRepository.findByIdAndTenantId(documentId, tenantId)
            ?: throw IllegalStateException("Document gone after it was queued: $documentId")
        val hint = domainHint ?: doc.metadata[DOMAIN_HINT_KEY]
        val event = DocumentReadyEvent(
            documentId = documentId.toString(),
            tenantId   = tenantId,
            bucket     = StorageService.bucketFor(tenantId),
            objectPath = doc.filePath,
            filename   = doc.filename,
            domainHint = if (hint.isNullOrBlank()) "auto" else hint,
            metadata   = doc.metadata.mapValues { it.value },
            attemptId  = doc.ingestAttemptId?.toString(),
            acl        = doc.acl.toDto(),
        )
        outbox.documentReady(event)
        logger.info("Queued for ingestion: document_id={} tenant={} file={}", documentId, tenantId, event.filename)
        ProcessingResult(documentId = documentId, chunkCount = 0, status = ProcessingStatus.PROCESSING)
    }!!

    /**
     * Ingest a document again, on request: a new run, whatever the document was doing. Under
     * the row lock its attempts are reset and the attempt id of the run it had is dropped, so
     * the queueing that follows gives it a new one and the earlier run's result no longer
     * applies (it may have been started with another domain hint). The hint asked for is
     * stored with the document, so the sweeper queues the new run again with it. A finished or
     * failed document goes through PENDING, as after an upload; an unfinished one stays where
     * it is. One being deleted is left alone.
     */
    fun reprocessDocument(documentId: UUID, tenantId: String, domainHint: String = "auto"): ProcessingResult =
        reprocess(documentId, tenantId, domainHint, reader = null)
            ?: throw IllegalArgumentException("Document not found: $documentId")

    /** Null when the document is not there for this reader. */
    fun reprocessDocument(documentId: UUID, tenantId: String, domainHint: String, reader: AclSubject): ProcessingResult? =
        reprocess(documentId, tenantId, domainHint, reader)

    /** The ACL is checked on the locked row, the one the run is started for. */
    private fun reprocess(documentId: UUID, tenantId: String, domainHint: String, reader: AclSubject?): ProcessingResult? =
        transactions.execute {
            val doc = documentRepository.findForUpdate(documentId, tenantId) ?: return@execute null
            if (reader != null && !doc.acl.permits(reader)) return@execute null
            if (doc.status in DocumentLifecycle.STARTED_BY_REPROCESS) {
                if (doc.status in DocumentLifecycle.REPROCESSABLE) doc.status = ProcessingStatus.PENDING
                // As an upload stores it: only a hint that is one. `auto` removes an earlier one.
                doc.metadata = if (domainHint.isBlank() || domainHint == "auto") doc.metadata - DOMAIN_HINT_KEY
                               else doc.metadata + (DOMAIN_HINT_KEY to domainHint)
                doc.errorMessage = null
                doc.ingestAttempts = 0
                doc.ingestAttemptId = null
                doc.updatedAt = clock.instant()
                documentRepository.save(doc)
            }
            processDocument(documentId, tenantId, domainHint)
        }

    // ---- Status transitions -------------------------------------------------------------------
    //
    // Each returns whether the document moved. It does not when the document is gone or in a
    // status the move may not start from (domain/DocumentLifecycle): the late writer loses, the
    // row and the event stream stay as they were.

    /**
     * PENDING or PROCESSING → PROCESSING: queued for ingestion, one more queueing counted.
     * From PENDING a run starts under a new attempt id and results of earlier runs no longer
     * apply; a document already PROCESSING keeps its id (`documents.ingest_attempt_id`) unless
     * [reprocessDocument] dropped it.
     */
    @Transactional
    fun markDocumentProcessing(documentId: UUID, tenantId: String): Boolean {
        val moved = documentRepository.markProcessing(
            documentId, tenantId, DocumentLifecycle.allowedFrom(ProcessingStatus.PROCESSING), clock.instant(), UUID.randomUUID()
        ) == 1
        return announce(moved, documentId, tenantId, ProcessingStatus.PROCESSING, "Processing")
    }

    /**
     * PROCESSING → COMPLETED. An `ingestion.complete` for a deleted document changes nothing.
     *
     * With [attemptId] (what `ingestion.complete` echoes) the move happens only if that is the
     * run the document waits for: the result of a run from before the document was uploaded
     * again or reprocessed describes an ingestion that is being repeated, and applying it would
     * report the document finished while the new run still writes its vectors. A silent run
     * queued again by the sweeper is the same run, so a result of either queueing applies.
     * Without an attempt (a producer that predates the field) the status alone decides.
     */
    @Transactional
    fun markDocumentCompleted(documentId: UUID, tenantId: String, chunkCount: Int, attemptId: UUID? = null): Boolean {
        val from = DocumentLifecycle.allowedFrom(ProcessingStatus.COMPLETED)
        val moved = if (attemptId == null) {
            documentRepository.markCompleted(documentId, tenantId, chunkCount, from, clock.instant())
        } else {
            documentRepository.markCompletedForAttempt(documentId, tenantId, chunkCount, from, clock.instant(), attemptId)
        } == 1
        // A second queueing of the run that has not been published yet (the sweeper, while
        // the first was slow) would ingest a finished document again.
        if (moved) outbox.discardFor(documentId, tenantId)
        // A finished run is never continued.
        if (moved) checkpoints.deleteOfDocument(documentId)
        return announce(moved, documentId, tenantId, ProcessingStatus.COMPLETED, "Indexed", chunkCount = chunkCount)
    }

    /** PENDING or PROCESSING → FAILED. [attemptId] as in [markDocumentCompleted]. */
    @Transactional
    fun markDocumentFailed(documentId: UUID, tenantId: String, message: String?, attemptId: UUID? = null): Boolean {
        val from = DocumentLifecycle.allowedFrom(ProcessingStatus.FAILED)
        val moved = if (attemptId == null) {
            documentRepository.markFailed(documentId, tenantId, message, from, clock.instant())
        } else {
            documentRepository.markFailedForAttempt(documentId, tenantId, message, from, clock.instant(), attemptId)
        } == 1
        if (moved) checkpoints.deleteOfDocument(documentId)
        return announce(moved, documentId, tenantId, ProcessingStatus.FAILED, "Failed", errorMessage = message)
    }

    /** Tell the tenant's event stream about a move that happened; log one that did not. */
    private fun announce(
        moved: Boolean,
        documentId: UUID,
        tenantId: String,
        status: ProcessingStatus,
        stage: String,
        chunkCount: Int = 0,
        errorMessage: String? = null,
    ): Boolean {
        if (!moved) {
            logger.debug("Document {} (tenant={}) not moved to {}: gone or not in a status to move from", documentId, tenantId, status)
            return false
        }
        val document = documentRepository.findByIdAndTenantId(documentId, tenantId)
        eventPublisher.publishEvent(DocumentStatusEvent(
            documentId   = documentId.toString(),
            tenantId     = tenantId,
            status       = status.name,
            stage        = stage,
            filename     = document?.filename.orEmpty(),
            chunkCount   = chunkCount,
            errorMessage = errorMessage,
            acl          = document?.acl,
        ))
        return true
    }

    /**
     * A sign of life from a running ingestion: restarts the stale window so the sweeper does not
     * queue the document a second time while it is still being worked on.
     */
    @Transactional
    fun recordIngestionProgress(documentId: UUID, tenantId: String) {
        val now = clock.instant()
        documentRepository.touchProcessing(documentId, tenantId, now, now.minus(HEARTBEAT_INTERVAL))
    }

    @Transactional(readOnly = true)
    fun listInFlight(tenantId: String): List<Document> =
        documentRepository.findByTenantIdAndStatusIn(
            tenantId, listOf(ProcessingStatus.PENDING, ProcessingStatus.PROCESSING)
        )

    // ---- Reads on behalf of a caller -------------------------------------------------------
    //
    // What a user asks for goes through these: a document its ACL does not let the reader read
    // is, to that reader, not there (docs/contracts/document-acl.md). The methods without a
    // reader are for the service's own work (ingestion runs, deletion tasks, tenant removal).

    /** The ACL of a document, for a publisher that has only its id. */
    fun aclOf(id: UUID, tenantId: String): DocumentAcl? =
        documentRepository.findByIdAndTenantId(id, tenantId)?.acl

    /** The document as [reader] may see it: loaded once, so the row checked is the row answered. */
    private fun readableDocument(id: UUID, tenantId: String, reader: AclSubject): Document? =
        documentRepository.findByIdAndTenantId(id, tenantId)?.takeIf { it.acl.permits(reader) }

    fun listInFlight(tenantId: String, reader: AclSubject): List<Document> =
        listInFlight(tenantId).filter { it.acl.permits(reader) }

    fun getDocument(id: UUID, tenantId: String, includeChunks: Boolean, reader: AclSubject): DocumentDetailResponse? =
        readableDocument(id, tenantId, reader)?.let { detail(it, includeChunks) }

    /** Null when the document is not there for this reader. */
    fun getDocumentChunks(documentId: UUID, tenantId: String, reader: AclSubject): List<ChunkResponse>? =
        readableDocument(documentId, tenantId, reader)?.let { chunksOf(it.id) }

    /** False when the document is not there for this reader: nobody deletes what they may not read. */
    @Transactional
    fun markForDeletion(id: UUID, tenantId: String, reader: AclSubject): Boolean =
        queueDeletion(id, tenantId, reader)

    fun listDocuments(
        tenantId: String,
        status: ProcessingStatus?,
        pageable: Pageable,
        reader: AclSubject,
    ): Page<DocumentResponse> {
        // DELETING is an internal state; never expose it to callers.
        val readable = reader.readableClassifications
        if (status == ProcessingStatus.DELETING || readable.isEmpty()) {
            return org.springframework.data.domain.Page.empty(pageable)
        }
        val statuses = if (status != null) listOf(status) else ProcessingStatus.entries - ProcessingStatus.DELETING
        return documentRepository
            .findReadable(tenantId, statuses, readable, reader.role.orEmpty(), reader.userId.orEmpty(), pageable)
            .map { it.toResponse() }
    }

    fun getDocument(id: UUID, tenantId: String, includeChunks: Boolean = false): DocumentDetailResponse? {
        val document = documentRepository.findByIdAndTenantId(id, tenantId) ?: return null
        return detail(document, includeChunks)
    }

    private fun detail(document: Document, includeChunks: Boolean): DocumentDetailResponse =
        document.toDetailResponse(if (includeChunks) chunksOf(document.id) else null)

    private fun chunksOf(documentId: UUID): List<ChunkResponse> =
        chunkRepository.findByDocumentIdOrderByChunkIndex(documentId).map { it.toResponse() }

    fun listDocuments(
        tenantId: String,
        status: ProcessingStatus? = null,
        pageable: Pageable
    ): Page<DocumentResponse> {
        // DELETING is an internal state; never expose it to callers.
        if (status == ProcessingStatus.DELETING) return org.springframework.data.domain.Page.empty(pageable)
        val page = if (status != null) {
            documentRepository.findByTenantIdAndStatus(tenantId, status, pageable)
        } else {
            documentRepository.findByTenantIdAndStatusNot(tenantId, ProcessingStatus.DELETING, pageable)
        }
        return page.map { it.toResponse() }
    }

    /**
     * Mark a document for async deletion.
     *
     * Atomically sets status=DELETING and inserts a [DeletionTask] outbox record.
     * [DeletionTaskWorker] will asynchronously clean up Qdrant vectors, object-store files,
     * and finally the PG rows. Returns false if the document does not exist.
     */
    @Transactional
    fun markForDeletion(id: UUID, tenantId: String): Boolean = queueDeletion(id, tenantId, reader = null)

    /** With a [reader], the ACL is checked on the locked row, the one that is then deleted. */
    private fun queueDeletion(id: UUID, tenantId: String, reader: AclSubject?): Boolean {
        val doc = documentRepository.findForUpdate(id, tenantId) ?: return false
        if (reader != null && !doc.acl.permits(reader)) return false
        if (!DocumentLifecycle.canMove(doc.status, ProcessingStatus.DELETING)) return true  // already queued
        val now = clock.instant()
        doc.status = ProcessingStatus.DELETING
        doc.updatedAt = now
        documentRepository.save(doc)
        deletionTaskRepository.save(
            DeletionTask(tenantId = tenantId, documentId = id, filePath = doc.filePath, createdAt = now)
        )
        // Not on the stream yet: then it never needs to be.
        outbox.discardFor(id, tenantId)
        logger.info("Document {} (tenant={}) queued for deletion", id, tenantId)
        return true
    }

    @Transactional(readOnly = true)
    fun documentExistsForTenant(id: UUID, tenantId: String): Boolean =
        documentRepository.findByIdAndTenantId(id, tenantId) != null

    fun getDocumentChunks(documentId: UUID, tenantId: String): List<ChunkResponse> {
        documentRepository.findByIdAndTenantId(documentId, tenantId)
            ?: throw IllegalArgumentException("Document not found")
        return chunksOf(documentId)
    }

    /**
     * Mark all documents for a tenant for async deletion.
     *
     * Optimistically drops the entire Qdrant collection (fast path). Then marks each
     * document DELETING and inserts a [DeletionTask] with [DeletionTask.qdrantDone]
     * set based on whether the Qdrant collection drop succeeded.
     * [DeletionTaskWorker] then handles per-document object-store cleanup and PG removal.
     *
     * Not a suspending function on purpose: the tenant of the request lives in a thread-local
     * that the datasource reads for row-level security. After a suspension the work resumed on
     * another thread without it, matched no row and marked nothing, with the vectors already
     * gone. The remote call blocks this thread instead, and is over before the transactions
     * that mark the rows start.
     */
    fun deleteAllDocuments(tenantId: String): Int {
        val qdrantDone = try {
            runBlocking { vectorStoreClient.deleteTenantVectors(tenantId) }
        } catch (e: Exception) {
            logger.warn("Failed to delete Qdrant collection for tenant {}: {}", tenantId, e.message)
            false
        }
        // One transaction per page, through the template (a call from inside this class bypasses
        // the @Transactional proxy): a tenant with many documents does not keep every row locked,
        // and its ingestion results waiting, until the last page. Each page is complete in
        // itself: its rows are DELETING and have their task, so a failure half-way leaves
        // nothing half-marked and a second call carries on.
        var count = 0
        while (true) {
            val marked = transactions.execute { markPageForDeletion(tenantId, qdrantAlreadyDeleted = qdrantDone) }!!
            if (marked == 0) break
            count += marked
        }
        logger.info("Queued {} documents for deletion for tenant={} (qdrantCollectionDropped={})", count, tenantId, qdrantDone)
        return count
    }

    /**
     * What admin-service asks for while it deletes a tenant: every document queued for deletion
     * ([deleteAllDocuments]), and, once no document row is left, the tenant's data sources
     * removed. Returns how many document rows remain; rows go when [DeletionTaskWorker] has
     * removed their vectors and objects, so the caller repeats the call until it returns 0.
     * After that nothing in the documents schema refers to the tenant row.
     */
    fun purgeTenant(tenantId: String): Long {
        deleteAllDocuments(tenantId)
        return transactions.execute {
            val remaining = documentRepository.countByTenantId(tenantId)
            if (remaining == 0L) {
                val sources = dataSourceRepository.deleteByTenantId(tenantId)
                if (sources > 0) logger.info("Removed {} data source(s) of tenant={}", sources, tenantId)
            }
            remaining
        }!!
    }

    /** Runs in the caller's transaction: the rows it reads stay locked until that commits. */
    private fun markPageForDeletion(tenantId: String, qdrantAlreadyDeleted: Boolean): Int {
        val now = clock.instant()
        // Always the first page: the rows of the previous one are DELETING and no longer match.
        val page = documentRepository.findForUpdateByTenantIdAndStatusNot(
            tenantId, ProcessingStatus.DELETING, PageRequest.of(0, DELETE_ALL_PAGE_SIZE)
        )
        if (page.isEmpty()) return 0
        val tasks = page.map { doc ->
            doc.status = ProcessingStatus.DELETING
            doc.updatedAt = now
            DeletionTask(
                tenantId = tenantId,
                documentId = doc.id,
                filePath = doc.filePath,
                qdrantDone = qdrantAlreadyDeleted,
                createdAt = now,
            )
        }
        documentRepository.saveAllAndFlush(page)
        deletionTaskRepository.saveAll(tasks)
        outbox.discardForAll(page.map { it.id }, tenantId)
        return page.size
    }

    // ==========================================================================
    // Cleanup — filter-based preview and ID snapshot (used by CleanupJobService)
    // ==========================================================================

    /** The number of the tenant's documents matching [filters] that [reader] may read. */
    @Transactional(readOnly = true)
    fun previewCleanup(tenantId: String, filters: CleanupFiltersRequest, reader: AclSubject): Long {
        val spec = DocumentSpecifications.fromFilters(tenantId, filters, reader)
        return documentRepository.count(spec)
    }

    /**
     * Snapshot the IDs of documents matching [filters] that [reader] may read.
     * Paginates through the result to cap memory usage at [MAX_SNAPSHOT_IDS].
     * The snapshot is stable: subsequent uploads won't appear in this job's work set.
     */
    @Transactional(readOnly = true)
    fun snapshotMatchingIds(tenantId: String, filters: CleanupFiltersRequest, reader: AclSubject): List<UUID> {
        val spec = DocumentSpecifications.fromFilters(tenantId, filters, reader)
        val ids = mutableListOf<UUID>()
        val batchSize = 500
        val sort = Sort.by(Sort.Direction.ASC, "createdAt")
        var page = 0
        while (ids.size < MAX_SNAPSHOT_IDS) {
            val batch = documentRepository.findAll(spec, PageRequest.of(page++, batchSize, sort))
            ids.addAll(batch.content.map { it.id })
            if (!batch.hasNext()) break
        }
        return ids.take(MAX_SNAPSHOT_IDS)
    }

    // ==========================================================================
    // Chunk bulk persist — called by ingestion-service instead of direct DB write
    // ==========================================================================

    /**
     * Whether [attemptId] is the ingestion run the document waits for (or was finished by).
     * Unlocked: an answer that was true when it was read.
     */
    @Transactional(readOnly = true)
    fun isCurrentIngestRun(documentId: UUID, tenantId: String, attemptId: UUID): Boolean =
        documentRepository.findByIdAndTenantId(documentId, tenantId)
            .let { DocumentLifecycle.ownsWrites(it?.status, it?.ingestAttemptId, attemptId) }

    /**
     * Replace the document's chunks by those of run [attemptId] (text path: the whole set in
     * one call, so a second delivery of the run replaces it whole as well). See [writeChunks]
     * for when the run is refused. The status is not touched: [IngestionCompleteConsumer]
     * alone finishes a document.
     */
    @Transactional
    fun bulkPersistChunks(
        documentId: UUID,
        tenantId: String,
        attemptId: UUID,
        requests: List<ChunkPersistRequest>,
    ): ChunkWrite = writeChunks(documentId, tenantId, attemptId, requests) {
        chunkRepository.deleteByDocumentId(documentId)
    }

    /**
     * Add one shard's chunks of run [attemptId] (sharded PDF path). Every call first removes
     * the chunks other runs left, and only those: a second delivery of the same run, on
     * another instance or after a restart, must not remove the shards the first one wrote.
     * An empty shard is a valid call: it removes the other runs' chunks and adds none.
     */
    @Transactional
    fun appendChunks(
        documentId: UUID,
        tenantId: String,
        attemptId: UUID,
        requests: List<ChunkPersistRequest>,
    ): ChunkWrite = writeChunks(documentId, tenantId, attemptId, requests) {
        chunkRepository.deleteOfOtherRuns(documentId, attemptId.toString())
    }

    /**
     * Chunks are written only by the run the document waits for. The row lock is the one a
     * reprocess, an upload and a delete take: a write that passed the check commits before any
     * of them moves the document on, and the next run's first write then removes it. Without
     * the lock a superseded run's chunks could land after that removal and stay.
     */
    private fun writeChunks(
        documentId: UUID,
        tenantId: String,
        attemptId: UUID,
        requests: List<ChunkPersistRequest>,
        removeFirst: () -> Unit,
    ): ChunkWrite {
        val doc = documentRepository.findForUpdate(documentId, tenantId)
        if (!DocumentLifecycle.ownsWrites(doc?.status, doc?.ingestAttemptId, attemptId)) {
            logger.info(
                "Chunks of run {} refused for document {} (tenant={}): status={}, waits for {}",
                attemptId, documentId, tenantId, doc?.status, doc?.ingestAttemptId,
            )
            return ChunkWrite.Superseded
        }

        removeFirst()

        val now = clock.instant()
        chunkRepository.saveAll(requests.map { req ->
            Chunk(
                id          = req.chunkId,
                documentId  = documentId,
                tenantId    = tenantId,
                content     = req.content,
                chunkIndex  = req.chunkIndex,
                startChar   = req.startChar,
                endChar     = req.endChar,
                tokenCount  = req.tokenCount,
                metadata    = req.metadata,
                createdAt   = now,
            )
        })

        logger.debug("Saved {} chunks of run {} for document {} (tenant={})",
            requests.size, attemptId, documentId, tenantId)
        return ChunkWrite.Saved(requests.size)
    }

    // ==========================================================================
    // DataSource lifecycle
    // ==========================================================================

    @Transactional
    fun createDataSource(tenantId: String, request: DataSourceRequest): DataSourceResponse {
        val dataSource = DataSource(
            id = UUID.randomUUID(),
            tenantId = tenantId,
            sourceType = request.sourceType,
            sourceConfig = request.sourceConfig,
            status = DataSourceStatus.LOADING,
            createdAt = clock.instant(),
        )
        return dataSourceRepository.save(dataSource).toResponse()
    }

    @Transactional
    fun completeDataSource(id: UUID, tenantId: String, documentCount: Int): DataSourceResponse {
        val dataSource = dataSourceRepository.findByIdAndTenantId(id, tenantId)
            ?: throw IllegalArgumentException("DataSource not found: $id")
        dataSource.status = DataSourceStatus.COMPLETED
        dataSource.documentCount = documentCount
        dataSource.completedAt = clock.instant()
        return dataSourceRepository.save(dataSource).toResponse()
    }

    @Transactional
    fun failDataSource(id: UUID, tenantId: String): DataSourceResponse {
        val dataSource = dataSourceRepository.findByIdAndTenantId(id, tenantId)
            ?: throw IllegalArgumentException("DataSource not found: $id")
        dataSource.status = DataSourceStatus.FAILED
        dataSource.completedAt = clock.instant()
        return dataSourceRepository.save(dataSource).toResponse()
    }

    @Transactional(readOnly = true)
    fun getDataSource(id: UUID, tenantId: String): DataSourceResponse? =
        dataSourceRepository.findByIdAndTenantId(id, tenantId)?.toResponse()

    @Transactional(readOnly = true)
    fun listDataSources(tenantId: String): List<DataSourceResponse> =
        dataSourceRepository.findByTenantId(tenantId).map { it.toResponse() }

    fun getStats(tenantId: String): DocumentStatsResponse {
        val byStatus = documentRepository.countByStatusForTenant(tenantId)
            .associate { row -> (row[0] as ProcessingStatus).name to (row[1] as Long) }
        val byDomain = documentRepository.countByDomainForTenant(tenantId)
            .associate { row -> row[0].toString() to (row[1] as Number).toLong() }
        val bySource = documentRepository.countBySourceForTenant(tenantId)
            .associate { row -> row[0].toString() to (row[1] as Number).toLong() }
        val totalBytes = documentRepository.sumFileSizeForTenant(tenantId)
        val totalChunks = documentRepository.sumChunkCountForTenant(tenantId)
        val latestTs = documentRepository.findLatestCreatedAtForTenant(tenantId)
        val lastUploadedAt = latestTs?.toInstant()
        val totalDocuments = byStatus.values.sum()
        return DocumentStatsResponse(
            totalDocuments = totalDocuments,
            totalChunks = totalChunks,
            totalBytes = totalBytes,
            byStatus = byStatus,
            byDomain = byDomain,
            bySource = bySource,
            lastUploadedAt = lastUploadedAt,
        )
    }

    // ==========================================================================
    // Private mapping helpers
    // ==========================================================================

    private fun Document.toResponse() = DocumentResponse(
        id = id,
        filename = filename,
        contentType = contentType,
        fileSize = fileSize,
        chunkCount = chunkCount,
        status = status,
        metadata = metadata,
        acl = acl.toDto(),
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun DocumentAcl.toDto() = DocumentAclDto(classification.wire, allowedRoles, allowedUsers)

    private fun Document.toDetailResponse(chunks: List<ChunkResponse>?) = DocumentDetailResponse(
        id = id,
        filename = filename,
        contentType = contentType,
        fileSize = fileSize,
        chunkCount = chunkCount,
        status = status,
        metadata = metadata,
        acl = acl.toDto(),
        errorMessage = errorMessage,
        chunks = chunks,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun Chunk.toResponse() = ChunkResponse(
        id = id,
        chunkIndex = chunkIndex,
        content = content,
        startChar = startChar,
        endChar = endChar,
        tokenCount = tokenCount,
        metadata = metadata
    )

    private fun DataSource.toResponse() = DataSourceResponse(
        id = id,
        tenantId = tenantId,
        sourceType = sourceType,
        sourceConfig = sourceConfig,
        status = status,
        documentCount = documentCount,
        createdAt = createdAt,
        completedAt = completedAt
    )
}
