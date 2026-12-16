package com.docintel.document.tenant

import com.docintel.document.error.writeErrorEnvelope
import com.docintel.document.filter.CallerKind
import com.docintel.document.filter.FilterOrder
import com.docintel.document.filter.InternalAuthFilter
import com.docintel.document.filter.PublicPaths
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Builds the [TenantContext] of an authenticated request. The identity headers it reads are the
 * ones [InternalAuthFilter] answers from the verified caller
 * ([com.docintel.document.filter.IdentityHeaderRequest]), never the inbound request's own.
 *
 * A request without a tenant (`X-Tenant-Id` missing or blank) is refused with 403
 * TENANT_IDENTITY_MISSING before any handler runs. Every caller of document-service sends one:
 * the gateway refuses a token without a tenant claim, and data-loader, ingestion-service and
 * admin-service call only tenant routes, signing the tenant they act for. Falling back to a
 * shared tenant would put every such request into that tenant's data.
 *
 * A caller without a role (every SERVICE caller) has the least privileged one (`tenant_user`).
 */
@Component
@Order(FilterOrder.TENANT_CONTEXT)
class TenantContextFilter(private val objectMapper: ObjectMapper) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        if (PublicPaths.matches(request.requestURI)) {
            chain.doFilter(request, response)
            return
        }

        val callerKind = request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE) as? CallerKind
        if (callerKind == null) {
            // Reachable only if the filter order is broken: never build a context for an unauthenticated request.
            log.error("Request to '{}' reached the tenant context unauthenticated — refusing", request.requestURI)
            writeErrorEnvelope(
                response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "Request is not authenticated.", objectMapper,
            )
            return
        }

        val tenantId = request.getHeader(TENANT_HEADER)
        if (tenantId.isNullOrBlank()) {
            log.warn("Request to '{}' refused: no tenant identity (caller={})", request.requestURI, callerKind)
            writeErrorEnvelope(
                response, HttpServletResponse.SC_FORBIDDEN, TENANT_IDENTITY_MISSING,
                "The request carries no tenant identity.", objectMapper,
            )
            return
        }

        TenantContextHolder.set(
            TenantContext(
                tenantId = tenantId,
                userRole = request.getHeader("X-User-Role") ?: "tenant_user",
                userId   = request.getHeader("X-User-Id")  ?: "",
            )
        )
        try {
            chain.doFilter(request, response)
        } finally {
            TenantContextHolder.clear()
        }
    }

    companion object {
        const val TENANT_HEADER = "X-Tenant-Id"
        const val TENANT_IDENTITY_MISSING = "TENANT_IDENTITY_MISSING"
    }
}
