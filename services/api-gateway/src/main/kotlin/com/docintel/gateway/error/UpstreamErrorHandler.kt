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
 * or has an open circuit breaker (503 `UPSTREAM_UNAVAILABLE`) with a problem document.
 *
 * Only [UpstreamCallException] is handled; `UpstreamCallFilter` raises it for errors of the
 * proxied call alone, so a failure of the gateway's own dependencies (Redis, OPA) is never
 * labelled an upstream one. A backend that closed or reset the connection before answering is a
 * 502 `UPSTREAM_CONNECTION_LOST`. A response already committed is passed on as the original
 * exception, to [UnexpectedErrorHandler], which can only pass it on too.
 */
@Component
@Order(-3)
class UpstreamErrorHandler : WebExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        if (ex !is UpstreamCallException) return Mono.error(ex)
        val original = ex.cause ?: ex
        val failure = ex.failure
        val status = failure.status
        val code = failure.code
        val message = failure.message
        if (exchange.response.isCommitted) return Mono.error(original)

        val routeId = exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR)?.id
        // Outside the filter chain, so the Reactor context that carries the id is not in reach.
        LogContext.withIds(exchange) {
            log.warn("Upstream failure on route {}: {} ({})", routeId, failure, original.toString())
        }
        return writeProblem(exchange, status, code, message)
    }
}
