package com.docintel.gateway.error

import com.docintel.gateway.filter.RequestCorrelationFilter
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.converter.json.ProblemDetailJacksonMixin
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI

// A problem document's extension members are top-level only with Spring's mix-in.
private val mapper = ObjectMapper().addMixIn(ProblemDetail::class.java, ProblemDetailJacksonMixin::class.java)

/** `UPSTREAM_TIMEOUT` → `urn:docintel:problem:upstream-timeout`. */
fun problemType(code: String): URI = URI.create("urn:docintel:problem:" + code.lowercase().replace('_', '-'))

/**
 * The code and sentence of an error the gateway has no code of its own for: one per status, so
 * that what the framework refuses (an unknown path, a path the firewall rejects, a rate limit)
 * reads like every other error. Never built from an exception's text.
 */
fun genericProblem(status: HttpStatus): Pair<String, String> = when (status) {
    HttpStatus.BAD_REQUEST -> "BAD_REQUEST" to "The request is not one the gateway accepts."
    HttpStatus.UNAUTHORIZED -> "UNAUTHORIZED" to "Missing or invalid credentials."
    HttpStatus.FORBIDDEN -> "FORBIDDEN" to "Access denied."
    HttpStatus.NOT_FOUND -> "NOT_FOUND" to "Nothing is served at this path."
    HttpStatus.METHOD_NOT_ALLOWED -> "METHOD_NOT_ALLOWED" to "The method is not supported for this path."
    HttpStatus.TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS" to "Too many requests. Try again shortly."
    HttpStatus.INTERNAL_SERVER_ERROR -> "INTERNAL_ERROR" to "Internal server error."
    HttpStatus.SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE" to "The service is temporarily unavailable."
    else -> "HTTP_${status.value()}" to "${status.reasonPhrase}."
}

/** [writeProblem] with the generic code and sentence of [status]. */
fun writeGenericProblem(exchange: ServerWebExchange, status: HttpStatus): Mono<Void> {
    val (code, detail) = genericProblem(status)
    return writeProblem(exchange, status, code, detail)
}

/**
 * Answers with the one error body of every DocIntel service, an RFC 9457 problem document
 * (`application/problem+json`, docs/contracts/errors.md):
 *
 *   {"type": "urn:docintel:problem:upstream-timeout", "title": "Gateway Timeout", "status": 504,
 *    "detail": "...", "code": "UPSTREAM_TIMEOUT", "request_id": "..."}
 *
 * Every filter or handler that ends a request with an error status calls this instead of
 * completing the response itself, so a client always has a body to read.
 */
fun writeProblem(
    exchange: ServerWebExchange,
    status: HttpStatus,
    code: String,
    detail: String,
): Mono<Void> {
    val response = exchange.response
    response.statusCode = status
    response.headers.contentType = MediaType.APPLICATION_PROBLEM_JSON
    // The attribute is set by RequestCorrelationFilter before any filter or handler that can
    // fail; the header and "-" only remain for exchanges built outside the filter chain.
    val requestId = exchange.getAttribute<String>(RequestCorrelationFilter.REQUEST_ID_ATTRIBUTE)
        ?: exchange.request.headers.getFirst(RequestCorrelationFilter.REQUEST_ID_HEADER)
        ?: "-"
    val problem = ProblemDetail.forStatusAndDetail(status, detail).apply {
        type = problemType(code)
        setProperty("code", code)
        setProperty("request_id", requestId)
    }
    val buffer = response.bufferFactory().wrap(mapper.writeValueAsBytes(problem))
    return response.writeWith(Mono.just(buffer))
}
