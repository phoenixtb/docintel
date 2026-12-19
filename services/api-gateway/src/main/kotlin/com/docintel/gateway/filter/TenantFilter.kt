package com.docintel.gateway.filter

import com.docintel.identity.TenantId
import com.docintel.gateway.error.writeErrorEnvelope
import com.docintel.gateway.logging.LogContext
import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * Extracts identity and authorization claims from the validated JWT and injects
 * them as typed headers for downstream backend services.
 *
 * Headers injected (all sourced from the gateway-validated JWT):
 *   X-Tenant-Id       — from docintel-actions custom claim "tenant_id"
 *   X-User-Id         — from JWT "sub"
 *   X-User-Email      — from JWT "email"
 *   X-User-Name       — from JWT "name" / "preferred_username"
 *   X-User-Role       — coarse role from docintel-actions custom claim "role" (see [CoarseRole])
 *   X-User-Roles      — comma-separated list from docintel-actions custom claim "roles"
 *   X-User-Clearance  — from docintel-actions custom claim "clearance"
 *
 * Backend services MUST NOT trust client-supplied identity headers. Before the gateway sets
 * its own, every inbound header whose name starts with X-User-, X-Tenant-, X-Org- or
 * X-Internal- (case-insensitive) is removed, so a header the gateway does not set (e.g.
 * X-User-Department, X-Org-Id, or X-User-Email on a machine token) is absent downstream
 * rather than client-controlled.
 *
 * A validated JWT whose "tenant_id" claim is not a tenant id ([TenantId]) is rejected with 403
 * TENANT_CLAIM_INVALID: the id goes into bucket names, collection names and URLs downstream.
 * A validated JWT without a non-blank "tenant_id" claim is rejected with 403
 * TENANT_CLAIM_MISSING. Falling back to a shared tenant would put every such caller
 * (e.g. when the Zitadel claims action fails) into the same tenant's data.
 *
 * Every route requires a JWT (SecurityConfig), so a routed request always has one here. If it
 * does not (a security misconfiguration), the request is refused with 401 rather than routed
 * under some default tenant.
 *
 * Execution order: RequestCorrelationFilter (HIGHEST_PRECEDENCE) → this (-100)
 *   → InternalIdentityFilter (-99) → OpaAuthorizationFilter (-98)
 */
@Component
class TenantFilter : GlobalFilter, Ordered {

    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        const val TENANT_HEADER    = "X-Tenant-Id"
        const val USER_ID_HEADER   = "X-User-Id"
        const val USER_EMAIL_HEADER = "X-User-Email"
        const val USER_NAME_HEADER  = "X-User-Name"
        const val USER_ROLE_HEADER  = "X-User-Role"
        const val USER_ROLES_HEADER = "X-User-Roles"
        const val USER_CLEARANCE_HEADER = "X-User-Clearance"
        const val DEFAULT_CLEARANCE = "internal"
        const val TENANT_CLAIM_MISSING = "TENANT_CLAIM_MISSING"
        const val TENANT_CLAIM_INVALID = "TENANT_CLAIM_INVALID"
        // Custom claim names injected by docintel-actions
        private const val JWT_TENANT_CLAIM    = "tenant_id"
        private const val JWT_ROLE_CLAIM      = "role"
        private const val JWT_ROLES_CLAIM     = "roles"
        private const val JWT_CLEARANCE_CLAIM = "clearance"

        // Lower-case prefixes of the header families only the gateway may set.
        private val RESERVED_HEADER_PREFIXES = listOf("x-user-", "x-tenant-", "x-org-", "x-internal-")

