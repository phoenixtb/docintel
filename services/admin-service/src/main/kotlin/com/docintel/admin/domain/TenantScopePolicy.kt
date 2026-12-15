package com.docintel.admin.domain

sealed interface TenantScopeDecision {
    data object Allowed : TenantScopeDecision
    data object OutsideCallerTenant : TenantScopeDecision
}

/**
 * A request that names a tenant may act on that tenant only if it is the caller's own tenant,
 * or if the caller is a platform admin. Which operations a role may perform at all is decided
 * by OPA at the gateway; this rule only stops a caller from reaching another tenant.
 */
object TenantScopePolicy {
    fun check(caller: Caller, targetTenant: String): TenantScopeDecision = when {
        caller.role == CoarseRole.PLATFORM_ADMIN -> TenantScopeDecision.Allowed
        caller.tenantId == targetTenant -> TenantScopeDecision.Allowed
        else -> TenantScopeDecision.OutsideCallerTenant
    }
}
