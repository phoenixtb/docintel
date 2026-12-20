package com.docintel.gateway.error

import org.springframework.cloud.gateway.support.TimeoutException
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * What went wrong in the proxied call to a backend, and the status, code and sentence the
 * gateway answers it with.
 */
enum class UpstreamFailure(val status: HttpStatus, val code: String, val message: String) {
    /** The backend sent no response headers within the route's response timeout. */
    TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", "The upstream service did not respond in time."),

    /** The backend could not be reached: refused, unresolvable host, connect timeout. */
    UNREACHABLE(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "The upstream service is unavailable."),

    /** The backend's circuit breaker is open: the request was not sent. */
    CIRCUIT_OPEN(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "The upstream service is unavailable."),

    /** Any other I/O failure on the connection (reset, closed before the response). */
    CONNECTION_LOST(HttpStatus.BAD_GATEWAY, "UPSTREAM_CONNECTION_LOST", "The upstream service closed the connection before answering."),
    ;

    companion object {
        /** Methods whose requests carry no body, so their response timeout is the backend's alone. */
        private val BODYLESS_METHODS = setOf(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.DELETE, HttpMethod.OPTIONS)

        /**
         * Classifies an error raised by the proxied call (routing filter), or null when it is
         * not an upstream failure. Callers must only pass errors from the proxied call itself:
         * a Redis or OPA connection failure has the same exception types.
         */
        fun classify(error: Throwable): UpstreamFailure? = when {
            isResponseTimeout(error) -> TIMEOUT
            causes(error).any { it is ConnectException || it is UnknownHostException } -> UNREACHABLE
            causes(error).any { it is IOException } -> CONNECTION_LOST
            else -> null
        }

        /**
         * Whether [failure] of a [method] request counts against the backend's circuit breaker.
         * A connection failure always does. A response timeout does only for a request without a
         * body: the timeout runs from the start of the request, so for a POST, PUT or PATCH it
         * also measures how fast the client sends the body, and one slow client must not open
         * the breaker for every tenant.
         */
        fun countsAgainstBackend(failure: UpstreamFailure, method: HttpMethod): Boolean = when (failure) {
            TIMEOUT -> method in BODYLESS_METHODS
            UNREACHABLE, CONNECTION_LOST -> true
            CIRCUIT_OPEN -> false
        }

        // NettyRoutingFilter turns its own response timeout into this exact pair.
        private fun isResponseTimeout(error: Throwable): Boolean =
            error is ResponseStatusException &&
                error.statusCode == HttpStatus.GATEWAY_TIMEOUT &&
                error.cause is TimeoutException

        private fun causes(error: Throwable): Sequence<Throwable> =
            generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.take(10)
    }
}

/**
 * An error of the proxied call, classified. Only `UpstreamCallFilter` creates it, around the
 * routing filter, so a failure anywhere else (Redis, OPA, the IdP) is never mistaken for one.
 */
class UpstreamCallException(
    val failure: UpstreamFailure,
    val countsAgainstBackend: Boolean,
    cause: Throwable,
) : RuntimeException("Upstream call failed: $failure", cause)
