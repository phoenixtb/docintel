package com.docintel.gateway.filter

import com.docintel.gateway.error.writeErrorEnvelope
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator
import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * OPA-based authorization filter.
 *
 * Calls the shared OPA service for all RBAC decisions.
 * Wrapped in a Resilience4j circuit breaker — if OPA is repeatedly unreachable
 * the breaker opens and requests fail-closed (403) immediately without waiting.
 *
 * OPA decisions are deterministic for the same (method, normalizedPath, role, tenantId).
 * A Caffeine cache avoids the OPA HTTP round-trip for repeated identical inputs.
 * Cache key uses normalized path segments (UUIDs/IDs replaced with '*') so that
 * e.g. GET /api/v1/documents/abc-123 and GET /api/v1/documents/xyz-789 share one entry.
 * The tenant segment of a tenant path (TENANT_PATH_PREFIXES) is never normalized: the
 * policy compares it with the caller's tenant, and a numeric or UUID-shaped tenant id would
 * otherwise let one tenant's decision answer for another's path.
 *
 * Execution order: after InternalIdentityFilter (-99) → this (-98) → other filters.
 */
@Component
class OpaAuthorizationFilter(
    private val opaWebClient: WebClient,
    circuitBreakerRegistry: CircuitBreakerRegistry,
) : GlobalFilter, Ordered {

    private val log = LoggerFactory.getLogger(javaClass)
    private val opaCircuitBreaker = circuitBreakerRegistry.circuitBreaker("opa")

    private val publicPaths = setOf(
        "/actuator/health",
        "/actuator/info",
        "/api/v1/health",
    )

    // Cache OPA decisions for 60 seconds per (method, normalizedPath, role, tenantId).
    // Max 5,000 entries covers typical multi-tenant RBAC combinations.
    private val decisionCache: Cache<String, Boolean> = Caffeine.newBuilder()
        .maximumSize(5_000)
        .expireAfterWrite(Duration.ofSeconds(60))
        .recordStats()
        .build()

    // Regex that matches UUID-like segments and pure numeric IDs in URL paths
    private val idSegmentPattern = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|(?<=/)[0-9]+(?=/|\$)")

    private fun normalizePath(path: String): String {
        val prefix = TENANT_PATH_PREFIXES.firstOrNull { path.startsWith(it) }
            ?: return idSegmentPattern.replace(path, "*")
        val rest = path.substring(prefix.length)
        val tenantEnd = rest.indexOf('/').let { if (it < 0) rest.length else it }
        return prefix + rest.substring(0, tenantEnd) +
            idSegmentPattern.replace(rest.substring(tenantEnd), "*")
    }

    private companion object {
        /**
         * Paths whose segment right after the prefix names a tenant. Keep in step with
         * `tenant_path_prefixes` in config/opa/policies/docintel.rego, which compares that same
         * segment with the caller's tenant.
         */
        val TENANT_PATH_PREFIXES = listOf("/api/v1/tenants/", "/api/v1/admin/cache/clear/")
    }

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val req = exchange.request
        val path = req.uri.path

        if (publicPaths.any { path.startsWith(it) }) {
            return chain.filter(exchange)
        }

        val method = req.method.name()
        val rolesHeader = req.headers.getFirst(TenantFilter.USER_ROLES_HEADER) ?: ""
        val roles = rolesHeader.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val clearance = req.headers.getFirst(TenantFilter.USER_CLEARANCE_HEADER) ?: TenantFilter.DEFAULT_CLEARANCE
        // TenantFilter sets the tenant on every request it lets through; without one, deny
        // rather than ask OPA about a made-up tenant.
        val tenantId = req.headers.getFirst(TenantFilter.TENANT_HEADER) ?: return forbidden(exchange)
        val userId = req.headers.getFirst(TenantFilter.USER_ID_HEADER) ?: ""
        val normalizedPath = normalizePath(path)
        val sortedRoles = roles.sorted().joinToString(",")
        val cacheKey = "$method:$normalizedPath:$sortedRoles:$tenantId"

        val cached = decisionCache.getIfPresent(cacheKey)
        if (cached != null) {
            log.trace("OPA cache hit: key={}", cacheKey)
            return if (cached) chain.filter(exchange) else forbidden(exchange)
        }

        val input = mapOf(
            "user" to mapOf(
                "roles"     to roles,
                "clearance" to clearance,
                "tenant_id" to tenantId,
                "user_id"   to userId,
            ),
            "request" to mapOf(
                "method" to method,
                "path"   to path,
            ),
        )

        // Resolve the authorization decision FIRST. The fail-closed error handler
        // is scoped to the OPA call only — it must not swallow errors from the
        // downstream chain.filter() below, otherwise an unreachable upstream
        // (DNS/connect failure) gets mislabeled as an OPA failure and returned as
        // a misleading 403. Downstream errors instead propagate to the gateway's
        // default handling (503 Service Unavailable / 502 Bad Gateway).
        val decision: Mono<Boolean> = opaWebClient.post()
            .uri("/v1/data/docintel/authz/allow")
            .bodyValue(mapOf("input" to input))
            .retrieve()
            .bodyToMono(OpaResponse::class.java)
            .transformDeferred(CircuitBreakerOperator.of(opaCircuitBreaker))
            .map { resp -> resp.result == true }
            // Cache only real OPA responses, never transient failures.
            .doOnNext { allowed -> decisionCache.put(cacheKey, allowed) }
            .onErrorResume { ex ->
                log.warn("OPA call failed (fail-closed): {}", ex.message)
                Mono.just(false)
            }

        return decision.flatMap { allowed ->
            if (allowed) {
                log.trace("OPA decision: allowed=true key={}", cacheKey)
                chain.filter(exchange)
            } else {
                log.debug("OPA denied: path={} roles={}", path, roles)
                forbidden(exchange)
            }
        }
    }

    private fun forbidden(exchange: ServerWebExchange): Mono<Void> =
        writeErrorEnvelope(exchange, HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied by policy.")

    override fun getOrder(): Int = -98

    data class OpaResponse(val result: Boolean? = null)
}
