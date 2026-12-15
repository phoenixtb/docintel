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
    }
}

/** Who is calling: the tenant the gateway resolved from the token, and the caller's coarse role. */
data class Caller(val tenantId: String, val role: CoarseRole)
