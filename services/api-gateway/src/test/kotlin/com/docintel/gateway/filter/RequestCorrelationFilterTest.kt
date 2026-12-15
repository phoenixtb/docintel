package com.docintel.gateway.filter

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class RequestCorrelationFilterTest {

    private val chain: GatewayFilterChain = mockk()

    private fun forwardedRequestIds(vararg inbound: String): List<String> {
        val forwarded = slot<ServerWebExchange>()
        every { chain.filter(capture(forwarded)) } returns Mono.empty()
        val request = MockServerHttpRequest.get("/api/v1/documents")
            .apply { if (inbound.isNotEmpty()) header(RequestCorrelationFilter.REQUEST_ID_HEADER, *inbound) }
            .build()

        RequestCorrelationFilter().filter(MockServerWebExchange.from(request), chain).block()

        return forwarded.captured.request.headers[RequestCorrelationFilter.REQUEST_ID_HEADER].orEmpty()
    }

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
}
