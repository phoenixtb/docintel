package com.docintel.gateway.error

import com.docintel.gateway.logging.LogContext
import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono

/**
 * Answers a proxied call whose backend timed out (504 `UPSTREAM_TIMEOUT`), could not be reached
 * or has an open circuit breaker (503 `UPSTREAM_UNAVAILABLE`) with the gateway's error envelope.
 *
 * Only [UpstreamCallException] is handled; `UpstreamCallFilter` raises it for errors of the
 * proxied call alone, so a failure of the gateway's own dependencies (Redis, OPA) is never
 * labelled an upstream one. A failure without a code of its own ([UpstreamFailure.CONNECTION_LOST])
 * and a response already committed are passed on as the original exception, to Boot's
 * `DefaultErrorWebExceptionHandler` (order -1), as before this handler existed.
 */
@Component
@Order(-2)
class UpstreamErrorHandler : WebExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        if (ex !is UpstreamCallException) return Mono.error(ex)
        val original = ex.cause ?: ex
        val failure = ex.failure
        val status = failure.status
        val code = failure.code
        val message = failure.message
        if (status == null || code == null || message == null || exchange.response.isCommitted) {
            return Mono.error(original)
        }

        val routeId = exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR)?.id
        // Outside the filter chain, so the Reactor context that carries the id is not in reach.
        LogContext.withRequestId(exchange) {
            log.warn("Upstream failure on route {}: {} ({})", routeId, failure, original.toString())
        }
        return writeErrorEnvelope(exchange, status, code, message)
    }
}
