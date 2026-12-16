package com.docintel.admin.domain

sealed interface PlatformAccessDecision {
    data object Allowed : PlatformAccessDecision
    data class Denied(val reason: PlatformAccessDenial) : PlatformAccessDecision
}

enum class PlatformAccessDenial(val message: String) {
    NOT_PLATFORM_ADMIN("This operation acts on the whole platform; it requires the platform_admin role."),
    SERVICE_CALLER("This operation acts on the whole platform; no backend service may call it."),
}

/**
 * Who may perform an operation that acts on the whole platform rather than on one tenant
 * (tenant lifecycle, platform settings, platform model profiles, the shared response cache).
 *
 * - A GATEWAY caller needs the `platform_admin` role. OPA applies the same rule at the gateway;
 *   this check holds when a route or policy there is missing or wrong.
 * - A SERVICE caller is refused: its token is signed for one tenant, and no backend service calls
 *   a platform-wide admin-service operation. A service that needs one must be added here
 *   explicitly, per operation.
 */
object PlatformAccessPolicy {

    fun check(caller: Caller): PlatformAccessDecision = when (caller.kind) {
        CallerKind.SERVICE -> PlatformAccessDecision.Denied(PlatformAccessDenial.SERVICE_CALLER)
        CallerKind.GATEWAY ->
            if (caller.role == CoarseRole.PLATFORM_ADMIN) PlatformAccessDecision.Allowed
            else PlatformAccessDecision.Denied(PlatformAccessDenial.NOT_PLATFORM_ADMIN)
    }

    /** True when [check] would allow [caller]: a user with `platform_admin`, never a service. */
    fun actsForThePlatform(caller: Caller): Boolean = check(caller) == PlatformAccessDecision.Allowed
}
