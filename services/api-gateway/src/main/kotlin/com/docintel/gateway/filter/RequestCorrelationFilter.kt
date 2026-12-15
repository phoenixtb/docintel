package com.docintel.gateway.filter

import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID

/**
 * Gives every inbound request an X-Request-Id and echoes it in the response. Downstream
 * services log it for end-to-end correlation.
 *
 * A client-supplied id is kept only if it matches [REQUEST_ID_SHAPE]; anything else is
 * replaced with a UUID. The id is the first field of the HMAC message the gateway signs
 * ("{requestId}:{tenantId}:{userId}", see [InternalAuthFilter]), so a client able to put
 * a ':' in it could shift the field boundaries and obtain a token that verifies for
 * another tenant. The shape also bounds what reaches downstream logs.
 */
@Component
class RequestCorrelationFilter : GlobalFilter, Ordered {

    companion object {
        const val REQUEST_ID_HEADER = "X-Request-Id"

        /** 1-64 characters of letters, digits, '.', '_' or '-'. A UUID fits. */
        val REQUEST_ID_SHAPE = Regex("^[A-Za-z0-9._-]{1,64}$")
    }

    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val requestId = exchange.request.headers.getFirst(REQUEST_ID_HEADER)
            ?.takeIf { REQUEST_ID_SHAPE.matches(it) }
            ?: UUID.randomUUID().toString()

        // header(name, value) replaces every client-sent value, not just the first.
        val mutatedExchange = exchange.mutate()
            .request { req -> req.header(REQUEST_ID_HEADER, requestId) }
            .build()

        // Use beforeCommit so the header is set before the response is committed,
        // which also works correctly for SSE/streaming responses.
        mutatedExchange.response.beforeCommit {
            mutatedExchange.response.headers.putIfAbsent(REQUEST_ID_HEADER, listOf(requestId))
            Mono.empty()
        }

        return chain.filter(mutatedExchange)
    }
}
