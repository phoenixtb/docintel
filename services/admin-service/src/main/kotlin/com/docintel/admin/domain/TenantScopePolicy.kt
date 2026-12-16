package com.docintel.admin.domain

sealed interface TenantScopeDecision {
    data object Allowed : TenantScopeDecision
    data object OutsideCallerTenant : TenantScopeDecision
}

/**
 * A request that names a tenant may act on that tenant only if it is the caller's own tenant,
 * or if the caller is a platform admin. This rule only stops a caller from reaching another
 * tenant; which tenant operations a role may perform is OPA's decision at the gateway, and
 * operations on the whole platform are [PlatformAccessPolicy]'s.
 */
object TenantScopePolicy {
    fun check(caller: Caller, targetTenant: String): TenantScopeDecision = when {
        caller.role == CoarseRole.PLATFORM_ADMIN -> TenantScopeDecision.Allowed
        caller.tenantId == targetTenant -> TenantScopeDecision.Allowed
        else -> TenantScopeDecision.OutsideCallerTenant
    }
}
