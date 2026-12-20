package com.docintel.admin.service

import com.docintel.admin.domain.CoarseRole
import com.docintel.admin.dto.TenantUser
import com.docintel.admin.error.IdentityProviderException
import com.docintel.admin.error.RoleGrantInactiveException
import com.docintel.admin.error.TenantOrganisationConflictException
import com.docintel.admin.error.TenantOrganisationNotFoundException
import com.docintel.admin.error.TenantOrganisationProtectedException
import com.docintel.admin.error.TenantUserNotFoundException
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.bodyToMono
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider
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
 *                 ignore case. Zitadel keeps org names unique per instance ignoring case, so
 *                 the name finds at most one org; whether admin-service may use that org is
 *                 decided by its id (tenant creation) or its project grant (tenant deletion).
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
            // Idle connections are given up before the proxy in front of Zitadel closes them
            // (nginx, 65 s): a request sent on one that is being closed is lost.
            .clientConnector(ReactorClientHttpConnector(HttpClient.create(
                ConnectionProvider.builder("zitadel").maxIdleTime(Duration.ofSeconds(30)).build(),
            )))
            .defaultHeader("Authorization", "Bearer $serviceAccountPat")
            .defaultHeader("Content-Type", "application/json")
            .codecs { it.defaultCodecs().maxInMemorySize(2 * 1024 * 1024) }
            .build()
    }

    // ─── Tenant (org) management ──────────────────────────────────────────────

    /**
     * Makes sure [tenantId] has an active organisation with id [reservedOrgId] that holds the
     * DocIntel project grant. The organisation is created with that id when no organisation has
     * the tenant's name; an existing one is used only when its id is [reservedOrgId], which only
     * admin-service knows before it creates the organisation (see TenantOrganisationRepository).
     * A retry after a partial failure therefore finds its own organisation and adds only the
     * missing grant, while any other organisation of that name is refused, never granted.
     *
     * @throws TenantOrganisationConflictException an organisation of that name exists with
     *   another id, or it is not active (a deleted tenant's organisation is deactivated, not
     *   removed, and keeps its name)
     * @throws IdentityProviderException Zitadel not configured or failing
     */
    fun ensureTenantOrganisation(tenantId: String, reservedOrgId: String) {
        requireConfigured("tenant provisioning")
        if (projectId.isBlank()) throw IdentityProviderException("Zitadel project id not configured; cannot provision tenant $tenantId")
        val org = findOrg(tenantId) ?: createOrg(tenantId, reservedOrgId)
        if (org.id != reservedOrgId || org.state != ORG_ACTIVE) {
            throw TenantOrganisationConflictException(tenantId)
        }
        if (findProjectGrantId(org.id) == null) {
            grantProjectToOrg(org.id, listOf("tenant_admin", "tenant_user"))
        }
        log.info("Zitadel org {} for tenant {} is active and holds the project grant", org.id, tenantId)
    }

    /**
     * Deactivates the tenant's organisation, so its users can no longer sign in. A tenant
     * without an organisation, or whose organisation is already inactive, needs
     * no call. Only a tenant organisation is deactivated: one that holds the DocIntel project
     * through a project grant and does not own the project.
     *
     * @throws TenantOrganisationProtectedException the organisation owns the DocIntel project
     *   (read from Zitadel: the project's resource owner) or holds no grant of it
     * @throws IdentityProviderException Zitadel not configured or failing
     */
    fun deactivateTenantOrganisation(tenantId: String) {
        requireConfigured("tenant deactivation")
        if (projectId.isBlank()) throw IdentityProviderException("Zitadel project id not configured; cannot deactivate tenant $tenantId")
        val org = findOrg(tenantId) ?: run {
            log.warn("No Zitadel org for tenant {}; nothing to deactivate", tenantId)
            return
        }
        if (org.state == ORG_INACTIVE) {
            log.info("Zitadel org {} for tenant {} is already inactive", org.id, tenantId)
            return
        }
        if (org.id == projectOwnerOrgId() || findProjectGrantId(org.id) == null) {
            throw TenantOrganisationProtectedException(tenantId)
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
     * The users of the tenant's organisation with the coarse role their tokens carry permissions
     * for; empty when the tenant has no organisation. A user without an active DocIntel grant
     * holding a known role key gets no permissions from the claims action, so their `role` is
     * empty rather than `tenant_user`. Users are read in pages of [USER_PAGE_SIZE]; each user's
     * role costs one grant search, so the list takes 1 + pages + users calls.
     *
     * @throws IdentityProviderException Zitadel not configured or failing, including a failed
     *   grant lookup for any one user: a user listed with a guessed role would be wrong
     */
    fun getUsersByTenant(tenantId: String): List<TenantUser> {
        requireConfigured("user listing")
        val orgId = findOrg(tenantId)?.id ?: return emptyList()
        return searchUsers(tenantId, orgId).map { user ->
            TenantUser(
                id = user.id,
                email = user.human?.email?.email ?: "",
                username = user.userName,
                name = "${user.human?.profile?.firstName ?: ""} ${user.human?.profile?.lastName ?: ""}".trim(),
                role = effectiveRole(searchUserGrant(user.id, orgId)),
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
        return RoleGrantTarget(tenantId = tenantId, orgId = orgId, userId = userId, grant = searchUserGrant(userId, orgId))
    }

    /**
     * Replaces the roles of the target's existing grant, or adds a grant if it has none.
     *
     * @throws RoleGrantInactiveException the existing grant is not active: rewriting its roles
     *   would answer success while the user still has no access, and reactivating it would undo
     *   an operator's revoke
     */
    fun writeRoleGrant(target: RoleGrantTarget, role: String) {
        val grant = target.grant
        if (grant != null && !grant.isActive) {
            log.warn("Refused a role change for user {} in org {}: grant {} is {}", target.userId, target.orgId, grant.id, grant.state)
            throw RoleGrantInactiveException(target.tenantId)
        }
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

    /**
     * Creates the tenant's organisation with the caller-chosen id [orgId] (v2 AddOrganization,
     * field `organizationId`). Zitadel answers 409 when an organisation of that name or id
     * already exists; that happens when another organisation of the name appeared after
     * [findOrg] looked, or a concurrent creation of the same tenant won. The organisation then
     * found under the name is returned for the caller to check, and none found is a failure.
     */
    private fun createOrg(tenantId: String, orgId: String): ZitadelOrg {
        val resp = remote("organisation creation for tenant $tenantId") {
            try {
                client.post().uri("/v2/organizations")
                    .bodyValue(mapOf("name" to tenantId, "organizationId" to orgId))
                    .retrieve()
                    .bodyToMono<ZitadelCreatedOrg>()
                    .timeout(timeout)
                    .block()
            } catch (e: WebClientResponseException.Conflict) {
                null
            }
        }
        if (resp == null) {
            log.info("Zitadel already has an org named {} or with id {}; looking it up again", tenantId, orgId)
            return findOrg(tenantId)
                ?: throw IdentityProviderException("Zitadel refused to create org $orgId for tenant $tenantId as existing, but none has its name")
        }
        if (resp.organizationId != orgId) {
            throw IdentityProviderException("Zitadel created org '${resp.organizationId}' for tenant $tenantId, not the requested $orgId")
        }
        log.info("Created Zitadel org {} for tenant {}", orgId, tenantId)
        return ZitadelOrg(id = orgId, name = tenantId, state = ORG_ACTIVE)
    }

    /** The id of the organisation that owns the DocIntel project: the project's resource owner. */
    private fun projectOwnerOrgId(): String {
        val resp = remote("project lookup") {
            client.get().uri("/management/v1/projects/{projectId}", projectId)
                .retrieve()
                .bodyToMono<ZitadelProjectResponse>()
                .timeout(timeout)
                .block()
        }
        return resp?.project?.details?.resourceOwner?.takeIf { it.isNotBlank() }
            ?: throw IdentityProviderException("Zitadel returned no owner for project $projectId")
    }

    /**
     * Every user of [orgId], read page by page: Zitadel caps one search at its configured
     * limit (1000 by default), and an unpaged search would silently drop the rest. Pages are
     * ordered by creation date so that a user created during the listing does not shift the
     * users already read. Reading stops at the first page shorter than [USER_PAGE_SIZE];
     * `details.totalResult` is not consulted, because an answer without it would end the
     * listing after one page.
     */
    private fun searchUsers(tenantId: String, orgId: String): List<ZitadelUser> {
        val users = mutableListOf<ZitadelUser>()
        while (true) {
            val offset = users.size
            val page = remote("user search for tenant $tenantId") {
                client.post()
                    .uri("/management/v1/users/_search")
                    .header(ORG_HEADER, orgId)
                    .bodyValue(
                        mapOf(
                            "query" to mapOf("offset" to offset, "limit" to USER_PAGE_SIZE, "asc" to true),
                            "sortingColumn" to "USER_FIELD_NAME_CREATION_DATE",
                        )
                    )
                    .retrieve()
                    .bodyToMono<ZitadelUserListResponse>()
                    .timeout(timeout)
                    .block()
            }
            val result = page?.result.orEmpty()
            users += result
            if (result.size < USER_PAGE_SIZE) return users
        }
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

    /** `""` unless [grant] is active and names a known role: what the claims action would count. */
    private fun effectiveRole(grant: ZitadelGrant?): String =
        grant?.takeIf { it.isActive }?.let { CoarseRole.highestKnownOf(it.roleKeys)?.wireName } ?: ""

    /**
     * The user's grant on the DocIntel project inside [orgId], in any state, or null if it has none.
     * Zitadel holds one grant per user and project; should it ever list more, an active one wins.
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
        val grants = resp?.result.orEmpty().filter { it.projectId == projectId }
        return grants.firstOrNull { it.isActive } ?: grants.firstOrNull()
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

    companion object {
        const val GRANT_ACTIVE = "USER_GRANT_STATE_ACTIVE"
        private const val ORG_HEADER = "x-zitadel-orgid"
        private const val ORG_ACTIVE = "ORGANIZATION_STATE_ACTIVE"
        private const val ORG_INACTIVE = "ORGANIZATION_STATE_INACTIVE"
        private const val USER_PAGE_SIZE = 100
    }

    // ─── Zitadel API response models ──────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelOrgListResponse(val result: List<ZitadelOrg> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelOrg(val id: String = "", val name: String = "", val state: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelCreatedOrg(val organizationId: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelProjectResponse(val project: ZitadelProject? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelProject(val id: String = "", val details: ZitadelDetails? = null)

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

    /** `state` is `USER_GRANT_STATE_ACTIVE` or `_INACTIVE` (v1UserGrantState); anything else is not active. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrant(
        val id: String = "",
        val projectId: String = "",
        val roleKeys: List<String> = emptyList(),
        val state: String = "",
    ) {
        val isActive: Boolean get() = state == GRANT_ACTIVE
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrantedProjectListResponse(val result: List<ZitadelGrantedProject> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ZitadelGrantedProject(val projectId: String = "", val grantId: String = "")
}

/** What a role change acts on, read from Zitadel before the policy decides. */
data class RoleGrantTarget(val tenantId: String, val orgId: String, val userId: String, val grant: ZitadelService.ZitadelGrant?) {
    val currentRoleKeys: List<String> get() = grant?.roleKeys.orEmpty()
}
