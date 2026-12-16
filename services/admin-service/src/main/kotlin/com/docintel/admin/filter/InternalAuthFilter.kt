package com.docintel.admin.filter

import com.docintel.admin.domain.CallerKind
import com.docintel.admin.error.writeErrorEnvelope
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Authenticates every request to admin-service by its X-Internal-Service-Token
 * (docs/contracts/internal-auth.md).
 *
 * Rules:
 *   /actuator, /v3/api-docs, /swagger-ui — open (health probes, metrics, OpenAPI export)
 *   everything else — a valid token is required, in either form:
 *     gateway-proxied: HMAC("{X-Request-Id}:{X-Tenant-Id}:{X-User-Id}")
 *     service-to-service: HMAC(":{X-Tenant-Id}:")
 *   No token, a token that matches neither form, or no configured secret → 403 FORBIDDEN.
 *
 * The form that matched is recorded as the request attribute [CALLER_KIND_ATTRIBUTE]. A token
 * that verifies in both forms (possible only with an empty request id and user id) is SERVICE:
 * nothing beyond the tenant was signed.
 *
 * Identity headers (X-Tenant-Id, X-User-*) are trusted only because a request that reaches
 * the controllers carried a token; a bare X-User-Id proves nothing about who sent it.
 */
@Component
@Order(FilterOrder.INTERNAL_AUTH)
class InternalAuthFilter(
    @Value("\${internal.gateway.secret:}") private val secret: String,
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val path = request.requestURI

        if (PublicPaths.matches(path)) {
            filterChain.doFilter(request, response)
            return
        }

        if (secret.isBlank()) {
            log.error("INTERNAL_GATEWAY_SECRET not configured — rejecting request to '{}' (fail-secure)", path)
            forbidden(response, "Internal auth secret not configured")
            return
        }

        val token = request.getHeader("X-Internal-Service-Token")
        if (token.isNullOrBlank()) {
            log.warn("Request to '{}' rejected: no X-Internal-Service-Token", path)
            forbidden(response, "Missing X-Internal-Service-Token. Use the API Gateway or a service token.")
            return
        }

        val requestId = request.getHeader("X-Request-Id") ?: ""
        val tenantId  = request.getHeader("X-Tenant-Id")  ?: ""
        val userId    = request.getHeader("X-User-Id")    ?: ""

        val gatewayValid = HmacUtils.verify(token, requestId, tenantId, userId, secret)
        val serviceValid = HmacUtils.verify(token, "",        tenantId, "",     secret)

        if (!gatewayValid && !serviceValid) {
            log.warn("Invalid X-Internal-Service-Token for '{}' (tenant={})", path, tenantId)
            forbidden(response, "Invalid X-Internal-Service-Token")
            return
        }
        request.setAttribute(CALLER_KIND_ATTRIBUTE, if (serviceValid) CallerKind.SERVICE else CallerKind.GATEWAY)
        filterChain.doFilter(request, response)
    }

    companion object {
        /** Request attribute holding the [CallerKind] of an authenticated request. */
        const val CALLER_KIND_ATTRIBUTE = "com.docintel.admin.callerKind"
    }

    private fun forbidden(response: HttpServletResponse, message: String) {
        writeErrorEnvelope(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", message, objectMapper)
    }
}
