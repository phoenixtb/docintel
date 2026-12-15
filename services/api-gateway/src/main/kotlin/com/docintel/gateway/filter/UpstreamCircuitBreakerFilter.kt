package com.docintel.gateway.filter

import com.docintel.gateway.error.UpstreamFailure
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.core.Ordered
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * One Resilience4j circuit breaker per backend around the proxied call, so a backend that is
 * down or stalled is answered with 503 at once instead of every request waiting for the
 * connect or response timeout.
 *
 * - The breaker is named after the route URI's host (`document-service`, `rag-service`, ...):
 *   all routes to one backend share it.
 * - Settings come from `resilience4j.circuitbreaker.configs.upstream`; only
 *   [UpstreamFailure.isBackendFailure] counts as a failure, so a backend's own 4xx/5xx answer
 *   does not open it.
 * - Streaming routes (route metadata `response-timeout: -1`, i.e. SSE) are not wrapped: a
 *   stream lives for minutes, and the breaker's call accounting means nothing for it.
 * - It runs after the security, tenant, OPA, quota and route filters (rate limiter), so a request
 *   refused there never reaches or counts against a backend. Nothing is retried.
 */
@Component
class UpstreamCircuitBreakerFilter(
    private val registry: CircuitBreakerRegistry,
) : GlobalFilter, Ordered {

    companion object {
        const val CONFIG_NAME = "upstream"
    }

    private val config: CircuitBreakerConfig = CircuitBreakerConfig
        .from(
            registry.getConfiguration(CONFIG_NAME).orElseThrow {
                IllegalStateException("resilience4j.circuitbreaker.configs.$CONFIG_NAME is not configured")
            }
        )
        .recordException(UpstreamFailure::isBackendFailure)
        .build()

    override fun getOrder(): Int = RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val route = exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR)
        if (route == null || isStreaming(route)) return chain.filter(exchange)

        val breaker = registry.circuitBreaker(breakerName(route), config)
        return chain.filter(exchange).transformDeferred(CircuitBreakerOperator.of(breaker))
    }

    private fun breakerName(route: Route): String = route.uri.host ?: route.id

    private fun isStreaming(route: Route): Boolean {
        val timeout = route.metadata[RESPONSE_TIMEOUT_ATTR] ?: return false
        return timeout.toString().trim().toLongOrNull()?.let { it < 0 } ?: false
    }
}
