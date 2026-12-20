package com.docintel.gateway.error

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EmptyRefusalFilterTest {

    private val filter = EmptyRefusalFilter()

    private fun run(method: HttpMethod = HttpMethod.GET, chain: (ServerWebExchange) -> Mono<Void>): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.method(method, "/api/v1/documents").header("X-Request-Id", "req-9")
        )
        filter.filter(exchange, WebFilterChain { chain(it) }).block()
        return exchange
    }

    private fun body(exchange: MockServerWebExchange): JsonNode =
        ObjectMapper().readTree(exchange.response.bodyAsString.block()!!)

    @Test
    fun `a refusal completed without a body, as the rate limiter does, gets the problem of its status`() {
        val exchange = run {
            it.response.statusCode = HttpStatus.TOO_MANY_REQUESTS
            it.response.headers.add("X-RateLimit-Remaining", "0")
            it.response.setComplete()
        }

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.response.statusCode)
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, exchange.response.headers.contentType)
        assertEquals("0", exchange.response.headers.getFirst("X-RateLimit-Remaining"))
        assertEquals("TOO_MANY_REQUESTS", body(exchange)["code"].asText())
        assertEquals(429, body(exchange)["status"].asInt())
        assertEquals("req-9", body(exchange)["request_id"].asText())
    }

    @Test
    fun `a refusal that only sets the status, as the firewall does, gets the problem of its status`() {
        val exchange = run {
            it.response.statusCode = HttpStatus.BAD_REQUEST
            Mono.empty()
        }

        assertEquals(HttpStatus.BAD_REQUEST, exchange.response.statusCode)
        assertEquals("BAD_REQUEST", body(exchange)["code"].asText())
    }

    @Test
    fun `an error that already has a body keeps it`() {
        val exchange = run { writeProblem(it, HttpStatus.FORBIDDEN, "TENANT_CLAIM_MISSING", "The token names no tenant.") }

        assertEquals("TENANT_CLAIM_MISSING", body(exchange)["code"].asText())
    }

    @Test
    fun `a response that is not an error is left alone, completed or not`() {
        val completed = run {
            it.response.statusCode = HttpStatus.NO_CONTENT
            it.response.setComplete()
        }
        val open = run { Mono.empty() }

        assertEquals("", completed.response.bodyAsString.block())
        assertNull(completed.response.headers.contentType)
        assertEquals(false, open.response.isCommitted)
    }

    @Test
    fun `a refused HEAD request gets no body`() {
        val exchange = run(HttpMethod.HEAD) {
            it.response.statusCode = HttpStatus.TOO_MANY_REQUESTS
            it.response.setComplete()
        }

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.response.statusCode)
        assertEquals("", exchange.response.bodyAsString.block())
    }

    @Test
    fun `an unusual status gets a code made of its number`() {
        val exchange = run {
            it.response.statusCode = HttpStatus.I_AM_A_TEAPOT
            it.response.setComplete()
        }

        assertEquals("HTTP_418", body(exchange)["code"].asText())
        assertEquals("urn:docintel:problem:http-418", body(exchange)["type"].asText())
    }
}
