package com.docintel.admin.domain

/**
 * The three coarse roles a DocIntel user holds in Zitadel (project role keys). admin-service
 * reads the caller's coarse role from `X-User-Role`; the role-assignment endpoint receives a
 * target role in the same wire form.
 */
enum class CoarseRole(val wireName: String) {
    PLATFORM_ADMIN("platform_admin"),
    TENANT_ADMIN("tenant_admin"),
    TENANT_USER("tenant_user");

    companion object {
        /** Null for any name outside the three roles: the caller decides whether that is invalid input. */
        fun fromWireName(name: String): CoarseRole? = entries.firstOrNull { it.wireName == name }

        /**
         * The role a user holds given the role keys of their grant: the highest-ranked known key
         * (declaration order is rank order), and `tenant_user` when there is none, as the claims
         * action in config/zitadel/actions-v2 does.
         */
        fun highestOf(roleKeys: Collection<String>): CoarseRole =
            highestKnownOf(roleKeys) ?: TENANT_USER

        /** The highest-ranked known key, or null when [roleKeys] holds none of the three roles. */
        fun highestKnownOf(roleKeys: Collection<String>): CoarseRole? =
            entries.firstOrNull { it.wireName in roleKeys }
    }
}

/**
 * Who is calling: the tenant the request is authenticated for, the caller's coarse role, and
 * which token form authenticated it.
 */
data class Caller(val tenantId: String, val role: CoarseRole, val kind: CallerKind)
