package com.docintel.gateway.error

import com.docintel.gateway.logging.LogContext
import org.slf4j.LoggerFactory
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.io.IOException

/**
 * Answers every error nothing else answered with a problem document. It is the application's
 * `ErrorWebExceptionHandler`, so Spring Boot's own does not exist beside it.
 *
 * - An error that names its own status (no route for the path, a method the path does not
 *   take) keeps the status and gets the generic code of it.
 * - A backend that had sent its headers and then lost the connection before any body: the
 *   client's response has not started, so it is still a 502 `UPSTREAM_CONNECTION_LOST`.
 * - Anything else is a 500 `INTERNAL_ERROR`.
 *
 * The body never carries the exception's text. The log line names the method and the path
 * without its query string, and the exception is logged through [loggable]: on
 * `/auth/callback` the query string is the authorization code.
 */
@Component
@Order(-2)
class UnexpectedErrorHandler : ErrorWebExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        // Headers are sent: the status cannot change and a second body would corrupt the first.
        if (exchange.response.isCommitted) return Mono.error(ex)

        val method = exchange.request.method.name()
        val path = exchange.request.path.value()

        if (lostTheBackendAfterItsHeaders(exchange, ex)) {
            val failure = UpstreamFailure.CONNECTION_LOST
            LogContext.withIds(exchange) {
                log.warn("Upstream failure after the response headers on {} {}: {}", method, path, ex.javaClass.name)
            }
            // What the backend had sent belongs to a response that never came.
            exchange.response.headers.clear()
            return writeProblem(exchange, failure.status, failure.code, failure.message)
        }

        val named = (ex as? ResponseStatusException)?.statusCode?.value()?.let(HttpStatus::resolve)
        val status = named ?: HttpStatus.INTERNAL_SERVER_ERROR
        LogContext.withIds(exchange) {
            when {
                named == null -> log.error("Unhandled error on {} {}", method, path, loggable(ex))
                status.is5xxServerError -> log.warn("{} {} -> {} ({})", method, path, status.value(), ex.javaClass.simpleName)
                else -> log.debug("{} {} -> {} ({})", method, path, status.value(), ex.javaClass.simpleName)
            }
        }
        if (ex is ResponseStatusException) exchange.response.headers.addAll(ex.headers)
        return writeGenericProblem(exchange, status)
    }

    /** The routing filter stores the backend's response once its headers have arrived. */
    private fun lostTheBackendAfterItsHeaders(exchange: ServerWebExchange, ex: Throwable): Boolean =
        exchange.attributes.containsKey(CLIENT_RESPONSE_ATTR) &&
            generateSequence(ex) { current -> current.cause?.takeIf { it !== current } }.take(10).any { it is IOException }

    companion object {
        /**
         * [error] as it may be logged: its type, message, frames and causes, without what was
         * attached to it on the way. Spring adds a Reactor checkpoint to every error it hands
         * to an exception handler, as a suppressed exception whose text is the request line
         * with the query string; a logger prints suppressed exceptions with the stack trace.
         */
        fun loggable(error: Throwable, depth: Int = 0): Throwable =
            LoggedError(error.toString(), error.cause?.takeIf { it !== error && depth < 10 }?.let { loggable(it, depth + 1) })
                .apply { stackTrace = error.stackTrace }
    }

    /** No suppressed exceptions, and the original's own frames. */
    private class LoggedError(message: String, cause: Throwable?) : Throwable(message, cause, false, true)
}
