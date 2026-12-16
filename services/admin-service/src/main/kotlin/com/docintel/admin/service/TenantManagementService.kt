package com.docintel.admin.service

import com.docintel.admin.domain.Caller
import com.docintel.admin.domain.CoarseRole
import com.docintel.admin.domain.RoleAssignmentDecision
import com.docintel.admin.domain.RoleAssignmentPolicy
import com.docintel.admin.dto.*
import com.docintel.admin.error.RoleAssignmentForbiddenException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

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
    @Value("\${docintel.default-llm-model:qwen3.5:4b}") private val defaultLlmModel: String,
) {
    private val log = LoggerFactory.getLogger(TenantManagementService::class.java)

    /**
     * Inserts the tenant row, then makes sure its Zitadel organisation exists and holds the
     * project grant. A Zitadel failure raises IdentityProviderException (502) and rolls the
     * row back; an organisation created before the failure stays and is reused on retry.
     * The transaction spanning the Zitadel, Qdrant and object-store calls predates this
     * method's error handling and is left to the tenant lifecycle rework.
     */
    @Transactional
    fun createTenant(req: CreateTenantRequest): TenantSummary {
        jdbcTemplate.update(
            """
            INSERT INTO tenants (id, name, quota_documents, quota_queries_per_day, settings)
            VALUES (?, ?, ?, ?, jsonb_set('{}', '{llm_model}', to_jsonb(?::text)))
            """.trimIndent(),
            req.id, req.name, req.quotaDocuments, req.quotaQueriesPerDay, defaultLlmModel
        )
        zitadelService.ensureTenantOrganisation(req.id)
        // Provision per-tenant Qdrant collection and object-store bucket
        provisioningService.createQdrantCollection(req.id)
        provisioningService.createTenantBucket(req.id)
        // Seed model profiles from platform defaults so the tenant starts with values populated
        modelProfileService.seedTenantProfiles(req.id)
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
     * Deactivates the tenant's Zitadel organisation first, so its users lose access before any
     * data goes and a Zitadel failure (IdentityProviderException, 502) leaves the tenant intact.
     * Deactivation is skipped when the organisation is absent or already inactive, so a retry
     * after a later step failed starts over cleanly.
     */
    fun deleteTenant(tenantId: String): DeleteTenantResponse {
        zitadelService.deactivateTenantOrganisation(tenantId)

        // Step 1: Delete cross-schema data via service APIs (each service owns its schema)
        // document-service owns documents + chunks (cascade handles chunks)
        documentServiceClient.deleteAllDocuments(tenantId)
        // rag-service owns conversations + messages
        ragServiceClient.deleteAllConversations(tenantId)
        // analytics-service owns ClickHouse data
        analyticsServiceClient.deleteTenantData(tenantId)

        // Step 2: Delete admin-schema data that admin-service owns
        jdbcTemplate.update("DELETE FROM users WHERE tenant_id = ?", tenantId)
        val affected = jdbcTemplate.update("DELETE FROM tenants WHERE id = ?", tenantId)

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
