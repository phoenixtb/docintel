package com.docintel.admin.service

import com.docintel.admin.domain.Caller
import com.docintel.admin.domain.CoarseRole
import com.docintel.admin.domain.RoleAssignmentDecision
import com.docintel.admin.domain.RoleAssignmentPolicy
import com.docintel.admin.dto.*
import com.docintel.admin.error.ProtectedTenantException
import com.docintel.admin.error.RoleAssignmentForbiddenException
import com.docintel.admin.error.TenantAlreadyExistsException
import com.docintel.admin.error.TenantIdRetiredException
import com.docintel.admin.error.TenantNotFoundException
import com.docintel.admin.repository.TenantOrganisationRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

@Service
class TenantManagementService(
    private val jdbcTemplate: JdbcTemplate,
    private val zitadelService: ZitadelService,
    private val cacheService: CacheService,
    private val provisioningService: ProvisioningService,
    private val documentServiceClient: DocumentServiceClient,
    private val ragServiceClient: RagServiceClient,
    private val analyticsServiceClient: AnalyticsServiceClient,
    private val modelProfileService: ModelProfileService,
    private val tenantOrganisations: TenantOrganisationRepository,
    transactionManager: PlatformTransactionManager,
    @Value("\${docintel.default-llm-model:qwen3.5:4b}") private val defaultLlmModel: String,
) {
    private val log = LoggerFactory.getLogger(TenantManagementService::class.java)
    private val transactionTemplate = TransactionTemplate(transactionManager)

    private companion object {
        /** Seeded with the platform and the fallback tenant id of several services; never deleted. */
        const val PLATFORM_DEFAULT_TENANT = "default"
    }

    /**
     * Creates the tenant in this order, holding no database transaction across a remote call:
     * 1. refuse an existing tenant id (409) before any remote call;
     * 2. reserve the Zitadel organisation id for the tenant (committed on its own), refusing
     *    the id of a deleted tenant (409 TENANT_ID_RETIRED) before any remote call;
     * 3. make sure Zitadel has that organisation, active and granted the DocIntel project;
     * 4. in one transaction, insert the tenant row and seed its model profiles;
     * 5. create the object-store bucket (best-effort). The Qdrant collection is created by
     *    ingestion-service on the first ingestion.
     * A failure in step 3 leaves no tenant row, and a retry reuses the reserved id, so it
     * finds the organisation it created and completes the missing grant. An organisation of
     * the tenant's name that admin-service did not create is a 409 (TENANT_ORG_CONFLICT).
     */
    fun createTenant(req: CreateTenantRequest): TenantSummary {
        if (tenantExists(req.id)) throw TenantAlreadyExistsException(req.id)
        val orgId = try {
            tenantOrganisations.reserve(req.id)
        } catch (e: DataAccessException) {
            // The generic 500 handler logs only "Unhandled exception"; name the step that failed.
            log.error("Tenant {} creation failed reserving its Zitadel organisation id in admin.tenant_zitadel_orgs", req.id, e)
            throw e
        } ?: throw TenantIdRetiredException(req.id)
        zitadelService.ensureTenantOrganisation(req.id, orgId)
        transactionTemplate.executeWithoutResult {
            try {
                jdbcTemplate.update(
                    """
                    INSERT INTO tenants (id, name, quota_documents, quota_queries_per_day, settings)
                    VALUES (?, ?, ?, ?, jsonb_set('{}', '{llm_model}', to_jsonb(?::text)))
                    """.trimIndent(),
                    req.id, req.name, req.quotaDocuments, req.quotaQueriesPerDay, defaultLlmModel
                )
            } catch (e: DuplicateKeyException) {
                throw TenantAlreadyExistsException(req.id)
            }
            // Seed model profiles from platform defaults so the tenant starts with values populated
            modelProfileService.seedTenantProfiles(req.id)
        }
        provisioningService.createTenantBucket(req.id)
        log.info("Created tenant ${req.id}")
        return TenantSummary(
            tenantId = req.id, name = req.name, documentCount = 0, queryCount = 0,
            quotaDocuments = req.quotaDocuments, quotaQueriesPerDay = req.quotaQueriesPerDay
        )
    }

    @Transactional
    fun updateTenant(tenantId: String, req: UpdateTenantRequest): TenantSummary? {
        val updates = mutableListOf<String>()
        val params = mutableListOf<Any>()

        req.name?.let { updates.add("name = ?"); params.add(it) }
        req.quotaDocuments?.let { updates.add("quota_documents = ?"); params.add(it) }
        req.quotaQueriesPerDay?.let { updates.add("quota_queries_per_day = ?"); params.add(it) }

        if (updates.isEmpty()) return getTenantSummary(tenantId)

        params.add(tenantId)
        val affected = jdbcTemplate.update(
            "UPDATE tenants SET ${updates.joinToString(", ")}, updated_at = NOW() WHERE id = ?",
            *params.toTypedArray()
        )
        return if (affected > 0) getTenantSummary(tenantId) else null
    }

    /**
     * Refuses the platform's fallback tenant (409) and an unknown tenant (404) before any remote
     * call. Then deactivates the tenant's Zitadel organisation first, so a Zitadel failure
     * (502) or a refusal to deactivate a non-tenant organisation (409) leaves the tenant intact.
     * Deactivation stops new sign-ins; access tokens already issued stay valid until they
     * expire (at most 15 minutes), because the gateway validates them locally.
     * Deactivation is skipped when the organisation is absent or already inactive, so a retry
     * after a later step failed starts over cleanly. The tenant row is deleted and the id
     * retired in one transaction: those still-valid tokens can write rows under the id, so it is
     * never given to another tenant (see TenantOrganisationRepository.retire).
     */
    fun deleteTenant(tenantId: String): DeleteTenantResponse {
        if (tenantId == PLATFORM_DEFAULT_TENANT) throw ProtectedTenantException(tenantId)
        if (!tenantExists(tenantId)) throw TenantNotFoundException(tenantId)
        zitadelService.deactivateTenantOrganisation(tenantId)

        // Step 1: Delete cross-schema data via service APIs (each service owns its schema)
        // document-service owns documents + chunks (cascade handles chunks)
        documentServiceClient.deleteAllDocuments(tenantId)
        // rag-service owns conversations + messages
        ragServiceClient.deleteAllConversations(tenantId)
        // analytics-service owns ClickHouse data
        analyticsServiceClient.deleteTenantData(tenantId)

        // Step 2: Delete admin-schema data that admin-service owns and retire the id
        val affected = transactionTemplate.execute {
            jdbcTemplate.update("DELETE FROM users WHERE tenant_id = ?", tenantId)
            jdbcTemplate.update("DELETE FROM tenants WHERE id = ?", tenantId).also {
                tenantOrganisations.retire(tenantId)
            }
        } ?: 0

        // Step 3: Deprovision Qdrant + object-store resources
        cacheService.clearTenantCache(tenantId)
        provisioningService.deleteQdrantCollection(tenantId)
        provisioningService.deleteTenantBucket(tenantId)

        log.info("Deleted tenant $tenantId")
        return DeleteTenantResponse(success = affected > 0, tenantId = tenantId)
    }

    fun getTenantUsers(tenantId: String): List<TenantUser> {
        return zitadelService.getUsersByTenant(tenantId)
    }

    /**
     * Grants [requestedRole] to [userId] in [tenantId] if [RoleAssignmentPolicy] allows [caller]
     * to. A request the policy refuses without knowing the target never reaches Zitadel; the
     * rest is decided after reading the target's organisation membership and current grant.
     * ZitadelService raises IdentityProviderException for remote failures and its own
     * not-found exceptions, so a failure is never reported as success or as a refusal.
     */
    fun updateUserRole(caller: Caller, tenantId: String, userId: String, requestedRole: CoarseRole) {
        refuseIfDenied(RoleAssignmentPolicy.decideBeforeLookup(caller, tenantId, requestedRole))
        val target = zitadelService.findRoleGrantTarget(tenantId, userId)
        val currentRole = CoarseRole.highestOf(target.currentRoleKeys)
        refuseIfDenied(RoleAssignmentPolicy.decide(caller, tenantId, requestedRole, currentRole))
        zitadelService.writeRoleGrant(target, requestedRole.wireName)
        log.info(
            "Role of user {} in tenant {} changed from {} to {} by a {}",
            userId, tenantId, currentRole.wireName, requestedRole.wireName, caller.role.wireName,
        )
    }

    private fun tenantExists(tenantId: String): Boolean =
        jdbcTemplate.queryForObject("SELECT EXISTS (SELECT 1 FROM tenants WHERE id = ?)", Boolean::class.java, tenantId) == true

    private fun refuseIfDenied(decision: RoleAssignmentDecision) {
        if (decision is RoleAssignmentDecision.Denied) throw RoleAssignmentForbiddenException(decision.reason)
    }

    private fun getTenantSummary(tenantId: String): TenantSummary? {
        return try {
            jdbcTemplate.queryForObject(
                """
                SELECT t.id, t.name, t.quota_documents, t.quota_queries_per_day,
                       COALESCE(d.doc_count, 0) as doc_count
                FROM tenants t
                LEFT JOIN (
                    SELECT tenant_id, COUNT(*) as doc_count
                    FROM documents.documents
                    GROUP BY tenant_id
                ) d ON t.id = d.tenant_id
                WHERE t.id = ?
                """.trimIndent(),
                { rs, _ -> TenantSummary(
                    tenantId = rs.getString("id"),
                    name = rs.getString("name"),
                    documentCount = rs.getInt("doc_count"),
                    queryCount = 0L,
                    quotaDocuments = rs.getInt("quota_documents"),
                    quotaQueriesPerDay = rs.getInt("quota_queries_per_day")
                ) },
                tenantId
            )
        } catch (e: Exception) {
            null
        }
    }
}
