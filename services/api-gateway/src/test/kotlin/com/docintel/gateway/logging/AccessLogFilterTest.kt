package com.docintel.gateway.logging

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.docintel.gateway.filter.RequestCorrelationFilter
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AccessLogFilterTest {

    data class Line(val text: String, val fields: Map<String, Any?>, val mdc: Map<String, String>)

    private val lines = CopyOnWriteArrayList<Line>()
    private val appender = object : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            lines += Line(
                event.formattedMessage,
                event.keyValuePairs.orEmpty().associate { it.key to it.value },
                HashMap(event.mdcPropertyMap),
            )
        }
    }
    private val logger = LoggerFactory.getLogger("com.docintel.gateway.access") as Logger
    private val filter = AccessLogFilter(managementPort = 9080, serverPort = 8080)

    @BeforeEach
    fun attach() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun exchange(uri: String): MockServerWebExchange =
        MockServerWebExchange.from(MockServerHttpRequest.get(uri)).also {
            it.attributes[RequestCorrelationFilter.REQUEST_ID_ATTRIBUTE] = "req-1"
        }

    @Test
    fun `writes one line with method, path, status and the request id`() {
        val exchange = exchange("/api/v1/documents")
        val chain = WebFilterChain { ex ->
            ex.response.statusCode = HttpStatus.FORBIDDEN
            ex.response.setComplete()
        }

        filter.filter(exchange, chain).block()

        assertEquals(1, lines.size)
        val line = lines.single()
        assertEquals("GET", line.fields["http.request.method"])
        assertEquals("/api/v1/documents", line.fields["url.path"])
        assertEquals(403, line.fields["http.response.status_code"])
        assertEquals("req-1", line.mdc[LogContext.REQUEST_ID])
        assertEquals(true, line.text.startsWith("GET /api/v1/documents -> 403 in "))
    }

    @Test
    fun `leaves the query string out`() {
        val exchange = exchange("/auth/callback?code=authorization-code&state=s")
        val chain = WebFilterChain { ex ->
            ex.response.statusCode = HttpStatus.FOUND
            ex.response.setComplete()
        }

        filter.filter(exchange, chain).block()

        val line = lines.single()
        assertEquals("/auth/callback", line.fields["url.path"])
        assertFalse("authorization-code" in line.text + line.fields.values.joinToString(" "))
    }

    @Test
    fun `a request that ends with nothing committed is logged without a status`() {
        val exchange = exchange("/api/v1/documents")
        // A status was set and never sent: what a proxied call leaves when the client goes away.
        val chain = WebFilterChain { ex ->
            ex.response.statusCode = HttpStatus.OK
            Mono.empty()
        }

        filter.filter(exchange, chain).block()

        val line = lines.single()
        assertNull(line.fields["http.response.status_code"])
        assertEquals(true, line.text.startsWith("GET /api/v1/documents -> no response in "))
    }

    @Test
    fun `a request on the management port is not logged`() {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/actuator/health").localAddress(InetSocketAddress("127.0.0.1", 9080)),
        )

        filter.filter(exchange, WebFilterChain { it.response.setComplete() }).block()

        assertEquals(0, lines.size)
    }

    @Test
    fun `a management port that is the API port skips nothing`() {
        val sharedPort = AccessLogFilter(managementPort = 8080, serverPort = 8080)
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/v1/documents").localAddress(InetSocketAddress("127.0.0.1", 8080)),
        )

        sharedPort.filter(exchange, WebFilterChain { it.response.setComplete() }).block()

        assertEquals(1, lines.size)
    }

    @Test
    fun `the line carries the tenant and user the exchange holds, and leaves the thread's MDC as it was`() {
        val exchange = exchange("/api/v1/documents")
        exchange.attributes[LogContext.TENANT_ID_ATTRIBUTE] = "acme"
        exchange.attributes[LogContext.USER_ID_ATTRIBUTE] = "user-1"
        MDC.put(LogContext.REQUEST_ID, "another-scope")

        try {
            filter.filter(exchange, WebFilterChain { it.response.setComplete() }).block()

            val line = lines.single()
            assertEquals("req-1", line.mdc[LogContext.REQUEST_ID])
            assertEquals("acme", line.mdc[LogContext.TENANT_ID])
            assertEquals("user-1", line.mdc[LogContext.USER_ID])
            assertEquals("another-scope", MDC.get(LogContext.REQUEST_ID))
            assertNull(MDC.get(LogContext.TENANT_ID))
        } finally {
            MDC.clear()
        }
    }

    @Test
    fun `a failing chain is still logged once`() {
        val exchange = exchange("/api/v1/documents")
        val chain = WebFilterChain { Mono.error(IllegalStateException("boom")) }

        runCatching { filter.filter(exchange, chain).block() }

        assertEquals(1, lines.size)
    }
}
