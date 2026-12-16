package com.docintel.gateway.filter

import com.docintel.gateway.error.UpstreamCallException
import com.docintel.gateway.error.UpstreamFailure
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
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
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * Wraps the proxied call to a backend, which is all that runs after this filter (the routing
 * filters), and nothing else.
 *
 * - Marks: an error of the proxied call is classified ([UpstreamFailure]) and rethrown as
 *   [UpstreamCallException]; only that type gets the `UPSTREAM_*` envelope from
 *   `UpstreamErrorHandler`. A Redis, OPA or IdP failure raised by an earlier filter has the
 *   same exception types (`ConnectException`, ...) but never passes through here, so it is
 *   never labelled an upstream failure. Streaming routes are marked too.
 * - Breaks: one Resilience4j circuit breaker per backend, named after the route URI's
 *   `host:port`, so all routes to one backend share it and none can collide with the `opa`
 *   breaker. Settings come from `resilience4j.circuitbreaker.configs.upstream`; only a failure
 *   that [UpstreamFailure.countsAgainstBackend] is recorded, so a backend's own 4xx/5xx answer
 *   and a slow client's upload do not open it.
 * - Streaming routes (route metadata `response-timeout: -1`, SSE) are not behind the breaker.
 *   `-1` removes the bound on the wait for the response headers; with no timeout a stalled
 *   backend never fails a call, so the breaker would only see refused connections, which are
 *   answered at once anyway. Neither the response timeout nor the breaker ever bounds how long
 *   a stream runs once its headers have arrived: the call they measure ends with the headers.
 *
 * It runs after the security, tenant, OPA, quota and route filters (rate limiter), so a request
 * refused there never reaches or counts against a backend. Nothing is retried.
 */
@Component
class UpstreamCallFilter(
    private val registry: CircuitBreakerRegistry,
) : GlobalFilter, Ordered {

    companion object {
        const val CONFIG_NAME = "upstream"

        /** `host:port` of the route URI, the port defaulted from the scheme when absent. */
        fun breakerName(route: Route): String {
            val uri = route.uri
            val host = uri.host ?: return "route:${route.id}"
            val port = when {
                uri.port >= 0 -> uri.port
                uri.scheme.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
            return "$host:$port"
        }
    }

    private val config: CircuitBreakerConfig = CircuitBreakerConfig
        .from(
            registry.getConfiguration(CONFIG_NAME).orElseThrow {
                IllegalStateException("resilience4j.circuitbreaker.configs.$CONFIG_NAME is not configured")
            }
        )
        .recordException { it is UpstreamCallException && it.countsAgainstBackend }
        .build()

    override fun getOrder(): Int = RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val route = exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR) ?: return chain.filter(exchange)
        val method = exchange.request.method

        val call = chain.filter(exchange).onErrorMap { error -> mark(error, method) }
        if (isStreaming(route)) return call

        val breaker = registry.circuitBreaker(breakerName(route), config)
        return call
            .transformDeferred(CircuitBreakerOperator.of(breaker))
            .onErrorMap(CallNotPermittedException::class.java) { refused ->
                UpstreamCallException(UpstreamFailure.CIRCUIT_OPEN, countsAgainstBackend = false, refused)
            }
    }

    private fun mark(error: Throwable, method: HttpMethod): Throwable {
        val failure = UpstreamFailure.classify(error) ?: return error
        return UpstreamCallException(failure, UpstreamFailure.countsAgainstBackend(failure, method), error)
    }

    private fun isStreaming(route: Route): Boolean {
        val timeout = route.metadata[RESPONSE_TIMEOUT_ATTR] ?: return false
        return timeout.toString().trim().toLongOrNull()?.let { it < 0 } ?: false
    }
}
