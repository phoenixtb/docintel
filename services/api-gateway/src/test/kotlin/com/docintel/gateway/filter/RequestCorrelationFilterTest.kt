package com.docintel.gateway.filter

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class RequestCorrelationFilterTest {

    private val chain: WebFilterChain = mockk()

    private class Outcome(val forwarded: List<String>, val attribute: String?, val responseHeader: String?)

    private fun filter(vararg inbound: String): Outcome {
        val forwarded = slot<ServerWebExchange>()
        every { chain.filter(capture(forwarded)) } returns Mono.empty()
        val request = MockServerHttpRequest.get("/api/v1/documents")
            .apply { if (inbound.isNotEmpty()) header(RequestCorrelationFilter.REQUEST_ID_HEADER, *inbound) }
            .build()
        val exchange = MockServerWebExchange.from(request)

        RequestCorrelationFilter().filter(exchange, chain).then(exchange.response.setComplete()).block()

        return Outcome(
            forwarded = forwarded.captured.request.headers[RequestCorrelationFilter.REQUEST_ID_HEADER].orEmpty(),
            attribute = exchange.getAttribute(RequestCorrelationFilter.REQUEST_ID_ATTRIBUTE),
            responseHeader = exchange.response.headers.getFirst(RequestCorrelationFilter.REQUEST_ID_HEADER),
        )
    }

    private fun forwardedRequestIds(vararg inbound: String): List<String> = filter(*inbound).forwarded

    private fun assertIsUuid(value: String) {
        assertEquals(value, UUID.fromString(value).toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["req-123", "a", "trace.span_01-02", "123e4567-e89b-12d3-a456-426614174000"])
    fun `keeps a client request id of the documented shape`(inbound: String) {
        assertEquals(listOf(inbound), forwardedRequestIds(inbound))
    }

    @Test
    fun `keeps a client request id of exactly 64 characters`() {
        val inbound = "a".repeat(64)
        assertEquals(listOf(inbound), forwardedRequestIds(inbound))
    }

    @Test
    fun `generates a UUID when the client sends no request id`() {
        val forwarded = forwardedRequestIds().single()
        assertIsUuid(forwarded)
    }

    @ParameterizedTest
    @ValueSource(strings = ["x:victim", ":", "req 1", "req/1", "réq", ""])
    fun `replaces a client request id outside the documented shape with a UUID`(inbound: String) {
        val forwarded = forwardedRequestIds(inbound).single()
        assertNotEquals(inbound, forwarded)
        assertIsUuid(forwarded)
    }

    @Test
    fun `replaces a client request id longer than 64 characters with a UUID`() {
        val forwarded = forwardedRequestIds("a".repeat(65)).single()
        assertIsUuid(forwarded)
    }

    @Test
    fun `forwards exactly one request id when the client sends several`() {
        val forwarded = forwardedRequestIds("req-1", "x:victim")
        assertEquals(listOf("req-1"), forwarded)
    }

    @ParameterizedTest
    @ValueSource(strings = ["req-123", "x:victim"])
    fun `exposes the forwarded id to error handlers and the response header`(inbound: String) {
        val outcome = filter(inbound)
        val forwarded = outcome.forwarded.single()

        assertEquals(forwarded, outcome.attribute)
        assertEquals(forwarded, outcome.responseHeader)
    }
}
