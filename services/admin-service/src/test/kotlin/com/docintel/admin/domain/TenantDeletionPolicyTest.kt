package com.docintel.admin.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class TenantDeletionPolicyTest {

    private val now = Instant.parse("2026-01-15T10:00:00Z")
    private val policy = TenantDeletionPolicy(
        quietPeriod = Duration.ofMinutes(16),
        pollInterval = Duration.ofSeconds(15),
        firstBackoff = Duration.ofSeconds(30),
        maxBackoff = Duration.ofMinutes(15),
    )

    private fun decide(step: TenantDeletionStep, outcome: StepOutcome, failedAttempts: Int = 0, jitter: Double = 0.0) =
        policy.decide(step, outcome, failedAttempts, now, jitter)

    @Test
    fun `the steps run in the declared order and nothing follows the removal of the tenant row`() {
        assertEquals(
            listOf(
                TenantDeletionStep.DEACTIVATE_ORGANISATION, TenantDeletionStep.PURGE_DOCUMENTS,
                TenantDeletionStep.PURGE_CONVERSATIONS, TenantDeletionStep.PURGE_ANALYTICS,
                TenantDeletionStep.PURGE_CACHE, TenantDeletionStep.DROP_COLLECTION,
                TenantDeletionStep.PURGE_BUCKET, TenantDeletionStep.REMOVE_TENANT,
            ),
            generateSequence(TenantDeletionStep.DEACTIVATE_ORGANISATION) { it.next() }.toList(),
        )
        assertNull(TenantDeletionStep.REMOVE_TENANT.next())
    }

    @Test
    fun `after the organisation is deactivated the first removal waits for the quiet period`() {
        assertEquals(
            TaskTransition.Advance(TenantDeletionStep.PURGE_DOCUMENTS, now.plus(Duration.ofMinutes(16))),
            decide(TenantDeletionStep.DEACTIVATE_ORGANISATION, StepOutcome.Done),
        )
    }

    @Test
    fun `every other finished step is followed by the next one at once`() {
        TenantDeletionStep.entries
            .filter { it != TenantDeletionStep.DEACTIVATE_ORGANISATION && it != TenantDeletionStep.REMOVE_TENANT }
            .forEach { step ->
                assertEquals(TaskTransition.Advance(step.next()!!, now), decide(step, StepOutcome.Done), "$step")
            }
    }

    @Test
    fun `the last step finished completes the task`() {
        assertEquals(TaskTransition.Complete, decide(TenantDeletionStep.REMOVE_TENANT, StepOutcome.Done))
    }

    @Test
    fun `a step that is not complete yet is looked at again after the poll interval and is not a failure`() {
        assertEquals(
            TaskTransition.Retry(now.plusSeconds(15), "3 documents remaining", countsAsFailure = false),
            decide(TenantDeletionStep.PURGE_DOCUMENTS, StepOutcome.NotYet("3 documents remaining"), failedAttempts = 7),
        )
    }

    @Test
    fun `a failed step is retried after a wait that doubles per failure up to the cap`() {
        fun waitAfter(failures: Int) =
            (decide(TenantDeletionStep.PURGE_BUCKET, StepOutcome.Failed("x"), failures) as TaskTransition.Retry)
                .also { assertEquals(true, it.countsAsFailure) }
                .dueAt.epochSecond - now.epochSecond

        assertEquals(listOf(30L, 60L, 120L, 240L, 480L, 900L, 900L), (0..6).map { waitAfter(it) })
        assertEquals(900L, waitAfter(500))
    }

    @Test
    fun `when removing the tenant row fails the removals are run again, after the longest wait`() {
        assertEquals(
            TaskTransition.Rewind(TenantDeletionStep.PURGE_DOCUMENTS, now.plus(Duration.ofMinutes(15)), "a row refers to the tenant"),
            decide(TenantDeletionStep.REMOVE_TENANT, StepOutcome.Failed("a row refers to the tenant"), jitter = 0.9),
        )
    }

    @Test
    fun `jitter adds at most a quarter of the wait`() {
        assertEquals(Duration.ofSeconds(30), policy.backoff(0, jitter = 0.0))
        assertEquals(Duration.ofMillis(33_750), policy.backoff(0, jitter = 0.5))
        assertEquals(Duration.ofMillis(37_500), policy.backoff(0, jitter = 1.0))
    }

    @Test
    fun `a refused step blocks the task`() {
        assertEquals(
            TaskTransition.Block("not a tenant organisation"),
            decide(TenantDeletionStep.DEACTIVATE_ORGANISATION, StepOutcome.Refused("not a tenant organisation")),
        )
    }
}
