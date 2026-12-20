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
