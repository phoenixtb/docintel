package com.docintel.gateway.error

import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/**
 * Gives a body to a refusal the framework ends without one: Spring Security's firewall sets
 * 400 and writes nothing, the rate limiter sets 429 and completes the response. Both become
 * the generic problem document of their status.
 *
 * Two places, because the two end differently: the rate limiter calls `setComplete()` inside
 * the chain (caught by the decorated response), the firewall only sets the status and lets the
 * server complete the response after the chain (caught when the chain ends).
 *
 * So does any other refusal that ends this way, such as a rejected CORS request (403).
 *
 * A backend's response is never touched: the routing filter writes it with `writeWith`, also
 * when it has no body, so by either point it is committed.
 *
 * Runs inside RequestCorrelationFilter and the access log, outside the security chain.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class EmptyRefusalFilter : WebFilter {

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val response = exchange.response
        val decorated = object : ServerHttpResponseDecorator(response) {
            override fun setComplete(): Mono<Void> =
                Mono.defer { if (isBodilessRefusal(exchange)) writeRefusal(exchange) else super.setComplete() }
        }
        return chain.filter(exchange.mutate().response(decorated).build())
            .then(Mono.defer { if (isBodilessRefusal(exchange)) writeRefusal(exchange) else Mono.empty() })
    }

    // HEAD has no body by definition.
    private fun isBodilessRefusal(exchange: ServerWebExchange): Boolean =
        !exchange.response.isCommitted &&
            exchange.response.statusCode?.isError == true &&
            exchange.request.method != HttpMethod.HEAD

    private fun writeRefusal(exchange: ServerWebExchange): Mono<Void> =
        writeGenericProblem(exchange, HttpStatus.resolve(exchange.response.statusCode!!.value()) ?: HttpStatus.INTERNAL_SERVER_ERROR)
}
