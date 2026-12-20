package com.docintel.gateway.filter

import com.docintel.gateway.logging.LogContext
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.util.UUID

/**
 * Gives every inbound request one X-Request-Id: the id forwarded to backends, carried in the
 * identity token ([InternalIdentityFilter], claim `rid`), echoed in the response header and
 * written into every problem document, and put in the Reactor context so log lines carry it
 * ([LogContext]).
 *
 * A WebFilter ahead of everything else, including the security chain (order -100), so a 401
 * written by security, a 403 or 429 written by a gateway filter and a 503/504 written by
 * `UpstreamErrorHandler` all see the id. It is stored in the exchange attribute
 * [REQUEST_ID_ATTRIBUTE], which survives exchange mutation and reaches the exception handlers.
 *
 * A client-supplied id is kept only if it matches [REQUEST_ID_SHAPE]; anything else is
 * replaced with a UUID. The shape bounds what reaches downstream logs and problem documents.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestCorrelationFilter : WebFilter {

    companion object {
        const val REQUEST_ID_HEADER = "X-Request-Id"

        /** Exchange attribute holding the request id chosen for this exchange. */
        val REQUEST_ID_ATTRIBUTE: String = RequestCorrelationFilter::class.java.name + ".requestId"

        /** 1-64 characters of letters, digits, '.', '_' or '-'. A UUID fits. */
        val REQUEST_ID_SHAPE = Regex("^[A-Za-z0-9._-]{1,64}$")
    }

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val requestId = exchange.request.headers.getFirst(REQUEST_ID_HEADER)
            ?.takeIf { REQUEST_ID_SHAPE.matches(it) }
            ?: UUID.randomUUID().toString()
        exchange.attributes[REQUEST_ID_ATTRIBUTE] = requestId

        // header(name, value) replaces every client-sent value, not just the first.
        val mutatedExchange = exchange.mutate()
            .request { req -> req.header(REQUEST_ID_HEADER, requestId) }
            .build()

        // Set at commit time, after any handler that reset the headers, and replacing a value a
        // backend echoed, so the header always equals the id in a problem document.
        mutatedExchange.response.beforeCommit {
            mutatedExchange.response.headers.set(REQUEST_ID_HEADER, requestId)
            Mono.empty()
        }

        // Subscribed inside this filter: security, every gateway filter and the proxied call.
        return chain.filter(mutatedExchange)
            .contextWrite { it.put(LogContext.REQUEST_ID, requestId) }
    }
}
