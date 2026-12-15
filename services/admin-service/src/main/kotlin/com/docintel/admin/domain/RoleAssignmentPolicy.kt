package com.docintel.admin.domain

sealed interface RoleAssignmentDecision {
    data object Allowed : RoleAssignmentDecision
    data class Denied(val reason: RoleAssignmentDenial) : RoleAssignmentDecision
}

enum class RoleAssignmentDenial(val message: String) {
    CALLER_CANNOT_ASSIGN_ROLES("Only tenant admins and platform admins may assign roles."),
    OUTSIDE_CALLER_TENANT("A tenant admin may assign roles only inside their own tenant."),
    PLATFORM_ADMIN_RESERVED("Only a platform admin may assign the platform_admin role."),
    TARGET_IS_PLATFORM_ADMIN("Only a platform admin may change the role of a platform admin."),
}

/**
 * Who may give a user which role:
 * - a platform admin may assign any role in any tenant, to anyone;
 * - a tenant admin may assign `tenant_admin` or `tenant_user`, only in their own tenant, and
 *   not to a user who currently is a platform admin (that would revoke `platform_admin`);
 * - a tenant user may assign nothing.
 *
 * Unknown role names never reach this rule: they are rejected when the request is parsed
 * ([CoarseRole.fromWireName]).
 */
object RoleAssignmentPolicy {

    /**
     * The part of [decide] that needs no knowledge of the target user, so a request it denies
     * is refused before the identity provider is asked anything.
     */
    fun decideBeforeLookup(caller: Caller, targetTenant: String, requestedRole: CoarseRole): RoleAssignmentDecision =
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

    /** The full rule, given the role the target user holds now ([CoarseRole.highestOf] its grant). */
    fun decide(
        caller: Caller,
        targetTenant: String,
        requestedRole: CoarseRole,
        targetCurrentRole: CoarseRole,
    ): RoleAssignmentDecision {
        val withoutTarget = decideBeforeLookup(caller, targetTenant, requestedRole)
        return when {
            withoutTarget is RoleAssignmentDecision.Denied -> withoutTarget
            caller.role != CoarseRole.PLATFORM_ADMIN && targetCurrentRole == CoarseRole.PLATFORM_ADMIN ->
                RoleAssignmentDecision.Denied(RoleAssignmentDenial.TARGET_IS_PLATFORM_ADMIN)
            else -> RoleAssignmentDecision.Allowed
        }
    }
}
