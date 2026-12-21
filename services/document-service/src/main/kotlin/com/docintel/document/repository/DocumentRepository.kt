package com.docintel.document.repository

import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Lock
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Repository
interface DocumentRepository : JpaRepository<Document, UUID>, JpaSpecificationExecutor<Document> {

    /** All non-DELETING documents for a tenant. Used for user-facing list endpoint. */
    fun findByTenantIdAndStatusNot(tenantId: String, excludedStatus: ProcessingStatus, pageable: Pageable): Page<Document>

    fun findByTenantIdAndStatusNot(tenantId: String, excludedStatus: ProcessingStatus): List<Document>

    fun findByTenantId(tenantId: String, pageable: Pageable): Page<Document>

    fun findByTenantId(tenantId: String): List<Document>

    fun findByTenantIdAndStatus(
        tenantId: String,
        status: ProcessingStatus,
        pageable: Pageable
    ): Page<Document>

    fun findByIdAndTenantId(id: UUID, tenantId: String): Document?

    /**
     * The tenant's documents in one of [statuses] that a reader may read: the rule of
     * [com.docintel.document.domain.DocumentAcl.permits] as a predicate, so a page holds
     * readable documents only and its total counts no others.
     *
     * [readable] are the classifications at or below the reader's clearance (never empty:
     * a reader without clearance is not asked about). [role] and [userId] are the empty
     * string for a caller that has none; no list can hold it (roles: the V12 constraint; users:
     * the user-id pattern an upload is checked against).
     */
    @Query(
        """
        SELECT d FROM Document d
        WHERE d.tenantId = :tenantId
          AND d.status IN :statuses
          AND d.classification IN :readable
          AND ((coalesce(array_length(d.allowedRoles), 0) = 0 AND coalesce(array_length(d.allowedUsers), 0) = 0)
               OR array_contains(d.allowedRoles, :role)
               OR array_contains(d.allowedUsers, :userId))
        """
    )
    fun findReadable(
        tenantId: String,
        statuses: Collection<ProcessingStatus>,
        readable: Collection<String>,
        role: String,
        userId: String,
        pageable: Pageable,
    ): Page<Document>

