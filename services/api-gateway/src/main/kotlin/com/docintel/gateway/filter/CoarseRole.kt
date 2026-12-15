package com.docintel.gateway.filter

/**
 * The coarse role backends use for Postgres row-level security (`app.user_role`) and for
 * analytics scoping, forwarded as X-User-Role.
 *
 * The Zitadel action (config/zitadel/actions-v2/main.py) emits it as the "role" claim, next to
 * the fine-grained "roles" permissions it is expanded from. The gateway forwards only these
 * three values: anything else, or no claim, is the least-privileged role, which is also what
 * the action itself emits for a user without a recognised grant.
 */
enum class CoarseRole(val headerValue: String) {
    PLATFORM_ADMIN("platform_admin"),
    TENANT_ADMIN("tenant_admin"),
    TENANT_USER("tenant_user");

    companion object {
        fun fromClaim(claim: Any?): CoarseRole =
            entries.firstOrNull { it.headerValue == claim } ?: TENANT_USER
    }
}
