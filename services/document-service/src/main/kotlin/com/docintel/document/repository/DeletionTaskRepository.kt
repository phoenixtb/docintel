package com.docintel.document.repository

import com.docintel.document.entity.DeletionTask
import com.docintel.document.entity.DeletionTaskStatus
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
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
