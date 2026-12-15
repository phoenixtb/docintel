package com.docintel.admin.domain

sealed interface RoleAssignmentDecision {
    data object Allowed : RoleAssignmentDecision
    data class Denied(val reason: RoleAssignmentDenial) : RoleAssignmentDecision
}

enum class RoleAssignmentDenial(val message: String) {
    CALLER_CANNOT_ASSIGN_ROLES("Only tenant admins and platform admins may assign roles."),
    OUTSIDE_CALLER_TENANT("A tenant admin may assign roles only inside their own tenant."),
    PLATFORM_ADMIN_RESERVED("Only a platform admin may assign the platform_admin role."),
}

/**
 * Who may give a user which role:
 * - a platform admin may assign any role in any tenant;
 * - a tenant admin may assign `tenant_admin` or `tenant_user`, only in their own tenant;
 * - a tenant user may assign nothing.
 *
 * Unknown role names never reach this rule: they are rejected when the request is parsed
 * ([CoarseRole.fromWireName]).
 *
 * The target user's current role is not an input. A tenant admin could therefore demote a
 * user who is currently a platform admin, if that user's grant lives in the tenant admin's
 * own organisation; see the open decision in the maintainer mental model.
 */
object RoleAssignmentPolicy {
    fun decide(caller: Caller, targetTenant: String, requestedRole: CoarseRole): RoleAssignmentDecision =
        when (caller.role) {
            CoarseRole.PLATFORM_ADMIN -> RoleAssignmentDecision.Allowed
            CoarseRole.TENANT_USER -> RoleAssignmentDecision.Denied(RoleAssignmentDenial.CALLER_CANNOT_ASSIGN_ROLES)
            CoarseRole.TENANT_ADMIN -> when {
                caller.tenantId != targetTenant ->
                    RoleAssignmentDecision.Denied(RoleAssignmentDenial.OUTSIDE_CALLER_TENANT)
                requestedRole == CoarseRole.PLATFORM_ADMIN ->
                    RoleAssignmentDecision.Denied(RoleAssignmentDenial.PLATFORM_ADMIN_RESERVED)
                else -> RoleAssignmentDecision.Allowed
            }
        }
}
