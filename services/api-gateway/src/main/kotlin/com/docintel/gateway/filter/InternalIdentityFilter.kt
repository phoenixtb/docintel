package com.docintel.gateway.filter

import com.docintel.gateway.config.InternalIdentityProperties
import com.docintel.gateway.error.writeErrorEnvelope
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.time.Clock

/**
 * Adds `X-Internal-Identity` to every forwarded request: the identity [TenantFilter] took from
 * the validated access token, signed with the gateway's private key for the one backend the
 * route forwards to (docs/contracts/internal-auth.md).
 *
 * A backend takes tenant, user, role, permissions and clearance from this token and from
 * nothing else, so a header a client or another container adds changes nothing. The identity
 * headers [TenantFilter] sets stay on the request for access logs only.
 *
 * The audience is the route's `metadata.audience`. A route without one is refused with 503:
 * forwarding without a token would be refused by the backend anyway, and guessing an audience
 * would sign a token for a service the route does not name. [RouteAudienceCheck] refuses to
 * start with such a route, so this branch is a backstop.
 *
 * Execution order: TenantFilter (-100) → this (-99) → OpaAuthorizationFilter (-98).
 */
@Component
@EnableConfigurationProperties(InternalIdentityProperties::class)
class InternalIdentityFilter(
    properties: InternalIdentityProperties,
    clock: Clock,
) : GlobalFilter, Ordered {

    private val log = LoggerFactory.getLogger(javaClass)
    private val signer = InternalIdentitySigner(properties.signingKey, properties.ttl, clock)

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val audience = audienceOf(exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR))
        if (audience == null) {
            log.error("Route of '{}' names no audience; refusing to forward", exchange.request.path)
            return writeErrorEnvelope(
                exchange, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Gateway misconfigured."
            )
        }

        val headers = exchange.request.headers
        val identity = InternalIdentity(
            requestId = headers.getFirst(RequestCorrelationFilter.REQUEST_ID_HEADER).orEmpty(),
            tenantId = headers.getFirst(TenantFilter.TENANT_HEADER).orEmpty(),
            userId = headers.getFirst(TenantFilter.USER_ID_HEADER)?.takeIf { it.isNotBlank() },
            role = headers.getFirst(TenantFilter.USER_ROLE_HEADER) ?: CoarseRole.TENANT_USER.headerValue,
            roles = headers.getFirst(TenantFilter.USER_ROLES_HEADER).orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() },
            clearance = headers.getFirst(TenantFilter.USER_CLEARANCE_HEADER) ?: TenantFilter.DEFAULT_CLEARANCE,
            email = headers.getFirst(TenantFilter.USER_EMAIL_HEADER)?.takeIf { it.isNotBlank() },
            name = headers.getFirst(TenantFilter.USER_NAME_HEADER)?.takeIf { it.isNotBlank() },
        )

        // A client cannot send this header: TenantFilter removed every inbound X-Internal-*.
        val request = exchange.request.mutate()
            .header(IDENTITY_HEADER, signer.sign(identity, audience))
            .build()
        return chain.filter(exchange.mutate().request(request).build())
    }

    override fun getOrder(): Int = -99

    companion object {
        const val IDENTITY_HEADER = "X-Internal-Identity"
        const val AUDIENCE_METADATA_KEY = "audience"

        /** The backends a token can be issued for; each accepts only its own name. */
        val AUDIENCES = setOf(
            "document-service", "admin-service", "rag-service",
            "ingestion-service", "data-loader", "analytics-service",
        )

        fun audienceOf(route: Route?): String? =
            (route?.metadata?.get(AUDIENCE_METADATA_KEY) as? String)?.takeIf { it in AUDIENCES }
    }
}
