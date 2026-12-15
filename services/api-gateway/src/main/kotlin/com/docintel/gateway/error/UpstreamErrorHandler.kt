package com.docintel.gateway.error

import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono

/**
 * Answers a proxied request whose backend timed out (504 `UPSTREAM_TIMEOUT`), could not be
 * reached or has an open circuit breaker (503 `UPSTREAM_UNAVAILABLE`) with the gateway's error
 * envelope. Without it these surface as Boot's default error JSON.
 *
 * Runs before Boot's `DefaultErrorWebExceptionHandler` (order -1). Only requests that matched a
 * route are handled, so a failure of the gateway's own endpoints is never labelled an upstream
 * one; every other exception, and a response already committed, is passed on unchanged.
 */
@Component
@Order(-2)
class UpstreamErrorHandler : WebExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        val route = exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR) ?: return Mono.error(ex)
        if (exchange.response.isCommitted) return Mono.error(ex)
        val failure = UpstreamFailure.classify(ex) ?: return Mono.error(ex)

        log.warn("Upstream failure on route {}: {} ({})", route.id, failure, ex.toString())
        return writeErrorEnvelope(exchange, failure.status, failure.code, failure.message)
    }
}
