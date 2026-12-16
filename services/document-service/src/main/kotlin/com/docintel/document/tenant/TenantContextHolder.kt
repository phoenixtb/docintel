package com.docintel.document.tenant

object TenantContextHolder {
    private val ctx = ThreadLocal<TenantContext>()

    /**
     * What a thread acts as before anything set a context (schedulers, stream consumers, startup):
     * no tenant and the least privileged role. RLS shows it no tenant's rows; a scheduler that
     * needs every tenant's rows elevates explicitly with [setUserRole].
     */
    val NO_REQUEST = TenantContext(tenantId = "", userRole = "tenant_user", userId = "")

    fun set(context: TenantContext) = ctx.set(context)

    fun get(): TenantContext = ctx.get() ?: NO_REQUEST

    fun getTenantId(): String = get().tenantId

    /** The current tenant, for code that must not run without one. */
    fun requireTenantId(): String =
        getTenantId().also { check(it.isNotBlank()) { "No tenant on this thread" } }

    fun getUserRole(): String = get().userRole

    fun setTenantId(tenantId: String) = ctx.set(get().copy(tenantId = tenantId))

    fun setUserRole(role: String) = ctx.set(get().copy(userRole = role))

    fun clear() = ctx.remove()
}
