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

/** The identity provider is not configured, unreachable, too slow, or rejected a call. */
class IdentityProviderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The identity provider has no organisation for the tenant. */
class TenantOrganisationNotFoundException(val tenantId: String) :
    RuntimeException("The identity provider has no organisation for tenant '$tenantId'.")

/**
 * The user does not exist in the tenant's organisation. Raised alike for a user who does not
 * exist and one who belongs to another organisation, so the answer reveals nothing about other
 * tenants.
 */
class TenantUserNotFoundException(val tenantId: String) :
    RuntimeException("No user with that id in tenant '$tenantId'.")
