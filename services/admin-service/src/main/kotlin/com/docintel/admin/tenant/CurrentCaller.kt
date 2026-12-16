package com.docintel.admin.tenant

import com.docintel.admin.domain.Caller
import com.docintel.admin.domain.CoarseRole

/**
 * The caller as the domain rules see it. A role header outside the three coarse roles is
 * treated as the least privileged role rather than rejected, matching [TenantContextFilter]'s
 * default when the header is absent.
 *
 * Fails on a context with no authenticated caller: an authorisation decision about nobody is a
 * programming error, not a denial.
 */
fun TenantContext.toCaller(): Caller =
    Caller(
        tenantId = tenantId,
        role = CoarseRole.fromWireName(userRole) ?: CoarseRole.TENANT_USER,
        kind = checkNotNull(callerKind) { "No authenticated caller on this thread" },
    )
