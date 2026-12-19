package com.docintel.document.domain

/**
 * The shape of a tenant id (docs/contracts/tenant-id.md). A tenant id becomes part of an S3
 * bucket name (`docintel-{id}`, at most 63 characters, no underscore, no trailing hyphen), of
 * a Qdrant collection name and of URLs, so it is checked where it enters the system.
 * The same rule is kept in api-gateway, admin-service and document-service; `TenantIdTest`
 * in each runs the cases of the contract.
 */
object TenantId {
    const val PATTERN = "^[a-z0-9][a-z0-9-]{0,51}[a-z0-9]$"
    private val regex = Regex(PATTERN)

    fun isValid(id: String?): Boolean = id != null && regex.matches(id)
}
