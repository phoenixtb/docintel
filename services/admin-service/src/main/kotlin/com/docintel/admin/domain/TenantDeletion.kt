package com.docintel.admin.domain

import java.time.Duration
import java.time.Instant

/**
 * The steps of a tenant's deletion, in the order they run. Each is safe to run again: a
 * worker that dies after a step's effect but before recording it repeats the step.
 *
 * The order carries three rules. The organisation is deactivated first, so nobody signs in
 * while data is removed. Nothing is removed until the access tokens issued before that have
 * expired (see [TenantDeletionPolicy]), so nothing is written behind a finished step. The
 * tenant row goes last: document, chunk, data-source and conversation rows refer to it, and
 * it is what an operator sees while the deletion runs.
 */
enum class TenantDeletionStep {
    DEACTIVATE_ORGANISATION,
    PURGE_DOCUMENTS,
    PURGE_CONVERSATIONS,
    PURGE_ANALYTICS,
    PURGE_CACHE,
    DROP_COLLECTION,
    PURGE_BUCKET,
    REMOVE_TENANT;

    /** The step after this one; null after the last. */
    fun next(): TenantDeletionStep? = entries.getOrNull(ordinal + 1)
}

enum class TenantDeletionStatus { PENDING, BLOCKED, DONE }

/** What running one step came to. */
sealed interface StepOutcome {
    /** The step's effect is in place. */
    data object Done : StepOutcome

    /** Nothing failed, but the step's effect is not complete yet (documents still being removed). */
    data class NotYet(val detail: String) : StepOutcome

    /** The step failed in a way a later attempt may not. */
    data class Failed(val detail: String) : StepOutcome

    /** The step was refused and will be refused again until an operator changes something. */
    data class Refused(val detail: String) : StepOutcome
}

/** What to record for a task after a step ran. */
sealed interface TaskTransition {
    /** Move on to [step], due at [dueAt]. */
    data class Advance(val step: TenantDeletionStep, val dueAt: Instant) : TaskTransition

    /** The last step is done. */
    data object Complete : TaskTransition

    /** Stay on the step and run it again at [dueAt]; [countsAsFailure] raises the attempt count. */
    data class Retry(val dueAt: Instant, val detail: String, val countsAsFailure: Boolean) : TaskTransition

    /**
     * Go back to [step] at [dueAt], counting a failure. Used when the last step fails: the
     * steps before it are run again, because what stopped it may be something they remove.
     */
    data class Rewind(val step: TenantDeletionStep, val dueAt: Instant, val detail: String) : TaskTransition

    /** Stop until an operator asks for the deletion again. */
    data class Block(val detail: String) : TaskTransition
}

/**
 * Decides what follows a step. Plain arithmetic on the arguments: no clock, no randomness.
 *
 * @param quietPeriod how long after the organisation's deactivation the first removal waits:
 *   the lifetime of an access token plus a margin. The gateway validates tokens locally, so
 *   one issued just before the deactivation works until it expires.
 * @param pollInterval how soon a step that is not complete yet is looked at again
 * @param firstBackoff the wait after a step's first failure; doubled per further failure
 * @param maxBackoff the longest wait between attempts. A deletion is never given up: what
 *   it removes is other people's data, so it keeps trying and reports each failure.
 */
class TenantDeletionPolicy(
    private val quietPeriod: Duration,
    private val pollInterval: Duration,
    private val firstBackoff: Duration,
    private val maxBackoff: Duration,
) {
    /**
     * @param failedAttempts failures of [step] before this run
     * @param jitter in [0, 1): spreads retries of several tasks failing on the same dependency
     */
    fun decide(
        step: TenantDeletionStep,
        outcome: StepOutcome,
        failedAttempts: Int,
        now: Instant,
        jitter: Double,
    ): TaskTransition = when (outcome) {
        StepOutcome.Done -> when (val next = step.next()) {
            null -> TaskTransition.Complete
            else -> TaskTransition.Advance(
                next,
                if (step == TenantDeletionStep.DEACTIVATE_ORGANISATION) now.plus(quietPeriod) else now,
            )
        }
        is StepOutcome.NotYet -> TaskTransition.Retry(now.plus(pollInterval), outcome.detail, countsAsFailure = false)
        is StepOutcome.Failed ->
            if (step == TenantDeletionStep.REMOVE_TENANT) {
                // The usual cause is a row written under the tenant after its removal step ran
                // (a job holding a service token, which the quiet period does not cover). Trying
                // the delete again would fail the same way for ever; removing again does not.
                // The longest wait, so that a writer that keeps writing does not make this a loop.
                TaskTransition.Rewind(TenantDeletionStep.PURGE_DOCUMENTS, now.plus(maxBackoff), outcome.detail)
            } else {
                TaskTransition.Retry(now.plus(backoff(failedAttempts, jitter)), outcome.detail, countsAsFailure = true)
            }
        is StepOutcome.Refused -> TaskTransition.Block(outcome.detail)
    }

    /** [firstBackoff] doubled per earlier failure, capped at [maxBackoff], plus up to a quarter of itself. */
    fun backoff(failedAttempts: Int, jitter: Double): Duration {
        val doublings = failedAttempts.coerceIn(0, 20)
        val base = firstBackoff.multipliedBy(1L shl doublings).coerceAtMost(maxBackoff)
        return base.plusMillis((base.toMillis() * 0.25 * jitter.coerceIn(0.0, 1.0)).toLong())
    }
}
