package com.docintel.admin.filter

import com.docintel.identity.IdentityVerification
import com.docintel.identity.InternalIdentityVerifier
import com.docintel.identity.IdentityHeaderRequest
import com.docintel.identity.ServiceVerification
import com.docintel.identity.ServiceTokenVerifier
import com.docintel.identity.PublicPaths
import com.docintel.admin.domain.CallerKind
import com.docintel.admin.error.writeErrorEnvelope
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Authenticates every request to admin-service (docs/contracts/internal-auth.md).
 *
 * Rules:
 *   /actuator, /v3/api-docs, /swagger-ui — open (health probes, metrics, OpenAPI export)
 *   everything else — exactly one of:
 *     X-Internal-Identity — the gateway's signed identity token for this service → GATEWAY caller
 *     X-Internal-Service-Token — a token another backend signed with its own key, naming
 *       itself, this service and a tenant; accepted only from the backends this service was
 *       given keys for. No backend calls admin-service, so it is given none and refuses
 *       every service token → SERVICE caller
 *   Neither, or one that does not verify → 403 FORBIDDEN. A request carrying an identity token
 *   is judged by it alone: an invalid one is refused even beside a valid service token.
 *
 * What the request may claim about its caller is then fixed by what was signed. The chain
 * continues with an [IdentityHeaderRequest]: a GATEWAY caller's identity headers are the token's
 * claims; a SERVICE caller has the tenant it signed and no user, role or permissions. Identity
 * headers on the inbound request, `X-Tenant-Id` included, are never read past this filter.
 */
@Component
@Order(FilterOrder.INTERNAL_AUTH)
class InternalAuthFilter(
    private val identityVerifier: InternalIdentityVerifier,
    private val serviceVerifier: ServiceTokenVerifier,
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

        val identityToken = request.getHeader(IDENTITY_HEADER)
        if (!identityToken.isNullOrBlank()) {
            when (val result = identityVerifier.verify(identityToken)) {
                is IdentityVerification.Refused -> {
                    log.warn("Request to '{}' rejected: invalid {} ({})", path, IDENTITY_HEADER, result.reason)
                    forbidden(response, "Invalid $IDENTITY_HEADER")
                }
                is IdentityVerification.Verified -> proceed(
                    request, response, filterChain, CallerKind.GATEWAY,
                    headers = IdentityHeaderRequest.of(result.identity),
                    tenantId = result.identity.tenantId, userId = result.identity.userId,
                )
            }
            return
        }

        val token = request.getHeader(SERVICE_TOKEN_HEADER)
        if (token.isNullOrBlank()) {
            log.warn("Request to '{}' rejected: neither {} nor {}", path, IDENTITY_HEADER, SERVICE_TOKEN_HEADER)
            forbidden(response, "Missing internal credentials. Use the API Gateway or a service token.")
            return
        }

        when (val result = serviceVerifier.verify(token)) {
            is ServiceVerification.Refused -> {
                log.warn("Request to '{}' rejected: invalid {} ({})", path, SERVICE_TOKEN_HEADER, result.reason)
                forbidden(response, "Invalid $SERVICE_TOKEN_HEADER")
            }
            is ServiceVerification.Verified -> {
                request.setAttribute(CALLER_SERVICE_ATTRIBUTE, result.caller.service)
                proceed(
                    request, response, filterChain, CallerKind.SERVICE,
                    headers = IdentityHeaderRequest.ofService(result.caller.tenantId),
                    tenantId = result.caller.tenantId, userId = null,
                )
            }
        }
    }

    private fun proceed(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
        callerKind: CallerKind,
        headers: Map<String, String>,
        tenantId: String,
        userId: String?,
    ) {
        request.setAttribute(CALLER_KIND_ATTRIBUTE, callerKind)
        // RequestContextFilter owns these keys and removes them when the request ends.
        MDC.put("tenantId", tenantId.ifBlank { "-" })
        MDC.put("userId", userId ?: "-")
        filterChain.doFilter(IdentityHeaderRequest(request, headers), response)
    }

    companion object {
        const val IDENTITY_HEADER = "X-Internal-Identity"
        const val SERVICE_TOKEN_HEADER = "X-Internal-Service-Token"

        /** Request attribute holding the [CallerKind] of an authenticated request. */
        const val CALLER_KIND_ATTRIBUTE = "com.docintel.admin.callerKind"

        /** Request attribute holding the name of the backend behind a SERVICE caller. */
        const val CALLER_SERVICE_ATTRIBUTE = "com.docintel.admin.callerService"
    }

    private fun forbidden(response: HttpServletResponse, message: String) {
        writeErrorEnvelope(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", message, objectMapper)
    }
}
