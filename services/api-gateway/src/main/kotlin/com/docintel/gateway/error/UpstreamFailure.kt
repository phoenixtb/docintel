package com.docintel.gateway.error

import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import org.springframework.cloud.gateway.support.TimeoutException
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * What went wrong between the gateway and a backend, decided from the exception the routing
 * filter or the circuit breaker raised. Only these causes are mapped; anything else keeps the
 * framework's default handling.
 */
enum class UpstreamFailure(val status: HttpStatus, val code: String, val message: String) {
    /** The backend accepted the connection but sent no response headers within the response timeout. */
    TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", "The upstream service did not respond in time."),

    /** The backend could not be reached (refused, unresolvable, connect timeout). */
    UNREACHABLE(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "The upstream service is unavailable."),

    /** The backend's circuit breaker is open: the request was not sent. */
    CIRCUIT_OPEN(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "The upstream service is unavailable."),
    ;

    companion object {
        fun classify(error: Throwable): UpstreamFailure? = when {
            error is CallNotPermittedException -> CIRCUIT_OPEN
            isResponseTimeout(error) -> TIMEOUT
            causes(error).any { it is ConnectException || it is UnknownHostException } -> UNREACHABLE
            else -> null
        }

        /**
         * Whether [error] counts against a backend's circuit breaker: a response timeout or any
         * I/O failure on the connection (refused, reset, closed before the response). Errors the
         * gateway raises itself are not the backend's fault and do not count.
         */
        fun isBackendFailure(error: Throwable): Boolean =
            isResponseTimeout(error) || causes(error).any { it is IOException }

        // NettyRoutingFilter turns its own response timeout into this exact pair.
        private fun isResponseTimeout(error: Throwable): Boolean =
            error is ResponseStatusException &&
                error.statusCode == HttpStatus.GATEWAY_TIMEOUT &&
                error.cause is TimeoutException

        private fun causes(error: Throwable): Sequence<Throwable> =
            generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.take(10)
    }
}
