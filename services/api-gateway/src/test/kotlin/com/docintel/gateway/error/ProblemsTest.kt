package com.docintel.gateway.error

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the problem document (docs/contracts/errors.md) that every gateway filter or handler
 * which ends a request with an error status writes.
 */
class ProblemsTest {

    private val mapper = ObjectMapper()

    @Test
    fun `writes a problem document with its status, media type, code and request id`() {
        val request = MockServerHttpRequest.get("/api/v1/documents")
            .header("X-Request-Id", "req-123")
            .build()
        val exchange = MockServerWebExchange.from(request)

        writeProblem(exchange, HttpStatus.FORBIDDEN, "TENANT_CLAIM_MISSING", "The token names no tenant.").block()

        assertEquals(HttpStatus.FORBIDDEN, exchange.response.statusCode)
        assertEquals("application/problem+json", exchange.response.headers.contentType?.toString())

        val body = mapper.readTree(exchange.response.bodyAsString.block()!!)
        assertEquals(
            setOf("type", "title", "status", "detail", "code", "request_id"),
            body.fieldNames().asSequence().toSet(),
        )
        assertEquals("urn:docintel:problem:tenant-claim-missing", body["type"].asText())
        assertEquals("Forbidden", body["title"].asText())
        assertEquals(403, body["status"].asInt())
        assertEquals("The token names no tenant.", body["detail"].asText())
        assertEquals("TENANT_CLAIM_MISSING", body["code"].asText())
        assertEquals("req-123", body["request_id"].asText())
    }

    @Test
    fun `defaults request id to a dash when the header is absent`() {
        val request = MockServerHttpRequest.get("/api/v1/documents").build()
        val exchange = MockServerWebExchange.from(request)

        writeProblem(exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing token.").block()

        val body = mapper.readTree(exchange.response.bodyAsString.block()!!)
        assertEquals("-", body["request_id"].asText())
    }
}
