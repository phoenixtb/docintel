package com.docintel.admin.tenant

import com.docintel.admin.domain.CallerKind

/**
 * The identity a thread acts under. A blank [tenantId] means no tenant: row-level security then
 * matches no tenant's rows. [callerKind] is null when the thread is not serving an authenticated
 * request.
 */
data class TenantContext(
    val tenantId: String,
    val userRole: String,
    val userId: String,
    val callerKind: CallerKind?,
)
