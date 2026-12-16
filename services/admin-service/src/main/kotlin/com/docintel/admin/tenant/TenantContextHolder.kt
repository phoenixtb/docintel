package com.docintel.admin.tenant

import com.docintel.admin.domain.CoarseRole

object TenantContextHolder {
    private val ctx = ThreadLocal<TenantContext>()

    /**
     * What a thread that is not serving an authenticated request acts as: no tenant, the least
     * privileged role, no caller. Database work still runs (startup, health checks), but RLS
     * shows it no tenant's rows, and [toCaller] refuses it.
     */
    val NO_REQUEST = TenantContext(tenantId = "", userRole = CoarseRole.TENANT_USER.wireName, userId = "", callerKind = null)

    fun set(context: TenantContext) = ctx.set(context)

    fun get(): TenantContext = ctx.get() ?: NO_REQUEST

    fun getTenantId(): String = get().tenantId

    fun getUserRole(): String = get().userRole

    fun clear() = ctx.remove()
}
