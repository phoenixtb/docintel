package com.docintel.document.repository

import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.DeletionTaskStatus
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Repository
interface DeletionTaskRepository : JpaRepository<DeletionTask, UUID> {

    fun findByTaskStatus(status: DeletionTaskStatus, pageable: Pageable): List<DeletionTask>

    fun countByTaskStatus(status: DeletionTaskStatus): Long

    /**
     * Claim pending tasks that are due and that no worker holds: rows another transaction has
     * locked are skipped, so two replicas never take the same task. Due means the back-off since
     * the last attempt has passed (2^attempts minutes, at most 60) and any earlier lease has run
     * out. The caller sets the lease before it commits.
     */
    @Query(
        value = "SELECT * FROM deletion_tasks WHERE task_status = 'PENDING' " +
            "AND (claimed_until IS NULL OR claimed_until < :now) " +
            "AND (last_attempt_at IS NULL " +
            "     OR last_attempt_at < CAST(:now AS timestamptz) - make_interval(mins => LEAST(CAST(power(2, attempts) AS int), 60))) " +
            "ORDER BY created_at LIMIT :limit FOR UPDATE SKIP LOCKED",
        nativeQuery = true,
    )
    fun claimDue(now: Instant, limit: Int): List<DeletionTask>

    /**
     * Extend the lease of a task this worker holds, just before working on it. Zero rows: the
     * task was cancelled, or the lease ran out and another worker took it; leave it alone.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE DeletionTask t SET t.claimedUntil = :until " +
        "WHERE t.id = :id AND t.claimedUntil = :held " +
        "AND t.taskStatus = com.docintel.document.entity.DeletionTaskStatus.PENDING"
    )
    fun renewLease(@Param("id") id: UUID, @Param("held") held: Instant, @Param("until") until: Instant): Int

    /**
     * Write the outcome of an attempt and give the task up, only if this worker still holds it
     * and nobody cancelled it meanwhile: a worker that was overtaken writes nothing, so it
     * cannot undo a cancellation or another worker's result.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        "UPDATE DeletionTask t SET t.taskStatus = :status, t.qdrantDone = :qdrantDone, " +
        "t.objectStoreDone = :objectStoreDone, t.attempts = :attempts, t.lastAttemptAt = :lastAttemptAt, " +
        "t.claimedUntil = NULL " +
        "WHERE t.id = :id AND t.claimedUntil = :held " +
        "AND t.taskStatus = com.docintel.document.entity.DeletionTaskStatus.PENDING"
    )
    fun release(
        @Param("id") id: UUID,
        @Param("held") held: Instant,
        @Param("status") status: DeletionTaskStatus,
        @Param("qdrantDone") qdrantDone: Boolean,
        @Param("objectStoreDone") objectStoreDone: Boolean,
        @Param("attempts") attempts: Int,
        @Param("lastAttemptAt") lastAttemptAt: Instant?,
    ): Int

    /**
     * Void queued deletions for a document that is being re-uploaded (content-hash
     * dedupe resurrects the same document id). Atomic UPDATE so a concurrently
     * polling [DeletionTaskWorker] either sees PENDING before this commits or
     * CANCELLED after — never a half-cancelled task.
     */
    @Modifying
    @Query(
        "UPDATE DeletionTask t SET t.taskStatus = com.docintel.document.entity.DeletionTaskStatus.CANCELLED " +
        "WHERE t.documentId = :documentId AND t.tenantId = :tenantId " +
        "AND t.taskStatus = com.docintel.document.entity.DeletionTaskStatus.PENDING"
    )
    fun cancelPendingForDocument(
        @Param("documentId") documentId: UUID,
        @Param("tenantId") tenantId: String,
    ): Int
}
