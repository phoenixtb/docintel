package com.docintel.admin.service

import com.docintel.admin.domain.CoarseRole
import com.docintel.admin.dto.TenantUser
import com.docintel.admin.error.IdentityProviderException
import com.docintel.admin.error.TenantOrganisationNotFoundException
import com.docintel.admin.error.TenantUserNotFoundException
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.bodyToMono
import java.time.Duration
import java.util.Locale

/**
 * Calls the Zitadel REST API for tenant organisations, user listing and role grants.
 *
 * Authentication: the PAT of admin-service's own machine account (ZITADEL_SERVICE_ACCOUNT_PAT,
 * from config/zitadel/admin-service.env; instance role IAM_ORG_MANAGER). Every public method
 * fails with [IdentityProviderException] when the PAT is not configured or a Zitadel call fails
 * (status, connection, timeout), so a caller never reports a change, or a list, that Zitadel
 * did not confirm.
 *
 * Zitadel model mapping:
 *   tenant      → Zitadel organization; tenant_id is the org name lowercased (the claims
 *                 action in config/zitadel/actions-v2 derives it that way), so org lookups
 *                 ignore case
 *   coarse role → Zitadel project role grant on the user, owned by the user's org
 */
@Service
class ZitadelService(
    @Value("\${zitadel.url:http://localhost:9090}") private val zitadelUrl: String,
    @Value("\${zitadel.pat:}") private val serviceAccountPat: String,
    @Value("\${zitadel.project-id:}") private val projectId: String,
    @Value("\${zitadel.timeout:10s}") private val timeout: Duration = Duration.ofSeconds(10),
) {
    private val log = LoggerFactory.getLogger(ZitadelService::class.java)

    private val client: WebClient by lazy {
        WebClient.builder()
            .baseUrl(zitadelUrl)
            .defaultHeader("Authorization", "Bearer $serviceAccountPat")
            .defaultHeader("Content-Type", "application/json")
            .codecs { it.defaultCodecs().maxInMemorySize(2 * 1024 * 1024) }
            .build()
    }

    // ─── Tenant (org) management ──────────────────────────────────────────────

    /**
     * Makes sure [tenantId] has an active organisation that holds the DocIntel project grant.
     * An active organisation of that name is reused and a grant it already holds is not
     * repeated, so a retry after a partial failure completes the missing step instead of
     * failing on Zitadel's unique organisation name.
     *
     * @throws IdentityProviderException Zitadel not configured or failing, or an organisation
     *   of that name exists but is not active (a deleted tenant's organisation is deactivated,
     *   not removed, and keeps its name)
     */
    fun ensureTenantOrganisation(tenantId: String) {
        requireConfigured("tenant provisioning")
        if (projectId.isBlank()) throw IdentityProviderException("Zitadel project id not configured; cannot provision tenant $tenantId")
        val existing = findOrg(tenantId)
        val orgId = when {
            existing == null -> createOrg(tenantId)
            existing.state == ORG_ACTIVE -> existing.id
            else -> throw IdentityProviderException("Zitadel organisation for tenant $tenantId is ${existing.state}, not active")
        }
        if (findProjectGrantId(orgId) == null) {
            grantProjectToOrg(orgId, listOf("tenant_admin", "tenant_user"))
        }
        log.info("Zitadel org {} for tenant {} is active and holds the project grant", orgId, tenantId)
    }

    /**
     * Deactivates the tenant's organisation, so its users can no longer sign in. A tenant
     * without an organisation, or whose organisation is already inactive, needs no call.
     *
     * @throws IdentityProviderException Zitadel not configured or failing
     */
    fun deactivateTenantOrganisation(tenantId: String) {
        requireConfigured("tenant deactivation")
        val org = findOrg(tenantId) ?: run {
            log.warn("No Zitadel org for tenant {}; nothing to deactivate", tenantId)
            return
        }
        if (org.state == ORG_INACTIVE) {
            log.info("Zitadel org {} for tenant {} is already inactive", org.id, tenantId)
            return
        }
        remote("organisation deactivation for tenant $tenantId") {
            client.post().uri("/v2/organizations/{orgId}/deactivate", org.id)
                .bodyValue(emptyMap<String, Any>())
                .retrieve()
                .toBodilessEntity()
                .timeout(timeout)
                .block()
        }
        log.info("Deactivated Zitadel org {} for tenant {}", org.id, tenantId)
    }

    /**
     * The users of the tenant's organisation with their coarse role; empty when the tenant has
     * no organisation.
     *
     * @throws IdentityProviderException Zitadel not configured or failing, including a failed
     *   grant lookup for any one user: a user listed with a guessed role would be wrong
     */
    fun getUsersByTenant(tenantId: String): List<TenantUser> {
        requireConfigured("user listing")
        val orgId = findOrg(tenantId)?.id ?: return emptyList()
        val resp = remote("user search for tenant $tenantId") {
            client.post()
                .uri("/management/v1/users/_search")
                .header(ORG_HEADER, orgId)
                .bodyValue(mapOf("limit" to 250))
                .retrieve()
                .bodyToMono<ZitadelUserListResponse>()
                .timeout(timeout)
                .block()
        }
        return resp?.result.orEmpty().map { user ->
            TenantUser(
                id = user.id,
                email = user.human?.email?.email ?: "",
                username = user.userName,
                name = "${user.human?.profile?.firstName ?: ""} ${user.human?.profile?.lastName ?: ""}".trim(),
                role = CoarseRole.highestOf(searchUserGrant(user.id, orgId)?.roleKeys.orEmpty()).wireName,
                tenantId = tenantId
            )
        }
    }

    // ─── Role assignment ──────────────────────────────────────────────────────
    //
    // Read first, decide, then write: TenantManagementService runs RoleAssignmentPolicy between
    // findRoleGrantTarget and writeRoleGrant. Every failure to reach Zitadel or an unexpected
    // answer is an IdentityProviderException; "absent" answers have their own exceptions.

    /**
     * Resolves the tenant's organisation, checks that [userId] belongs to it, and reads the
     * user's current DocIntel grant there.
     *
     * @throws TenantOrganisationNotFoundException no organisation for [tenantId]
     * @throws TenantUserNotFoundException [userId] does not exist or belongs to another organisation
     * @throws IdentityProviderException Zitadel not configured, unreachable, slow or failing
     */
    fun findRoleGrantTarget(tenantId: String, userId: String): RoleGrantTarget {
        requireConfigured("role change")
        if (projectId.isBlank()) throw IdentityProviderException("Zitadel project id not configured; cannot change roles")
        val orgId = findOrg(tenantId)?.id ?: throw TenantOrganisationNotFoundException(tenantId)
        if (!userBelongsToOrg(userId, orgId)) throw TenantUserNotFoundException(tenantId)
        return RoleGrantTarget(orgId = orgId, userId = userId, grant = searchUserGrant(userId, orgId))
    }

    /** Replaces the roles of the target's existing grant, or adds a grant if it has none. */
    fun writeRoleGrant(target: RoleGrantTarget, role: String) {
        val grant = target.grant
        if (grant != null) {
            remote("grant update for user ${target.userId}") {
                client.put().uri("/management/v1/users/{userId}/grants/{grantId}", target.userId, grant.id)
                    .header(ORG_HEADER, target.orgId)
                    .bodyValue(mapOf("roleKeys" to listOf(role)))
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(timeout)
                    .block()
            }
            log.info("Updated role for user {} in org {} to {} (grantId={})", target.userId, target.orgId, role, grant.id)
        } else {
            // A tenant org holds the project through a project grant, and a user grant there must
            // name it; the org that owns the project has none and must not send one.
            val projectGrantId = findProjectGrantId(target.orgId)
            val body = buildMap {
                put("projectId", projectId)
                if (projectGrantId != null) put("projectGrantId", projectGrantId)
                put("roleKeys", listOf(role))
            }
            remote("grant creation for user ${target.userId}") {
                client.post().uri("/management/v1/users/{userId}/grants", target.userId)
                    .header(ORG_HEADER, target.orgId)
                    .bodyValue(body)
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(timeout)
                    .block()
            }
            log.info("Created grant for user {} in org {} with role {}", target.userId, target.orgId, role)
        }
    }

    // ─── Private helpers ──────────────────────────────────────────────────────

    private fun requireConfigured(what: String) {
        if (serviceAccountPat.isBlank()) throw IdentityProviderException("Zitadel PAT not configured; cannot complete $what")
    }

    /**
     * The organisation whose lowercased name is [tenantId]; null if there is none.
     * Zitadel's EQUALS name query is case-sensitive, and the default org is named "DocIntel"
     * while its tenant id is "docintel", so the query ignores case and the result is filtered
     * to the exact lowercased match.
     */
    private fun findOrg(tenantId: String): ZitadelOrg? {
        val resp = remote("organisation lookup for tenant $tenantId") {
            client.post().uri("/v2/organizations/_search")
                .bodyValue(
                    mapOf(
                        "queries" to listOf(
                            mapOf("nameQuery" to mapOf("name" to tenantId, "method" to "TEXT_QUERY_METHOD_EQUALS_IGNORE_CASE"))
                        )
                    )
                )
                .retrieve()
                .bodyToMono<ZitadelOrgListResponse>()
                .timeout(timeout)
                .block()
        }
        val matches = resp?.result.orEmpty().filter { it.name.lowercase(Locale.ROOT) == tenantId }
        return when (matches.size) {
            0 -> null
            1 -> matches.single()
            else -> throw IdentityProviderException("${matches.size} Zitadel organisations match tenant $tenantId")
        }
    }

    private fun createOrg(tenantId: String): String {
        val resp = remote("organisation creation for tenant $tenantId") {
            client.post().uri("/v2/organizations")
                .bodyValue(mapOf("name" to tenantId))
                .retrieve()
                .bodyToMono<ZitadelCreatedOrg>()
                .timeout(timeout)
                .block()
        }
        val orgId = resp?.organizationId?.takeIf { it.isNotBlank() }
            ?: throw IdentityProviderException("Zitadel returned no organisation id for tenant $tenantId")
        log.info("Created Zitadel org {} for tenant {}", orgId, tenantId)
        return orgId
    }

    /** True when the user exists and its resource owner is [orgId]. Another org's user reads as absent. */
    private fun userBelongsToOrg(userId: String, orgId: String): Boolean {
        val resp = remote("user lookup for user $userId") {
            try {
                client.get().uri("/management/v1/users/{userId}", userId)
                    .header(ORG_HEADER, orgId)
                    .retrieve()
                    .bodyToMono<ZitadelUserResponse>()
                    .timeout(timeout)
                    .block()
            } catch (e: WebClientResponseException.NotFound) {
                null
            }
        }
        return resp?.user?.details?.resourceOwner == orgId
    }

    /**
     * The user's grant on the DocIntel project inside [orgId], or null if it has none.
     * Zitadel lists grants only through the search endpoint; `GET /management/v1/users/{id}/grants`
     * answers 405.
     */
    private fun searchUserGrant(userId: String, orgId: String): ZitadelGrant? {
        val resp = remote("grant lookup for user $userId") {
            client.post().uri("/management/v1/users/grants/_search")
                .header(ORG_HEADER, orgId)
                .bodyValue(mapOf("queries" to listOf(mapOf("userIdQuery" to mapOf("userId" to userId)))))
                .retrieve()
                .bodyToMono<ZitadelGrantListResponse>()
                .timeout(timeout)
                .block()
        }
        return resp?.result.orEmpty().firstOrNull { it.projectId == projectId }
    }

    /** The project grant through which [orgId] holds the DocIntel project; null if it holds none or owns the project. */
    private fun findProjectGrantId(orgId: String): String? {
        val resp = remote("granted-project lookup for org $orgId") {
            client.post().uri("/management/v1/granted_projects/_search")
                .header(ORG_HEADER, orgId)
                .bodyValue(emptyMap<String, Any>())
                .retrieve()
                .bodyToMono<ZitadelGrantedProjectListResponse>()
                .timeout(timeout)
                .block()
        }
        return resp?.result.orEmpty().firstOrNull { it.projectId == projectId }?.grantId
    }

    /** Grants the DocIntel project to [orgId]. No org header: the call acts in the account's own org, which owns the project. */
    private fun grantProjectToOrg(orgId: String, roles: List<String>) {
        remote("project grant for org $orgId") {
            client.post().uri("/management/v1/projects/{projectId}/grants", projectId)
                .bodyValue(mapOf("grantedOrgId" to orgId, "roleKeys" to roles))
                .retrieve()
                .toBodilessEntity()
                .timeout(timeout)
                .block()
        }
        log.info("Granted project {} to Zitadel org {}", projectId, orgId)
    }

    /** Runs one Zitadel call; any failure of the call (status, connection, timeout) is an IdP failure. */
    private fun <T> remote(what: String, call: () -> T): T =
        try {
            call()
        } catch (e: RuntimeException) {
            throw IdentityProviderException("Zitadel $what failed", e)
        }

    private companion object {
        const val ORG_HEADER = "x-zitadel-orgid"
        const val ORG_ACTIVE = "ORGANIZATION_STATE_ACTIVE"
        const val ORG_INACTIVE = "ORGANIZATION_STATE_INACTIVE"
    }

    // ─── Zitadel API response models ──────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelOrgListResponse(val result: List<ZitadelOrg> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelOrg(val id: String = "", val name: String = "", val state: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelCreatedOrg(val organizationId: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelUserListResponse(val result: List<ZitadelUser> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelUserResponse(val user: ZitadelUser? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelUser(
        val id: String = "",
        val userName: String = "",
        val human: ZitadelHuman? = null,
        val details: ZitadelDetails? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelDetails(val resourceOwner: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelHuman(
        val profile: ZitadelProfile? = null,
        val email: ZitadelEmail? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelProfile(val firstName: String = "", val lastName: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelEmail(val email: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrantListResponse(val result: List<ZitadelGrant> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrant(
        val id: String = "",
        val projectId: String = "",
        val roleKeys: List<String> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrantedProjectListResponse(val result: List<ZitadelGrantedProject> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrantedProject(val projectId: String = "", val grantId: String = "")
}

/** What a role change acts on, read from Zitadel before the policy decides. */
data class RoleGrantTarget(val orgId: String, val userId: String, val grant: ZitadelService.ZitadelGrant?) {
    val currentRoleKeys: List<String> get() = grant?.roleKeys.orEmpty()
}
