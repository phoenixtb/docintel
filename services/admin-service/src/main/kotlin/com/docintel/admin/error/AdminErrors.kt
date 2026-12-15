package com.docintel.admin.error

import com.docintel.admin.domain.RoleAssignmentDenial

/** The request names a tenant other than the caller's, and the caller is not a platform admin. */
class TenantScopeViolationException(val targetTenant: String) :
    RuntimeException("Access to tenant '$targetTenant' is outside the caller's tenant.")

/** [com.docintel.admin.domain.RoleAssignmentPolicy] refused the assignment. */
class RoleAssignmentForbiddenException(val reason: RoleAssignmentDenial) : RuntimeException(reason.message)

/** A role name outside the known coarse roles. */
class UnknownRoleException(role: String) :
    RuntimeException("Unknown role '$role'; expected one of platform_admin, tenant_admin, tenant_user.")

/** The identity provider call that carries out an authorised change failed. */
class IdentityProviderException(message: String, cause: Throwable) : RuntimeException(message, cause)
