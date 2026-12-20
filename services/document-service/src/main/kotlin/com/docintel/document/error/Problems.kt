package com.docintel.document.error

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.core.MethodParameter
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.ProblemDetailJacksonMixin
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice
import java.net.URI

/**
 * The one error body of every DocIntel service, an RFC 9457 problem document
 * (`application/problem+json`, docs/contracts/errors.md):
 *
 *   {"type": "urn:docintel:problem:not-found", "title": "Not Found", "status": 404,
 *    "detail": "...", "code": "NOT_FOUND", "request_id": "..."}
 *
 * Clients branch on `code`; `type` is the same name as a URI. `request_id` comes from the MDC
 * (set by RequestContextFilter for every request), so it equals the X-Request-Id response
 * header and the `requestId` of the request's log lines.
 */
fun problem(status: HttpStatusCode, code: String, detail: String): ProblemDetail =
    ProblemDetail.forStatusAndDetail(status, detail).apply {
        type = problemType(code)
        setProperty("code", code)
        setProperty("request_id", MDC.get("requestId") ?: "-")
    }

/** `TENANT_NOT_FOUND` → `urn:docintel:problem:tenant-not-found`. */
fun problemType(code: String): URI = URI.create("urn:docintel:problem:" + code.lowercase().replace('_', '-'))

/** What an exception handler answers with. */
fun problemResponse(status: HttpStatusCode, code: String, detail: String): ResponseEntity<ProblemDetail> =
    ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem(status, code, detail))

/** The same answer for a controller method whose success body is a resource. */
fun refused(status: HttpStatusCode, code: String, detail: String): ResponseEntity<Any> =
    ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem(status, code, detail))

/**
 * A refusal a controller decides on where its return type is the resource: thrown, and
 * answered by GlobalExceptionHandler with [status], [code] and the message as the detail.
 */
class RefusedException(val status: HttpStatus, val code: String, detail: String) : RuntimeException(detail)

/** The addressed thing does not exist, or is not the caller's to see: the answer is the same. */
fun notFound(code: String, detail: String) = RefusedException(HttpStatus.NOT_FOUND, code, detail)

// A problem document's extension members are top-level only with Spring's mix-in; the mapper
// is this file's own so that a filter's answer does not depend on which mapper it was given.
private val problemMapper = ObjectMapper().addMixIn(ProblemDetail::class.java, ProblemDetailJacksonMixin::class.java)

/**
 * For servlet filters, which run before the DispatcherServlet and so outside
 * @RestControllerAdvice: they write the body themselves.
 */
fun writeProblem(response: HttpServletResponse, status: Int, code: String, detail: String) {
    response.status = status
    response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
    response.characterEncoding = "UTF-8"
    response.writer.write(problemMapper.writeValueAsString(problem(HttpStatusCode.valueOf(status), code, detail)))
}

/**
 * Spring MVC fills a problem's `instance` with the request path when a handler returns one.
 * Here that is the path behind the gateway's rewrite, which a client never asked for and the
 * contract does not send; a filter's answer has none. This takes it out again before the body
 * is written.
 */
@RestControllerAdvice
class NoProblemInstance : ResponseBodyAdvice<Any> {

    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>) = true

    override fun beforeBodyWrite(
        body: Any?,
        returnType: MethodParameter,
        selectedContentType: MediaType,
        selectedConverterType: Class<out HttpMessageConverter<*>>,
        request: ServerHttpRequest,
        response: ServerHttpResponse,
    ): Any? {
        if (body is ProblemDetail) body.instance = null
        return body
    }
}
