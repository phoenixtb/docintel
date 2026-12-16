package com.docintel.document.filter

/**
 * Order of document-service's servlet filters. Authentication runs strictly before the tenant
 * context is built, so the tenant headers are read only once a valid token has vouched for them.
 */
object FilterOrder {
    /** Request id and MDC, so that every later response, including refusals, carries the id. */
    const val REQUEST_CONTEXT = 0

    /** [InternalAuthFilter]. */
    const val INTERNAL_AUTH = 1

    /** [com.docintel.document.tenant.TenantContextFilter]. */
    const val TENANT_CONTEXT = 2
}