    /**
     * The document, with its row locked until the transaction ends. For read-modify-write
     * (upload over an existing row, marking for deletion): a concurrent guarded update waits,
     * then re-checks its status condition against what this transaction committed.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM Document d WHERE d.id = :id AND d.tenantId = :tenantId")
    fun findForUpdate(id: UUID, tenantId: String): Document?

    /** A page of the tenant's documents not yet being deleted, rows locked (see [findForUpdate]). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM Document d WHERE d.tenantId = :tenantId AND d.status <> :excluded ORDER BY d.id")
    fun findForUpdateByTenantIdAndStatusNot(tenantId: String, excluded: ProcessingStatus, pageable: Pageable): List<Document>

    // ---- Guarded status transitions (domain/DocumentLifecycle) --------------------------------
    //
    // Each is one UPDATE whose WHERE clause holds the statuses the move may start from, so the
    // check and the write cannot be separated by another writer. They return the number of rows
    // changed: 0 means the document is gone or in a status the move is not allowed from.

    /**
     * Queue for ingestion: counts the queueing and restarts the stale window. A document that
     * is started (from PENDING) gets [attemptId]; one already PROCESSING is the same run queued
     * again and keeps the id it has, so a result of either queueing still applies. A PROCESSING
     * document without an id (a reprocess dropped it) is started: it gets [attemptId].
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Document d SET d.status = com.docintel.document.entity.ProcessingStatus.PROCESSING, " +
        "d.ingestAttempts = d.ingestAttempts + 1, " +
        "d.ingestAttemptId = CASE WHEN d.status = com.docintel.document.entity.ProcessingStatus.PROCESSING " +
        "AND d.ingestAttemptId IS NOT NULL THEN d.ingestAttemptId ELSE :attemptId END, " +
        "d.updatedAt = :now, d.version = d.version + 1 " +
        "WHERE d.id = :id AND d.tenantId = :tenantId AND d.status IN :from"
    )
    fun markProcessing(id: UUID, tenantId: String, from: Collection<ProcessingStatus>, now: Instant, attemptId: UUID): Int

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Document d SET d.status = com.docintel.document.entity.ProcessingStatus.COMPLETED, " +
        "d.chunkCount = :chunkCount, d.errorMessage = NULL, d.updatedAt = :now, d.version = d.version + 1 " +
        "WHERE d.id = :id AND d.tenantId = :tenantId AND d.status IN :from"
    )
    fun markCompleted(id: UUID, tenantId: String, chunkCount: Int, from: Collection<ProcessingStatus>, now: Instant): Int

    /** [markCompleted], only if [attemptId] is the attempt the document is waiting for. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Document d SET d.status = com.docintel.document.entity.ProcessingStatus.COMPLETED, " +
        "d.chunkCount = :chunkCount, d.errorMessage = NULL, d.updatedAt = :now, d.version = d.version + 1 " +
        "WHERE d.id = :id AND d.tenantId = :tenantId AND d.status IN :from AND d.ingestAttemptId = :attemptId"
    )
    fun markCompletedForAttempt(
        id: UUID, tenantId: String, chunkCount: Int, from: Collection<ProcessingStatus>, now: Instant, attemptId: UUID,
    ): Int

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Document d SET d.status = com.docintel.document.entity.ProcessingStatus.FAILED, " +
        "d.errorMessage = :message, d.updatedAt = :now, d.version = d.version + 1 " +
        "WHERE d.id = :id AND d.tenantId = :tenantId AND d.status IN :from"
    )
    fun markFailed(id: UUID, tenantId: String, message: String?, from: Collection<ProcessingStatus>, now: Instant): Int

    /** [markFailed], only if [attemptId] is the attempt the document is waiting for. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Document d SET d.status = com.docintel.document.entity.ProcessingStatus.FAILED, " +
        "d.errorMessage = :message, d.updatedAt = :now, d.version = d.version + 1 " +
        "WHERE d.id = :id AND d.tenantId = :tenantId AND d.status IN :from AND d.ingestAttemptId = :attemptId"
    )
    fun markFailedForAttempt(
        id: UUID, tenantId: String, message: String?, from: Collection<ProcessingStatus>, now: Instant, attemptId: UUID,
    ): Int

    /**
     * Heartbeat of a running ingestion: restarts the stale window of a PROCESSING document, at
     * most once per [olderThan] interval so a burst of progress events is one write. Not a
     * change a concurrent reader has to notice, so the version stays.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Document d SET d.updatedAt = :now " +
        "WHERE d.id = :id AND d.tenantId = :tenantId " +
        "AND d.status = com.docintel.document.entity.ProcessingStatus.PROCESSING AND d.updatedAt < :olderThan"
    )
    fun touchProcessing(id: UUID, tenantId: String, now: Instant, olderThan: Instant): Int

    /**
     * Claim unfinished documents nobody has touched since [before] for one sweeper: rows another
     * transaction holds are skipped, not waited for, so two replicas never take the same one.
     * The caller restarts their stale window before it commits.
     */
    @Query(
        value = "SELECT d.* FROM documents d WHERE d.status IN ('PENDING', 'PROCESSING') AND d.updated_at < :before " +
            // Its event has not left the outbox: it waits for Redis, not for an ingestion.
            "AND NOT EXISTS (SELECT 1 FROM document_outbox o WHERE o.aggregate_id = d.id) " +
            "ORDER BY d.updated_at LIMIT :limit FOR UPDATE OF d SKIP LOCKED",
        nativeQuery = true,
    )
    fun claimStale(before: Instant, limit: Int): List<Document>

    fun countByTenantId(tenantId: String): Long

    /** The tenant's documents for its quota: every row not being deleted. */
    fun countByTenantIdAndStatusNot(tenantId: String, excludedStatus: ProcessingStatus): Long

