package com.docintel.admin.controller

import com.docintel.admin.domain.CacheStatsScope
import com.docintel.admin.domain.CoarseRole
import com.docintel.admin.dto.*
import com.docintel.admin.error.TenantNotFoundException
import com.docintel.admin.error.UnknownRoleException
import com.docintel.admin.error.notFound
import com.docintel.admin.service.ActiveModelsService
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.HealthService
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.PlatformSettingsService
import com.docintel.admin.service.StatsService
import com.docintel.admin.service.TenantManagementService
import com.docintel.admin.service.UserPreferencesService
import com.docintel.admin.tenant.PlatformOnly
import com.docintel.admin.tenant.TenantContextHolder
import com.docintel.admin.tenant.toCaller
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.*

/**
 * Authorisation inside admin-service, behind OPA at the gateway:
 * - [PlatformOnly] handlers act on the whole platform: a user with platform_admin only
 *   (PlatformAccessPolicy).
 * - Handlers with a `{tenantId}` path variable act on that tenant: the caller's own, or any for a
 *   platform admin (TenantScopePolicy); role assignment is RoleAssignmentPolicy as well.
 * - The rest act on the caller's own tenant or user, taken from the authenticated headers.
 */
@Validated
@RestController
@RequestMapping("/internal")
class AdminController(
    private val healthService: HealthService,
    private val cacheService: CacheService,
    private val statsService: StatsService,
    private val tenantManagementService: TenantManagementService,
    private val platformSettingsService: PlatformSettingsService,
    private val userPreferencesService: UserPreferencesService,
    private val modelProfileService: ModelProfileService,
    private val activeModelsService: ActiveModelsService,
) {
    /**
     * System health check with component status.
     */
    @GetMapping("/health")
    fun health(): ResponseEntity<SystemHealth> {
        return ResponseEntity.ok(healthService.checkSystemHealth())
    }

    /**
     * System statistics.
     */
    @PlatformOnly
    @GetMapping("/stats")
    fun stats(): ResponseEntity<SystemStats> {
        return ResponseEntity.ok(statsService.getSystemStats(currentCacheScope()))
    }

    /**
     * Response-cache statistics: the whole cache for a platform admin, the caller's tenant's
     * entries for anyone else.
     */
    @GetMapping("/cache/stats")
    fun cacheStats(): ResponseEntity<CacheStats> {
        return ResponseEntity.ok(cacheService.getCacheStats(currentCacheScope()))
    }

    /**
     * Clear all cache entries, of every tenant.
     */
    @PlatformOnly
    @PostMapping("/cache/clear")
    fun clearCache(): ResponseEntity<ClearCacheResponse> {
        return ResponseEntity.ok(cacheService.clearAllCache())
    }

    /**
     * Clear cache entries for a specific tenant.
     */
    @PostMapping("/cache/clear/{tenantId}")
    fun clearTenantCache(@PathVariable tenantId: String): ResponseEntity<ClearCacheResponse> {
        return ResponseEntity.ok(cacheService.clearTenantCache(tenantId))
    }

    /**
     * List all tenants.
     */
    @PlatformOnly
    @GetMapping("/tenants")
    fun listTenants(): ResponseEntity<List<TenantSummary>> {
        return ResponseEntity.ok(statsService.listTenants())
    }

    /**
     * Get usage statistics for a specific tenant.
     */
    @GetMapping("/tenants/{tenantId}/usage")
    fun getTenantUsage(@PathVariable tenantId: String): ResponseEntity<TenantUsage> {
        val usage = statsService.getTenantUsage(tenantId) ?: throw TenantNotFoundException(tenantId)
        return ResponseEntity.ok(usage)
    }

    /**
     * Create a new tenant (tenant row + Zitadel organisation with the project grant).
     */
    @PlatformOnly
    @PostMapping("/tenants")
    fun createTenant(@Valid @RequestBody req: CreateTenantRequest): ResponseEntity<TenantSummary> {
        val tenant = tenantManagementService.createTenant(req)
        return ResponseEntity.ok(tenant)
    }

    /**
     * Update tenant name and/or quotas.
     */
    @PlatformOnly
    @PutMapping("/tenants/{tenantId}")
    fun updateTenant(
        @PathVariable tenantId: String,
        @Valid @RequestBody req: UpdateTenantRequest
    ): ResponseEntity<TenantSummary> {
        val tenant = tenantManagementService.updateTenant(tenantId, req) ?: throw TenantNotFoundException(tenantId)
        return ResponseEntity.ok(tenant)
    }

    /**
     * Ask for a tenant's deletion. 202: the deletion is recorded and worked through in the
     * background; `GET /tenants/{tenantId}/deletion` shows how far it has got.
     */
    @PlatformOnly
    @DeleteMapping("/tenants/{tenantId}")
    fun deleteTenant(@PathVariable tenantId: String): ResponseEntity<TenantDeletion> =
        ResponseEntity.accepted().body(tenantManagementService.requestDeletion(tenantId))

    /**
     * The state of a tenant's deletion; still answers after the tenant is gone. 404 when no
     * deletion of this tenant was ever requested.
     */
    @PlatformOnly
    @GetMapping("/tenants/{tenantId}/deletion")
    fun getTenantDeletion(@PathVariable tenantId: String): ResponseEntity<TenantDeletion> =
        tenantManagementService.deletionOf(tenantId)?.let { ResponseEntity.ok(it) }
            ?: throw notFound("TENANT_DELETION_NOT_FOUND", "No deletion of tenant '$tenantId' was ever requested.")

    /**
     * List users for a tenant (sourced from Zitadel).
     */
    @GetMapping("/tenants/{tenantId}/users")
    fun getTenantUsers(@PathVariable tenantId: String): ResponseEntity<List<TenantUser>> {
        return ResponseEntity.ok(tenantManagementService.getTenantUsers(tenantId))
    }

    /**
     * Update a user's role within a tenant. Who may assign which role is RoleAssignmentPolicy;
     * an unknown role name is 400 UNKNOWN_ROLE.
     */
    @PutMapping("/tenants/{tenantId}/users/{userId}/role")
    fun updateUserRole(
        @PathVariable tenantId: String,
        @PathVariable userId: String,
        @RequestBody req: UpdateUserRoleRequest
    ): ResponseEntity<Void> {
        val requestedRole = CoarseRole.fromWireName(req.role) ?: throw UnknownRoleException(req.role)
        tenantManagementService.updateUserRole(TenantContextHolder.get().toCaller(), tenantId, userId, requestedRole)
        return ResponseEntity.ok().build()
    }

    // -----------------------------------------------------------------------
    // Platform-level settings
    // -----------------------------------------------------------------------

    /**
     * Get platform-wide settings (e.g. global LLM model override).
     */
    @PlatformOnly
    @GetMapping("/platform/settings")
    fun getPlatformSettings(): ResponseEntity<PlatformSettings> =
        ResponseEntity.ok(platformSettingsService.getPlatformSettings())

    /**
     * Update platform-wide settings.
     * Setting llmModel=null reverts to "Tenant Choice".
     * Cache invalidation is handled by the UI (separate cache/clear call).
     */
    @PlatformOnly
    @PutMapping("/platform/settings")
    fun updatePlatformSettings(
        @RequestBody req: UpdatePlatformSettingsRequest
    ): ResponseEntity<PlatformSettings> =
        ResponseEntity.ok(platformSettingsService.updatePlatformSettings(req))

    // -----------------------------------------------------------------------
    // Tenant-level model settings (which roles: OPA; which tenant: OPA and TenantScopeInterceptor)
    // -----------------------------------------------------------------------

    /**
     * Get model settings for a specific tenant.
     */
    @GetMapping("/tenants/{tenantId}/settings")
    fun getTenantSettings(
        @PathVariable tenantId: String
    ): ResponseEntity<TenantSettings> {
        return ResponseEntity.ok(platformSettingsService.getTenantSettings(tenantId))
    }

    /**
     * Update model preference for a specific tenant.
     * Setting llmModel=null clears the preference (falls back to platform/default).
     * Cache invalidation is handled by the UI (separate cache/clear call).
     */
    @PatchMapping("/tenants/{tenantId}/settings")
    fun updateTenantSettings(
        @PathVariable tenantId: String,
        @RequestBody req: UpdateTenantSettingsRequest
    ): ResponseEntity<TenantSettings> =
        ResponseEntity.ok(platformSettingsService.updateTenantSettings(tenantId, req))

    // -----------------------------------------------------------------------
    // User-level preferences (any authenticated user), keyed by the X-User-Id and X-Tenant-Id
    // headers the API gateway sets from the validated token.
    // -----------------------------------------------------------------------

    @GetMapping("/users/me/preferences")
    fun getMyPreferences(
        @RequestHeader("X-User-Id") userId: String,
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): ResponseEntity<UserPreferences> =
        ResponseEntity.ok(userPreferencesService.getPreferences(userId, tenantId))

    @PatchMapping("/users/me/preferences")
    fun updateMyPreferences(
        @RequestHeader("X-User-Id") userId: String,
        @RequestHeader("X-Tenant-Id") tenantId: String,
        @RequestBody req: UpdateUserPreferencesRequest,
    ): ResponseEntity<UserPreferences> =
        ResponseEntity.ok(userPreferencesService.updatePreferences(userId, tenantId, req))

    // -----------------------------------------------------------------------
    // Model Profiles — sampling parameter overrides per model pattern.
    // Platform profiles (/model-profiles): platform-only; these handlers never touch a
    // tenant-scoped row. Tenant profiles (/tenants/{tenantId}/model-profiles): own tenant.
    // Cache invalidation is UI-driven (caller calls DELETE /model-profiles-cache on rag-service).
    // -----------------------------------------------------------------------

    @PlatformOnly
    @GetMapping("/model-profiles")
    fun listPlatformProfiles(): ResponseEntity<List<ModelProfile>> =
        ResponseEntity.ok(modelProfileService.listPlatformProfiles())

    @PlatformOnly
    @PostMapping("/model-profiles")
    fun createPlatformProfile(@RequestBody req: UpsertModelProfileRequest): ResponseEntity<ModelProfile> =
        ResponseEntity.ok(modelProfileService.createPlatformProfile(req))

    /** Returns 404 if no platform profile has this id, including when a tenant profile does. */
    @PlatformOnly
    @PutMapping("/model-profiles/{id}")
    fun updateProfile(
        @PathVariable id: String,
        @RequestBody req: UpsertModelProfileRequest,
    ): ResponseEntity<ModelProfile> {
        val updated = modelProfileService.updatePlatformProfile(id, req) ?: throw noModelProfile()
        return ResponseEntity.ok(updated)
    }

    /** Returns 404 if no platform profile has this id, including when a tenant profile does. */
    @PlatformOnly
    @DeleteMapping("/model-profiles/{id}")
    fun deleteProfile(@PathVariable id: String): ResponseEntity<Void> {
        if (!modelProfileService.deletePlatformProfile(id)) throw noModelProfile()
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/tenants/{tenantId}/model-profiles")
    fun listTenantProfiles(@PathVariable tenantId: String): ResponseEntity<List<ModelProfile>> =
        ResponseEntity.ok(modelProfileService.listTenantProfiles(tenantId))

    @PostMapping("/tenants/{tenantId}/model-profiles")
    fun createTenantProfile(
        @PathVariable tenantId: String,
        @RequestBody req: UpsertModelProfileRequest,
    ): ResponseEntity<ModelProfile> =
        ResponseEntity.ok(modelProfileService.createTenantProfile(tenantId, req))

    /**
     * Update a tenant-owned model profile.
     * Returns 404 if the profile doesn't exist or belongs to a different tenant/scope.
     */
    @PutMapping("/tenants/{tenantId}/model-profiles/{id}")
    fun updateTenantProfile(
        @PathVariable tenantId: String,
        @PathVariable id: String,
        @RequestBody req: UpsertModelProfileRequest,
    ): ResponseEntity<ModelProfile> {
        val updated = modelProfileService.updateTenantProfile(tenantId, id, req) ?: throw noModelProfile()
        return ResponseEntity.ok(updated)
    }

    /**
     * Delete a tenant-owned model profile.
     * Returns 404 if the profile doesn't exist or belongs to a different tenant/scope.
     */
    @DeleteMapping("/tenants/{tenantId}/model-profiles/{id}")
    fun deleteTenantProfile(
        @PathVariable tenantId: String,
        @PathVariable id: String,
    ): ResponseEntity<Void> {
        if (!modelProfileService.deleteTenantProfile(tenantId, id)) throw noModelProfile()
        return ResponseEntity.noContent().build()
    }

    /**
     * Seed a tenant's model profiles from platform defaults.
     * Idempotent — only copies patterns not already present.
     */
    @PostMapping("/tenants/{tenantId}/model-profiles/seed")
    fun seedTenantProfiles(@PathVariable tenantId: String): ResponseEntity<List<ModelProfile>> =
        ResponseEntity.ok(modelProfileService.seedTenantProfiles(tenantId))

    // -----------------------------------------------------------------------
    // Active Models — env-configured chat / vlm / embed / rerank models
    // surfaced for the UI's "Active Models" panel (Tune… buttons).
    // Read-only; source of truth is the deployment env, not the DB.
    // -----------------------------------------------------------------------

    @GetMapping("/active-models")
    fun getActiveModels(
        @RequestHeader("X-Tenant-Id") tenantId: String,
    ): ResponseEntity<ActiveModels> =
        ResponseEntity.ok(activeModelsService.get(tenantId))

    private fun currentCacheScope(): CacheStatsScope = CacheStatsScope.of(TenantContextHolder.get().toCaller())

    // A platform profile's id asked for as a tenant's, or the reverse, is the same answer.
    private fun noModelProfile() = notFound("MODEL_PROFILE_NOT_FOUND", "The model profile does not exist.")
}
