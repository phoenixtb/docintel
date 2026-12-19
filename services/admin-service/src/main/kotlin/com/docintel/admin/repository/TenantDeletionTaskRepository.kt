package com.docintel.admin.repository

import com.docintel.admin.domain.TenantDeletionStatus
import com.docintel.admin.domain.TenantDeletionStep
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/** One tenant's deletion as recorded in admin.tenant_deletion_tasks. */
data class TenantDeletionTask(
    val tenantId: String,
    val status: TenantDeletionStatus,
    /** The step to run next; the steps before it are done. */
    val step: TenantDeletionStep,
    /** Failures of [step] so far. */
    val attempts: Int,
    val nextAttemptAt: Instant,
    val claimedUntil: Instant?,
    /** Why the step was not completed the last time it ran; null after a step completed. */
    val detail: String?,
    val requestedAt: Instant,
    val updatedAt: Instant,
    val completedAt: Instant?,
)

/**
 * admin.tenant_deletion_tasks. A worker owns a task from [claimDue] until the lease it wrote
 * runs out; every write that records a step's result names that lease and changes nothing
 * when the task has since been claimed by another worker.
 */
@Repository
class TenantDeletionTaskRepository(private val jdbcTemplate: JdbcTemplate) {

    private val mapper = RowMapper { rs, _ ->
        TenantDeletionTask(
            tenantId = rs.getString("tenant_id"),
            status = TenantDeletionStatus.valueOf(rs.getString("status")),
            step = TenantDeletionStep.valueOf(rs.getString("step")),
            attempts = rs.getInt("attempts"),
            nextAttemptAt = rs.getTimestamp("next_attempt_at").toInstant(),
            claimedUntil = rs.getTimestamp("claimed_until")?.toInstant(),
            detail = rs.getString("detail"),
            requestedAt = rs.getTimestamp("requested_at").toInstant(),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
            completedAt = rs.getTimestamp("completed_at")?.toInstant(),
        )
    }

    fun find(tenantId: String): TenantDeletionTask? =
        jdbcTemplate.query("SELECT * FROM admin.tenant_deletion_tasks WHERE tenant_id = ?", mapper, tenantId).firstOrNull()

    /**
     * Records that [tenantId] is to be deleted. A second request changes nothing, except that
     * a BLOCKED task is made due again: asking again is how an operator says the cause is fixed.
     * Callers run it in the transaction that marks the tenant DELETING.
     */
    fun request(tenantId: String, now: Instant) {
        jdbcTemplate.update(
            """
            INSERT INTO admin.tenant_deletion_tasks AS t
                (tenant_id, status, step, attempts, next_attempt_at, requested_at, updated_at)
            VALUES (?, 'PENDING', ?, 0, ?, ?, ?)
            ON CONFLICT (tenant_id) DO UPDATE
                SET status = 'PENDING', attempts = 0, next_attempt_at = EXCLUDED.next_attempt_at,
                    detail = NULL, updated_at = EXCLUDED.updated_at
                WHERE t.status = 'BLOCKED'
            """.trimIndent(),
            tenantId, TenantDeletionStep.entries.first().name, ts(now), ts(now), ts(now),
        )
    }

    /**
     * Takes the task that has been due longest and that no live lease holds, writing
     * [leaseUntil] on it; null when none is due. One statement: `FOR UPDATE SKIP LOCKED`
     * keeps two workers from taking the same row at the same moment, the lease keeps the
     * second away afterwards.
     */
    fun claimDue(now: Instant, leaseUntil: Instant): TenantDeletionTask? =
        jdbcTemplate.query(
            """
            UPDATE admin.tenant_deletion_tasks SET claimed_until = ?
            WHERE tenant_id = (
                SELECT tenant_id FROM admin.tenant_deletion_tasks
                WHERE status = 'PENDING' AND next_attempt_at <= ?
                  AND (claimed_until IS NULL OR claimed_until < ?)
                ORDER BY next_attempt_at, tenant_id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            RETURNING *
            """.trimIndent(),
            mapper, ts(leaseUntil), ts(now), ts(now),
        ).firstOrNull()

    /** The claimed step is done: [step] is next, due at [dueAt]. */
    fun advance(task: TenantDeletionTask, step: TenantDeletionStep, dueAt: Instant, now: Instant): Boolean =
        jdbcTemplate.update(
            """
            UPDATE admin.tenant_deletion_tasks
            SET step = ?, attempts = 0, next_attempt_at = ?, detail = NULL, claimed_until = NULL, updated_at = ?
            WHERE tenant_id = ? AND claimed_until = ?
            """.trimIndent(),
            step.name, ts(dueAt), ts(now), task.tenantId, ts(task.claimedUntil!!),
        ) == 1

    /** The claimed step is to run again at [dueAt]. */
    fun retry(task: TenantDeletionTask, dueAt: Instant, detail: String, countsAsFailure: Boolean, now: Instant): Boolean =
        jdbcTemplate.update(
            """
            UPDATE admin.tenant_deletion_tasks
            SET attempts = attempts + ?, next_attempt_at = ?, detail = ?, claimed_until = NULL, updated_at = ?
            WHERE tenant_id = ? AND claimed_until = ?
            """.trimIndent(),
            if (countsAsFailure) 1 else 0, ts(dueAt), detail, ts(now), task.tenantId, ts(task.claimedUntil!!),
        ) == 1

    /** The claimed step failed and the task goes back to [step], due at [dueAt]. */
    fun rewind(task: TenantDeletionTask, step: TenantDeletionStep, dueAt: Instant, detail: String, now: Instant): Boolean =
        jdbcTemplate.update(
            """
            UPDATE admin.tenant_deletion_tasks
            SET step = ?, attempts = attempts + 1, next_attempt_at = ?, detail = ?, claimed_until = NULL, updated_at = ?
            WHERE tenant_id = ? AND claimed_until = ?
            """.trimIndent(),
            step.name, ts(dueAt), detail, ts(now), task.tenantId, ts(task.claimedUntil!!),
        ) == 1

    /** The claimed step was refused; nothing runs until the deletion is requested again. */
    fun block(task: TenantDeletionTask, detail: String, now: Instant): Boolean =
        jdbcTemplate.update(
            """
            UPDATE admin.tenant_deletion_tasks
            SET status = 'BLOCKED', detail = ?, claimed_until = NULL, updated_at = ?
            WHERE tenant_id = ? AND claimed_until = ?
            """.trimIndent(),
            detail, ts(now), task.tenantId, ts(task.claimedUntil!!),
        ) == 1

    /** The last step is done. Callers run it in the transaction of that step's effect. */
    fun complete(task: TenantDeletionTask, now: Instant): Boolean =
        jdbcTemplate.update(
            """
            UPDATE admin.tenant_deletion_tasks
            SET status = 'DONE', detail = NULL, claimed_until = NULL, updated_at = ?, completed_at = ?
            WHERE tenant_id = ? AND claimed_until = ?
            """.trimIndent(),
            ts(now), ts(now), task.tenantId, ts(task.claimedUntil!!),
        ) == 1

    fun count(status: TenantDeletionStatus): Long =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM admin.tenant_deletion_tasks WHERE status = ?", Long::class.java, status.name,
        ) ?: 0L

    private fun ts(instant: Instant): Timestamp = Timestamp.from(instant)
}
