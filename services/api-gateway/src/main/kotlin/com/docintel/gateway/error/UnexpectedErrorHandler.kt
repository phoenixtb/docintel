package com.docintel.gateway.error

import com.docintel.gateway.logging.LogContext
import org.slf4j.LoggerFactory
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * Answers every error nothing else answered with a problem document. It is the application's
 * `ErrorWebExceptionHandler`, so Spring Boot's own does not exist beside it.
 *
 * - An error that names its own status (no route for the path, a method the path does not
 *   take) keeps the status and gets the generic code of it.
 * - Anything else is a 500 `INTERNAL_ERROR`. That includes a backend lost after its headers
 *   and before any body: here it cannot be told from a failure of the gateway's own
 *   dependencies while the response is being committed (the session save to Redis), and only
 *   `UpstreamCallFilter` may call a failure an upstream one.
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

        val named = (ex as? ResponseStatusException)?.statusCode?.value()?.let(HttpStatus::resolve)
        val status = named ?: HttpStatus.INTERNAL_SERVER_ERROR
        LogContext.withIds(exchange) {
            when {
                // The type is in the message: the logged copy's own type is the same for every error.
                named == null -> log.error("Unhandled error on {} {}: {}", method, path, ex.javaClass.name, loggable(ex))
                status.is5xxServerError -> log.warn("{} {} -> {} ({})", method, path, status.value(), ex.javaClass.simpleName)
                else -> log.debug("{} {} -> {} ({})", method, path, status.value(), ex.javaClass.simpleName)
            }
        }
        if (ex is ResponseStatusException) exchange.response.headers.addAll(ex.headers)
        return writeGenericProblem(exchange, status)
    }

    companion object {
        /**
         * [error] as it may be logged: its type, message, frames, causes and suppressed
         * exceptions, without Reactor's checkpoints. Spring adds a checkpoint to every error it
         * hands to an exception handler, as a suppressed exception whose text is the request
         * line with the query string; a logger prints suppressed exceptions with the stack
         * trace, and a suppressed exception cannot be taken off the original.
         */
        fun loggable(error: Throwable, depth: Int = 0): Throwable {
            val deeper = depth < MAX_DEPTH
            val copy = LoggedError(error.toString(), error.cause?.takeIf { it !== error && deeper }?.let { loggable(it, depth + 1) })
            copy.stackTrace = error.stackTrace
            if (deeper) error.suppressed.filterNot(::isCheckpoint).forEach { copy.addSuppressed(loggable(it, depth + 1)) }
            return copy
        }

        private const val MAX_DEPTH = 10

        // Reactor's class is private to it; all checkpoints of one error are folded into one.
        private fun isCheckpoint(error: Throwable): Boolean = error.javaClass.name.endsWith("OnAssemblyException")
    }

    /** The original's own frames; suppressed exceptions are added by [loggable] only. */
    private class LoggedError(message: String, cause: Throwable?) : Throwable(message, cause, true, true)
}
