package com.docintel.admin.error

import com.docintel.admin.domain.PlatformAccessDenial
import com.docintel.admin.domain.RoleAssignmentDenial

/** [com.docintel.admin.domain.PlatformAccessPolicy] refused an operation on the whole platform. */
class PlatformAdminRequiredException(val reason: PlatformAccessDenial) : RuntimeException(reason.message)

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

/**
 * The user's DocIntel grant in the identity provider is deactivated. Deactivating a grant is how
 * an operator revokes a user's access, so admin-service does not rewrite or reactivate it.
 */
class RoleGrantInactiveException(val tenantId: String) :
    RuntimeException(
        "The user's DocIntel grant in tenant '$tenantId' is deactivated in the identity provider. " +
            "Reactivate it there before changing the role."
    )

/**
 * The tenant id belonged to a deleted tenant. Ids are not reused: rows written under the id
 * after deletion (by a token that was still valid) would otherwise surface in the new tenant.
 */
class TenantIdRetiredException(val tenantId: String) :
    RuntimeException("Tenant id '$tenantId' belonged to a deleted tenant and cannot be used again. Choose another tenant id.")

/** A tenant with this id already exists. */
class TenantAlreadyExistsException(val tenantId: String) :
    RuntimeException("Tenant '$tenantId' already exists.")

/** No tenant with this id exists. */
class TenantNotFoundException(val tenantId: String) :
    RuntimeException("No tenant '$tenantId'.")

/** The tenant may not be deleted: other parts of the platform fall back to it. */
class ProtectedTenantException(val tenantId: String) :
    RuntimeException("Tenant '$tenantId' is part of the platform and cannot be deleted.")

/**
 * An identity-provider organisation with the tenant's name exists that admin-service did not
 * create for this tenant, or that is deactivated. It is never adopted: adopting it would grant
 * the DocIntel project to an organisation someone else controls.
 */
class TenantOrganisationConflictException(val tenantId: String) :
    RuntimeException(
        "An identity-provider organisation named '$tenantId' already exists and cannot be used for this tenant " +
            "(it was not created for it, or it is deactivated). Choose another tenant id."
    )

/**
 * The tenant's identity-provider organisation is one admin-service must not deactivate: the
 * organisation that owns the DocIntel project, or one that holds no grant of the project.
 */
class TenantOrganisationProtectedException(val tenantId: String) :
    RuntimeException("The identity-provider organisation of tenant '$tenantId' is not a tenant organisation; it is not deactivated.")
