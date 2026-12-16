package com.docintel.admin.controller

import com.docintel.admin.domain.CoarseRole
import com.docintel.admin.dto.*
import com.docintel.admin.error.UnknownRoleException
import com.docintel.admin.service.ActiveModelsService
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.HealthService
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.PlatformSettingsService
import com.docintel.admin.service.StatsService
import com.docintel.admin.service.TenantManagementService
import com.docintel.admin.service.UserPreferencesService
import com.docintel.admin.tenant.TenantContextHolder
import com.docintel.admin.tenant.toCaller
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.*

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
    @GetMapping("/stats")
    fun stats(): ResponseEntity<SystemStats> {
        return ResponseEntity.ok(statsService.getSystemStats())
    }

    /**
     * Cache statistics.
     */
    @GetMapping("/cache/stats")
    fun cacheStats(): ResponseEntity<CacheStats> {
        return ResponseEntity.ok(cacheService.getCacheStats())
    }

    /**
     * Clear all cache entries.
     */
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
    @GetMapping("/tenants")
    fun listTenants(): ResponseEntity<List<TenantSummary>> {
        return ResponseEntity.ok(statsService.listTenants())
    }

    /**
     * Get usage statistics for a specific tenant.
     */
    @GetMapping("/tenants/{tenantId}/usage")
    fun getTenantUsage(@PathVariable tenantId: String): ResponseEntity<TenantUsage> {
        val usage = statsService.getTenantUsage(tenantId)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(usage)
    }

    /**
     * Create a new tenant (tenant row + Zitadel organisation with the project grant).
     */
    @PostMapping("/tenants")
    fun createTenant(@Valid @RequestBody req: CreateTenantRequest): ResponseEntity<TenantSummary> {
        val tenant = tenantManagementService.createTenant(req)
        return ResponseEntity.ok(tenant)
    }

    /**
     * Update tenant name and/or quotas.
     */
    @PutMapping("/tenants/{tenantId}")
    fun updateTenant(
        @PathVariable tenantId: String,
        @Valid @RequestBody req: UpdateTenantRequest
    ): ResponseEntity<TenantSummary> {
        val tenant = tenantManagementService.updateTenant(tenantId, req)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(tenant)
    }

    /**
     * Delete a tenant and all associated data.
     */
    @DeleteMapping("/tenants/{tenantId}")
    fun deleteTenant(@PathVariable tenantId: String): ResponseEntity<DeleteTenantResponse> {
        val result = tenantManagementService.deleteTenant(tenantId)
        return if (result.success) ResponseEntity.ok(result)
        else ResponseEntity.notFound().build()
    }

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
    // Platform-level settings (platform_admin only — enforced by OPA)
    // -----------------------------------------------------------------------

    /**
     * Get platform-wide settings (e.g. global LLM model override).
     */
    @GetMapping("/platform/settings")
    fun getPlatformSettings(): ResponseEntity<PlatformSettings> =
        ResponseEntity.ok(platformSettingsService.getPlatformSettings())

    /**
     * Update platform-wide settings.
     * Setting llmModel=null reverts to "Tenant Choice".
     * Cache invalidation is handled by the UI (separate cache/clear call).
     */
    @PutMapping("/platform/settings")
    fun updatePlatformSettings(
        @RequestBody req: UpdatePlatformSettingsRequest
    ): ResponseEntity<PlatformSettings> =
        ResponseEntity.ok(platformSettingsService.updatePlatformSettings(req))

    // -----------------------------------------------------------------------
    // Tenant-level model settings (tenant_admin for own tenant — permission enforced by OPA,
    // tenant by OPA and TenantScopeInterceptor)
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
    // User-level preferences (any authenticated user — enforced by OPA)
    // X-User-Id and X-Tenant-Id headers are injected by the API gateway.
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
    // Platform profiles: platform_admin only.
    // Tenant profiles: tenant_admin for own tenant.
    // Cache invalidation is UI-driven (caller calls DELETE /model-profiles-cache on rag-service).
    // -----------------------------------------------------------------------

    @GetMapping("/model-profiles")
    fun listPlatformProfiles(): ResponseEntity<List<ModelProfile>> =
        ResponseEntity.ok(modelProfileService.listPlatformProfiles())

    @PostMapping("/model-profiles")
    fun createPlatformProfile(@RequestBody req: UpsertModelProfileRequest): ResponseEntity<ModelProfile> =
        ResponseEntity.ok(modelProfileService.createPlatformProfile(req))

    @PutMapping("/model-profiles/{id}")
    fun updateProfile(
        @PathVariable id: String,
        @RequestBody req: UpsertModelProfileRequest,
    ): ResponseEntity<ModelProfile> {
        val updated = modelProfileService.updateProfile(id, req)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(updated)
    }

    @DeleteMapping("/model-profiles/{id}")
    fun deleteProfile(@PathVariable id: String): ResponseEntity<Void> {
        return if (modelProfileService.deleteProfile(id)) ResponseEntity.noContent().build()
        else ResponseEntity.notFound().build()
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
        val updated = modelProfileService.updateTenantProfile(tenantId, id, req)
            ?: return ResponseEntity.notFound().build()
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
        return if (modelProfileService.deleteTenantProfile(tenantId, id))
            ResponseEntity.noContent().build()
        else ResponseEntity.notFound().build()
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
}
