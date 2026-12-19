package com.docintel.gateway.logging

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One line per request the gateway answered: method, path, status and how long it took. It is
 * the line a backend's lines are joined to by request id, and the only record of a request
 * the gateway refused itself (401, 403, 429), which no backend ever sees.
 *
 * Written when the response is committed, so a streamed answer (SSE) is logged when its headers
 * go out and its duration is the time to the first byte. A request that ends before anything
 * was committed (the client went away) is logged without a status: the response object answers
 * 200 until one is set, which would be a lie.
 *
 * The query string is left out: `/auth/callback` carries the authorization code in it.
 * Requests on the management port are not logged when it is a port of its own: the actuator's
 * server shares this filter, and a health probe and a metrics scrape every few seconds would
 * bury the lines that matter.
 *
 * Runs directly inside [com.docintel.gateway.filter.RequestCorrelationFilter], which has chosen
 * the request id by then.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class AccessLogFilter(
    @Value("\${management.server.port:-1}") private val managementPort: Int,
    @Value("\${server.port:8080}") private val serverPort: Int,
) : WebFilter {

    private val skipManagementPort = managementPort > 0 && managementPort != serverPort


    private val log = LoggerFactory.getLogger("com.docintel.gateway.access")

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        if (skipManagementPort && exchange.request.localAddress?.port == managementPort) return chain.filter(exchange)
        val started = System.nanoTime()
        // Commit and completion can arrive on different threads; the line is written by whichever is first.
        val written = AtomicBoolean(false)

        fun write(committed: Boolean) {
            if (!written.compareAndSet(false, true)) return
            val status = if (committed) exchange.response.statusCode?.value() else null
            val method = exchange.request.method.name()
            val path = exchange.request.path.value()
            val nanos = System.nanoTime() - started
            LogContext.withIds(exchange) {
                log.atInfo()
                    .addKeyValue("http.request.method", method)
                    .addKeyValue("url.path", path)
                    .addKeyValue("http.response.status_code", status)
                    .addKeyValue("event.duration", nanos)
                    .log("{} {} -> {} in {} ms", method, path, status ?: "no response", TimeUnit.NANOSECONDS.toMillis(nanos))
            }
        }

        exchange.response.beforeCommit { Mono.fromRunnable { write(committed = true) } }
        // Reached first only when nothing was committed. An error handler commits before this runs.
        return chain.filter(exchange).doFinally { write(committed = exchange.response.isCommitted) }
    }
}
