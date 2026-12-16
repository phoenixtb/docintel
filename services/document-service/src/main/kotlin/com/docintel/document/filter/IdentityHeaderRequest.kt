package com.docintel.document.filter

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import java.util.Collections
import java.util.Enumeration

/**
 * A request whose identity headers are answered from the verified caller and from nowhere else.
 *
 * Controllers and [com.docintel.document.tenant.TenantContextFilter] read `X-Tenant-Id`,
 * `X-User-*` and `X-Org-*` as headers. Behind this wrapper those names return only [identity];
 * whatever the inbound request carried under them is invisible, so a header nobody signed (a
 * forged `X-User-Role`, a stray `X-User-Roles` on a service call) cannot reach a decision. All
 * other headers pass through.
 */
class IdentityHeaderRequest(
    request: HttpServletRequest,
    identity: Map<String, String>,
) : HttpServletRequestWrapper(request) {

    private val identity: Map<String, String> = identity.mapKeys { it.key.lowercase() }

    override fun getHeader(name: String): String? =
        if (isIdentityHeader(name)) identity[name.lowercase()] else super.getHeader(name)

    override fun getHeaders(name: String): Enumeration<String> =
        if (isIdentityHeader(name)) Collections.enumeration(listOfNotNull(identity[name.lowercase()]))
        else super.getHeaders(name)

    override fun getIntHeader(name: String): Int =
        if (isIdentityHeader(name)) identity[name.lowercase()]?.toInt() ?: -1 else super.getIntHeader(name)

    /** No identity header is a date; the inbound value is hidden like any other. */
    override fun getDateHeader(name: String): Long =
        if (isIdentityHeader(name)) -1 else super.getDateHeader(name)

    override fun getHeaderNames(): Enumeration<String> {
        val passedThrough = super.getHeaderNames().asSequence().filterNot { isIdentityHeader(it) }
        return Collections.enumeration((passedThrough + identity.keys).toList())
    }

    companion object {
        private val IDENTITY_PREFIXES = listOf("x-user-", "x-tenant-", "x-org-")

        fun isIdentityHeader(name: String): Boolean {
            val lower = name.lowercase()
            return IDENTITY_PREFIXES.any { lower.startsWith(it) }
        }

        /** The headers of a gateway caller: every signed field that is present. */
        fun of(identity: VerifiedIdentity): Map<String, String> = buildMap {
            if (identity.tenantId.isNotBlank()) put("X-Tenant-Id", identity.tenantId)
            put("X-User-Role", identity.role)
            put("X-User-Roles", identity.roles.joinToString(","))
            identity.userId?.let { put("X-User-Id", it) }
            identity.clearance?.let { put("X-User-Clearance", it) }
            identity.email?.let { put("X-User-Email", it) }
            identity.name?.let { put("X-User-Name", it) }
        }

        /** The headers of a service caller: the tenant its token signed, and nothing about a user. */
        fun ofService(tenantId: String): Map<String, String> =
            if (tenantId.isBlank()) emptyMap() else mapOf("X-Tenant-Id" to tenantId)
    }
}
