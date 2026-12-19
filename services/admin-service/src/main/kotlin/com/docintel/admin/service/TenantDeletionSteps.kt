package com.docintel.admin.service

import com.docintel.admin.domain.StepOutcome
import com.docintel.admin.domain.TenantDeletionStep
import com.docintel.admin.error.TenantOrganisationProtectedException
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpServerErrorException

/**
 * Runs one remote step of a tenant's deletion and says what it came to. Every step can be run
 * again after it succeeded. A failure is thrown, for the worker to record and retry; the one
 * refusal no retry changes is returned as [StepOutcome.Refused].
 *
 * [TenantDeletionStep.REMOVE_TENANT] is not here: it is a database transaction of
 * admin-service's own, run by the worker together with the task's completion.
 */
@Component
class TenantDeletionSteps(
    private val zitadelService: ZitadelService,
    private val documentServiceClient: DocumentServiceClient,
    private val ragServiceClient: RagServiceClient,
    private val analyticsServiceClient: AnalyticsServiceClient,
    private val cacheService: CacheService,
    private val provisioningService: ProvisioningService,
) {
    fun run(step: TenantDeletionStep, tenantId: String): StepOutcome {
        when (step) {
            TenantDeletionStep.DEACTIVATE_ORGANISATION ->
                try {
                    zitadelService.deactivateTenantOrganisation(tenantId)
                } catch (e: TenantOrganisationProtectedException) {
                    return StepOutcome.Refused(e.message ?: "The organisation is not a tenant organisation.")
                }
            TenantDeletionStep.PURGE_DOCUMENTS -> {
                val remaining = documentServiceClient.purgeTenant(tenantId)
                if (remaining > 0) return StepOutcome.NotYet("$remaining document(s) still being removed by document-service")
            }
            TenantDeletionStep.PURGE_CONVERSATIONS -> ragServiceClient.deleteAllConversations(tenantId)
            TenantDeletionStep.PURGE_ANALYTICS ->
                try {
                    analyticsServiceClient.deleteTenantData(tenantId)
                } catch (e: HttpServerErrorException.ServiceUnavailable) {
                    // analytics-service queued the removal and it is still running: a wait,
                    // not a failure. Any other 503 is thrown.
                    if (!e.responseBodyAsString.contains(REMOVAL_PENDING)) throw e
                    return StepOutcome.NotYet("analytics-service is still removing the tenant's rows")
                }
            TenantDeletionStep.PURGE_CACHE -> cacheService.removeTenantEntries(tenantId)
            TenantDeletionStep.DROP_COLLECTION -> provisioningService.deleteQdrantCollection(tenantId)
            TenantDeletionStep.PURGE_BUCKET -> provisioningService.purgeTenantBucket(tenantId)
            TenantDeletionStep.REMOVE_TENANT ->
                throw IllegalArgumentException("REMOVE_TENANT is run by TenantDeletionWorker in its own transaction")
        }
        return StepOutcome.Done
    }

    private companion object {
        /** The error code of analytics-service's 503 for a removal that has not finished. */
        const val REMOVAL_PENDING = "TENANT_REMOVAL_PENDING"
    }
}
