package com.docintel.admin.scheduler

import com.docintel.admin.config.Jitter
import com.docintel.admin.config.TenantDeletionProperties
import com.docintel.admin.domain.StepOutcome
import com.docintel.admin.domain.TaskTransition
import com.docintel.admin.domain.TenantDeletionPolicy
import com.docintel.admin.domain.TenantDeletionStatus
import com.docintel.admin.domain.TenantDeletionStep
import com.docintel.admin.repository.TenantDeletionTask
import com.docintel.admin.repository.TenantDeletionTaskRepository
import com.docintel.admin.repository.TenantOrganisationRepository
import com.docintel.admin.service.TenantDeletionSteps
import com.docintel.admin.tenant.TenantContext
import com.docintel.admin.tenant.TenantContextHolder
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Works through recorded tenant deletions (admin.tenant_deletion_tasks), one step at a time.
 *
 * A step is claimed with a lease in one statement, run with no transaction open, and its
 * result recorded by a statement that names the lease: a worker that overran its lease
 * records nothing, and the step, being repeatable, is run again by whoever holds the task.
 * [TenantDeletionPolicy] decides what follows a step. The last step, removing the tenant
 * row, is one transaction with the task's completion; when it fails, the removals before it
 * are run again.
 */
@Component
class TenantDeletionWorker(
    private val tasks: TenantDeletionTaskRepository,
    private val steps: TenantDeletionSteps,
    private val policy: TenantDeletionPolicy,
    private val properties: TenantDeletionProperties,
    private val tenantOrganisations: TenantOrganisationRepository,
    private val jdbcTemplate: JdbcTemplate,
    private val clock: Clock,
    private val jitter: Jitter,
    transactionManager: PlatformTransactionManager,
    meterRegistry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)
    private val pending = meterRegistry.gauge("docintel.tenant_deletions.pending", AtomicLong(0))!!
    private val blocked = meterRegistry.gauge("docintel.tenant_deletions.blocked", AtomicLong(0))!!

    /**
     * Runs every step that is due now, including the steps that become due because the one
     * before them finished, and returns how many it ran. Stops at [MAX_STEPS_PER_RUN] so one
     * run cannot occupy the scheduler for good; the rest is picked up by the next run.
     */
    fun runDue(): Int {
        // No request is being served: without this the connection carries no role and
        // row-level security hides every tenant row.
        TenantContextHolder.set(TenantContext(tenantId = "", userRole = PLATFORM_ADMIN, userId = "", callerKind = null))
        try {
            var ran = 0
            while (ran < MAX_STEPS_PER_RUN) {
                val now = now()
                val task = tasks.claimDue(now, now.plus(properties.lease)) ?: break
                runStep(task)
                ran++
            }
            pending.set(tasks.count(TenantDeletionStatus.PENDING))
            blocked.set(tasks.count(TenantDeletionStatus.BLOCKED))
            return ran
        } finally {
            TenantContextHolder.clear()
        }
    }

    private fun runStep(task: TenantDeletionTask) {
        val outcome = try {
            if (task.step == TenantDeletionStep.REMOVE_TENANT) {
                if (!removeTenantAndComplete(task)) lostLease(task) else log.info("Tenant {} is deleted", task.tenantId)
                return
            }
            steps.run(task.step, task.tenantId)
        } catch (e: Exception) {
            StepOutcome.Failed(describe(e))
        }
        val now = now()
        val recorded = when (val next = policy.decide(task.step, outcome, task.attempts, now, jitter.next())) {
            is TaskTransition.Advance -> tasks.advance(task, next.step, next.dueAt, now).also {
                if (it) log.info("Tenant {} deletion: {} done, {} due at {}", task.tenantId, task.step, next.step, next.dueAt)
            }
            is TaskTransition.Retry -> tasks.retry(task, next.dueAt, next.detail, next.countsAsFailure, now).also {
                if (it && next.countsAsFailure) {
                    // ERROR from the first failure on: an operator has to be able to alert on a
                    // deletion that does not progress, and the task never gives up by itself.
                    log.error(
                        "Tenant {} deletion: {} failed (failure {}), next attempt at {}: {}",
                        task.tenantId, task.step, task.attempts + 1, next.dueAt, next.detail,
                    )
                } else if (it && Duration.between(task.updatedAt, now) > STALLED_AFTER) {
                    // Not a failure here, but nothing has moved for a long time: the service
                    // that does the removing has most likely given up on something.
                    log.warn(
                        "Tenant {} deletion: {} has not completed since {}: {}",
                        task.tenantId, task.step, task.updatedAt, next.detail,
                    )
                } else if (it) {
                    log.debug("Tenant {} deletion: {} not complete yet: {}", task.tenantId, task.step, next.detail)
                }
            }
            is TaskTransition.Rewind -> tasks.rewind(task, next.step, next.dueAt, next.detail, now).also {
                if (it) {
                    log.error(
                        "Tenant {} deletion: {} failed, going back to {} at {}: {}",
                        task.tenantId, task.step, next.step, next.dueAt, next.detail,
                    )
                }
            }
            is TaskTransition.Block -> tasks.block(task, next.detail, now).also {
                if (it) log.error("Tenant {} deletion is blocked at {}: {}", task.tenantId, task.step, next.detail)
            }
            // Only REMOVE_TENANT completes a task, and it returned above.
            TaskTransition.Complete -> error("no remote step completes a deletion")
        }
        if (!recorded) lostLease(task)
    }

    /**
     * The tenant's users, its row and the retirement of its id, with the task's completion,
     * in one transaction. The completion is written first and names the lease: when another
     * worker has the task, nothing is removed here. A row that still refers to the tenant
     * (a document, a conversation) fails the delete and the whole transaction; the step is
     * then retried like any other.
     */
    private fun removeTenantAndComplete(task: TenantDeletionTask): Boolean = transactions.execute { tx ->
        // Tenant row first, then the task row: the order a deletion request locks them in.
        val visible = jdbcTemplate.query("SELECT id FROM tenants WHERE id = ? FOR UPDATE", { rs, _ -> rs.getString(1) }, task.tenantId)
        if (!tasks.complete(task, now())) {
            tx.setRollbackOnly()
            return@execute false
        }
        jdbcTemplate.update("DELETE FROM users WHERE tenant_id = ?", task.tenantId)
        val removed = jdbcTemplate.update("DELETE FROM tenants WHERE id = ?", task.tenantId)
        // A task exists only for a tenant row. Not seeing the row means this connection lacks
        // the platform role and row-level security hides it: completing the task and retiring
        // the id would then leave the tenant DELETING for good.
        check(visible.size == 1 && removed == 1) {
            "tenant row of ${task.tenantId} not visible to the worker (seen ${visible.size}, removed $removed)"
        }
        tenantOrganisations.retire(task.tenantId)
        true
    }!!

    private fun lostLease(task: TenantDeletionTask) =
        log.warn("Tenant {} deletion: {} ran past its lease; its result is not recorded and the step runs again", task.tenantId, task.step)

    /** Whole milliseconds: a lease is compared for equality with what the database stored. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MILLIS)

    private fun describe(e: Exception): String =
        "${e.javaClass.simpleName}: ${e.message ?: "no message"}".take(MAX_DETAIL_LENGTH)

    companion object {
        const val MAX_STEPS_PER_RUN = 50
        /** How long a step may stay "not complete yet" before that is logged as a warning. */
        val STALLED_AFTER: Duration = Duration.ofHours(1)
        private const val MAX_DETAIL_LENGTH = 500
        private const val PLATFORM_ADMIN = "platform_admin"
    }
}

/** The schedule of [TenantDeletionWorker]; a bean of its own so that tests run the worker by hand. */
@Component
@ConditionalOnProperty(prefix = "docintel.tenant-deletion", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class TenantDeletionSchedule(private val worker: TenantDeletionWorker) {

    private val log = LoggerFactory.getLogger(javaClass)

    // The same key TenantDeletionProperties binds; @Scheduled reads ISO-8601 durations.
    @Scheduled(
        fixedDelayString = "\${docintel.tenant-deletion.poll-interval:PT15S}",
        initialDelayString = "\${docintel.tenant-deletion.poll-interval:PT15S}",
    )
    fun tick() {
        try {
            worker.runDue()
        } catch (e: Exception) {
            // Nothing may escape: a scheduled method that throws is still run again, but the
            // failure would be logged without saying what it was doing.
            log.error("Looking for due tenant deletions failed", e)
        }
    }
}
