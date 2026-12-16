package com.docintel.admin.domain

/**
 * Which response-cache entries a caller may see counted. The cache is one collection shared by
 * every tenant; its total size says how much other tenants use DocIntel, so only a caller acting
 * for the platform sees it ([PlatformAccessPolicy.actsForThePlatform]). Everyone else sees the
 * entries of their own tenant.
 */
sealed interface CacheStatsScope {
    data object AllTenants : CacheStatsScope
    data class OneTenant(val tenantId: String) : CacheStatsScope

    companion object {
        fun of(caller: Caller): CacheStatsScope =
            if (PlatformAccessPolicy.actsForThePlatform(caller)) AllTenants else OneTenant(caller.tenantId)
    }
}
