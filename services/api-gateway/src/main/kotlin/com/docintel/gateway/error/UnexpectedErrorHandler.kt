package com.docintel.gateway.error

import com.docintel.gateway.logging.LogContext
import org.slf4j.LoggerFactory
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono

/**
 * Answers every error nothing else answered with a problem document, in place of Boot's
 * `DefaultErrorWebExceptionHandler` (order -1), which this handler leaves nothing for.
 *
 * - An error that names its own status (no route for the path, a method the path does not
 *   take) keeps the status and gets the generic code of it.
 * - Anything else is a 500 `INTERNAL_ERROR`.
 *
 * The body never carries the exception's text. The log line names the method and the path
 * without its query string: Boot's handler logged the whole URI, and on `/auth/callback` the
 * query string is the authorization code.
 */
@Component
@Order(-2)
class UnexpectedErrorHandler : WebExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        // Headers are sent: the status cannot change and a second body would corrupt the first.
        if (exchange.response.isCommitted) return Mono.error(ex)

        val named = (ex as? ResponseStatusException)?.statusCode?.value()?.let(HttpStatus::resolve)
        val status = named ?: HttpStatus.INTERNAL_SERVER_ERROR
        val method = exchange.request.method.name()
        val path = exchange.request.path.value()
        LogContext.withIds(exchange) {
            when {
                named == null -> log.error("Unhandled error on {} {}", method, path, ex)
                status.is5xxServerError -> log.warn("{} {} -> {} ({})", method, path, status.value(), ex.javaClass.simpleName)
                else -> log.debug("{} {} -> {} ({})", method, path, status.value(), ex.javaClass.simpleName)
            }
        }
        if (ex is ResponseStatusException) exchange.response.headers.addAll(ex.headers)
        return writeGenericProblem(exchange, status)
    }
}