    /**
     * Waits for, then holds until the transaction ends, the lock on [key] (DocumentQuota): uploads
     * that add a document to one tenant count and insert one after another. A transaction-scoped
     * advisory lock: nothing to release, and no row to lock before the first document exists.
     */
    @Query(value = "SELECT count(*) FROM pg_advisory_xact_lock(hashtextextended(:key, 0))", nativeQuery = true)
    fun lockTenantDocumentQuota(key: String): Long

    /** Remove a document whose deletion has finished; a row that left DELETING stays. */
    @Modifying
    @Transactional
    @Query(
        "DELETE FROM Document d WHERE d.id = :id AND d.tenantId = :tenantId " +
        "AND d.status = com.docintel.document.entity.ProcessingStatus.DELETING"
    )
    fun deleteIfDeleting(id: UUID, tenantId: String): Int

    /** Dedup check: find an existing document by its content hash within a tenant. */
    fun findByContentHashAndTenantId(contentHash: String, tenantId: String): Document?

    /** Find all in-flight documents for a tenant (SSE snapshot on connect). */
    fun findByTenantIdAndStatusIn(tenantId: String, statuses: List<ProcessingStatus>): List<Document>

    /** All document IDs for a tenant excluding DELETING; used by reconciliation sweeper. */
    @Query("SELECT d.id FROM Document d WHERE d.tenantId = :tenantId AND d.status <> :excludedStatus")
    fun findIdsByTenantIdAndStatusNot(tenantId: String, excludedStatus: ProcessingStatus): List<UUID>

    /** Distinct tenant IDs across all documents; used by reconciliation sweeper. */
    @Query("SELECT DISTINCT d.tenantId FROM Document d WHERE d.status <> 'DELETING'")
    fun findDistinctActiveTenantIds(): List<String>

    /** Stats: count by status for a tenant (excluding DELETING). */
    @Query("SELECT d.status, COUNT(d) FROM Document d WHERE d.tenantId = :tenantId AND d.status <> com.docintel.document.entity.ProcessingStatus.DELETING GROUP BY d.status")
    fun countByStatusForTenant(tenantId: String): List<Array<Any>>

    @Query(
        value = "SELECT COALESCE(metadata->>'domain', 'unknown') AS domain, COUNT(*) FROM documents WHERE tenant_id = :tenantId AND status <> 'DELETING' GROUP BY domain",
        nativeQuery = true
    )
    fun countByDomainForTenant(tenantId: String): List<Array<Any>>

    @Query(
        value = "SELECT CASE WHEN metadata->>'source' = 'sample_dataset' THEN 'sample' ELSE 'manual' END AS src, COUNT(*) FROM documents WHERE tenant_id = :tenantId AND status <> 'DELETING' GROUP BY src",
        nativeQuery = true
    )
    fun countBySourceForTenant(tenantId: String): List<Array<Any>>

    @Query(
        value = "SELECT COALESCE(SUM(file_size), 0) FROM documents WHERE tenant_id = :tenantId AND status <> 'DELETING'",
        nativeQuery = true
    )
    fun sumFileSizeForTenant(tenantId: String): Long

    @Query(
        value = "SELECT COALESCE(SUM(chunk_count), 0) FROM documents WHERE tenant_id = :tenantId AND status <> 'DELETING'",
        nativeQuery = true
    )
    fun sumChunkCountForTenant(tenantId: String): Long

    @Query(
        value = "SELECT MAX(created_at) FROM documents WHERE tenant_id = :tenantId AND status <> 'DELETING'",
        nativeQuery = true
    )
    fun findLatestCreatedAtForTenant(tenantId: String): java.sql.Timestamp?

    /** Find COMPLETED documents by IDs; used by reconciliation sweeper for reverse-orphan check. */
    @Query("SELECT d FROM Document d WHERE d.id IN :ids AND d.status = :status")
    fun findByIdsAndStatus(ids: List<UUID>, status: ProcessingStatus): List<Document>
}
