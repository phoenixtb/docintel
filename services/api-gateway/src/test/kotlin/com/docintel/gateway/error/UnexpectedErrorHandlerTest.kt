package com.docintel.gateway.error

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.MethodNotAllowedException
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@ExtendWith(OutputCaptureExtension::class)
class UnexpectedErrorHandlerTest {

    private val handler = UnexpectedErrorHandler()

    private fun exchange(uri: String = "/auth/callback?code=s3cret-code&state=abc") =
        MockServerWebExchange.from(MockServerHttpRequest.get(uri).header("X-Request-Id", "req-5"))

    private fun body(exchange: MockServerWebExchange): JsonNode =
        ObjectMapper().readTree(exchange.response.bodyAsString.block()!!)

    @Test
    fun `an unexpected error is a 500 problem that says nothing of its cause`() {
        val exchange = exchange()

        handler.handle(exchange, IllegalStateException("token endpoint https://idp.internal refused client docintel-gateway")).block()

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.response.statusCode)
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, exchange.response.headers.contentType)
        assertEquals("INTERNAL_ERROR", body(exchange)["code"].asText())
        assertEquals("Internal server error.", body(exchange)["detail"].asText())
        assertEquals("req-5", body(exchange)["request_id"].asText())
        assertFalse(exchange.response.bodyAsString.block()!!.contains("idp.internal"))
    }

    @Test
    fun `the log line of an unexpected error names the path without its query string`(output: CapturedOutput) {
        handler.handle(exchange(), IllegalStateException("boom")).block()

        assertTrue(output.out.contains("Unhandled error on GET /auth/callback"), output.out)
        assertFalse(output.all.contains("s3cret-code"), "the authorization code is in the log")
    }

    /**
     * Through Spring's own exception-handling chain, which attaches the request line, query
     * string included, to the error before any handler sees it.
     */
    @Test
    fun `nothing the real handler chain adds to the error brings the query string into the log`(output: CapturedOutput) {
        val http = org.springframework.web.server.adapter.WebHttpHandlerBuilder
            .webHandler { Mono.error(IllegalStateException("the session store did not answer")) }
            .exceptionHandler(handler)
            .build()
        val exchange = exchange()

        http.handle(exchange.request, exchange.response).block()

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.response.statusCode)
        assertTrue(output.all.contains("Unhandled error on GET /auth/callback"), output.all)
        assertTrue(output.all.contains("the session store did not answer"), "the cause is in the log")
        assertFalse(output.all.contains("s3cret-code"), "the authorization code is in the log")
        assertFalse(output.all.contains("checkpoint"), "a checkpoint with the request line is in the log")
    }

    @Test
    fun `what is logged keeps the error's type, message, frames and causes`() {
        val error = IllegalStateException("outer", java.io.IOException("inner")).apply {
            addSuppressed(RuntimeException("""HTTP GET "/auth/callback?code=s3cret-code""""))
        }

        val logged = UnexpectedErrorHandler.loggable(error)

        assertEquals("java.lang.IllegalStateException: outer", logged.message)
        assertEquals("java.io.IOException: inner", logged.cause?.message)
        assertEquals(error.stackTrace.toList(), logged.stackTrace.toList())
        assertEquals(0, logged.suppressed.size)
    }

    @Test
    fun `a backend lost after its headers and before any body is a 502, without the headers it sent`() {
        val exchange = exchange("/api/v1/documents/events")
        exchange.attributes[org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR] = Any()
        exchange.response.headers.add("Set-Cookie", "backend=1")

        handler.handle(exchange, IllegalStateException("wrapped", java.io.IOException("Connection reset by peer"))).block()

        assertEquals(HttpStatus.BAD_GATEWAY, exchange.response.statusCode)
        assertEquals("UPSTREAM_CONNECTION_LOST", body(exchange)["code"].asText())
        assertEquals(null, exchange.response.headers.getFirst("Set-Cookie"))
    }

    @Test
    fun `an I-O failure before any backend answered is not called an upstream one`() {
        val exchange = exchange("/api/v1/documents")

        handler.handle(exchange, java.io.IOException("redis: connection reset")).block()

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.response.statusCode)
        assertEquals("INTERNAL_ERROR", body(exchange)["code"].asText())
    }

    @Test
    fun `an error that names its status keeps it and gets the generic code, not its reason`() {
        val exchange = exchange("/api/v9/nothing")

        handler.handle(exchange, ResponseStatusException(HttpStatus.NOT_FOUND, "No static resource api/v9/nothing")).block()

        assertEquals(HttpStatus.NOT_FOUND, exchange.response.statusCode)
        assertEquals("NOT_FOUND", body(exchange)["code"].asText())
        assertEquals("Nothing is served at this path.", body(exchange)["detail"].asText())
    }

    @Test
    fun `the headers such an error carries are kept`() {
        val exchange = exchange("/api/v1/session")

        handler.handle(exchange, MethodNotAllowedException("PATCH", listOf(org.springframework.http.HttpMethod.GET))).block()

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, exchange.response.statusCode)
        assertEquals("METHOD_NOT_ALLOWED", body(exchange)["code"].asText())
        assertEquals("GET", exchange.response.headers.getFirst("Allow"))
    }

    @Test
    fun `an error after the response has started is passed on untouched`() {
        val exchange = exchange()
        exchange.response.setComplete().block()
        val error = IllegalStateException("late")

        StepVerifier.create(handler.handle(exchange, error)).expectErrorMatches { it === error }.verify()
    }
}