        private fun isReservedHeader(name: String): Boolean {
            val lower = name.lowercase()
            return RESERVED_HEADER_PREFIXES.any { lower.startsWith(it) }
        }
    }

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        return ReactiveSecurityContextHolder.getContext()
            .map { securityContext ->
                val authentication = securityContext.authentication
                if (authentication is JwtAuthenticationToken) {
                    extractFromJwt(authentication.token)
                } else {
                    NoJwt
                }
            }
            .defaultIfEmpty(NoJwt)
            .flatMap { identity ->
                when (identity) {
                    is JwtClaimData -> continueWithClaims(exchange, chain, identity)
                    NoJwt -> {
                        log.error(
                            "Routed request without a JWT security context — rejecting (path={})",
                            exchange.request.uri.path,
                        )
                        writeErrorEnvelope(
                            exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                            "Missing or invalid access token.",
                        )
                    }
                    InvalidTenant -> {
                        // The value is not logged: it is whatever the claim held.
                        log.warn(
                            "JWT tenant_id claim is not a tenant id — rejecting (path={})",
                            exchange.request.uri.path,
                        )
                        writeErrorEnvelope(
                            exchange, HttpStatus.FORBIDDEN, TENANT_CLAIM_INVALID,
                            "Access token names no valid tenant.",
                        )
                    }
                    MissingTenant -> {
                        log.warn(
                            "JWT has no tenant_id claim — rejecting (path={})",
                            exchange.request.uri.path,
                        )
                        writeErrorEnvelope(
                            exchange, HttpStatus.FORBIDDEN, TENANT_CLAIM_MISSING,
                            "Access token has no tenant.",
                        )
                    }
                }
            }
    }

    private fun extractFromJwt(jwt: Jwt): Identity {
        val tenantId = jwt.getClaimAsString(JWT_TENANT_CLAIM)?.takeIf { it.isNotBlank() }
            ?: return MissingTenant
        if (!TenantId.isValid(tenantId)) return InvalidTenant

        @Suppress("UNCHECKED_CAST")
        val roles: List<String> = when (val raw = jwt.claims[JWT_ROLES_CLAIM]) {
            is List<*> -> raw.filterIsInstance<String>()
            is String  -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            else       -> emptyList()
        }

        val clearance = jwt.getClaimAsString(JWT_CLEARANCE_CLAIM) ?: DEFAULT_CLEARANCE

        return JwtClaimData(
            tenantId  = tenantId,
            userId    = jwt.subject ?: "",
            userEmail = jwt.getClaimAsString("email") ?: "",
            userName  = jwt.getClaimAsString("name")
                ?: jwt.getClaimAsString("preferred_username") ?: "",
            userRole  = CoarseRole.fromClaim(jwt.claims[JWT_ROLE_CLAIM]),
            userRoles = roles,
            clearance = clearance,
        )
    }

    private fun continueWithClaims(
        exchange: ServerWebExchange,
        chain: GatewayFilterChain,
        claims: JwtClaimData,
    ): Mono<Void> {
        val rolesHeader = claims.userRoles.joinToString(",")

        val mutatedRequest = exchange.request.mutate()
            .headers { headers ->
                headers.keys.filter { isReservedHeader(it) }.forEach { headers.remove(it) }
                // Cookies are between the browser and the gateway: the session cookie is a
                // credential here and nothing a backend should hold.
                headers.remove(HttpHeaders.COOKIE)
            }
            .header(TENANT_HEADER, claims.tenantId)
            .header(USER_ROLE_HEADER, claims.userRole.headerValue)
            .header(USER_ROLES_HEADER, rolesHeader)
            .header(USER_CLEARANCE_HEADER, claims.clearance)
            .apply {
                if (claims.userId.isNotBlank())    header(USER_ID_HEADER, claims.userId)
                if (claims.userEmail.isNotBlank()) header(USER_EMAIL_HEADER, claims.userEmail)
                if (claims.userName.isNotBlank())  header(USER_NAME_HEADER, claims.userName)
            }
            .build()

        // Attributes for lines written outside this filter's subscription, context for those inside.
        exchange.attributes[LogContext.TENANT_ID_ATTRIBUTE] = claims.tenantId
        if (claims.userId.isNotBlank()) exchange.attributes[LogContext.USER_ID_ATTRIBUTE] = claims.userId
        return chain.filter(exchange.mutate().request(mutatedRequest).build())
            .contextWrite { context ->
                val withTenant = context.put(LogContext.TENANT_ID, claims.tenantId)
                if (claims.userId.isNotBlank()) withTenant.put(LogContext.USER_ID, claims.userId) else withTenant
            }
    }

    override fun getOrder(): Int = -100

    private sealed interface Identity

    private data object NoJwt : Identity

    private data object MissingTenant : Identity

    private data object InvalidTenant : Identity

    private data class JwtClaimData(
        val tenantId: String,
        val userId: String,
        val userEmail: String,
        val userName: String,
        val userRole: CoarseRole,
        val userRoles: List<String>,
        val clearance: String,
    ) : Identity
}
