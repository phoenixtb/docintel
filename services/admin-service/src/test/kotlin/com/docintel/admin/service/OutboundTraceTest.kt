package com.docintel.admin.service

import com.docintel.admin.support.TestServices
import com.docintel.admin.support.TestTracing
import com.docintel.identity.ServiceTokenSigner
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A call admin-service makes to another backend while it handles a request belongs to that
 * request's trace: it carries the W3C `traceparent` header with the trace id of the caller.
 */
class OutboundTraceTest {

    private val clock = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC)
    private val signer = ServiceTokenSigner("admin-service", TestServices.self.toECPrivateKey(), clock)
    private val tracing = TestTracing()
    private val traceparents = CopyOnWriteArrayList<String?>()
    private lateinit var server: HttpServer
    private val url get() = "http://127.0.0.1:${server.address.port}"

    @BeforeEach
    fun startBackend() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            traceparents += exchange.requestHeaders.getFirst("traceparent")
            val body = """{"documents_remaining": 0, "conversations_deleted": 0}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stopBackend() = server.stop(0)

    private fun traceIdOf(traceparent: String?): String? = traceparent?.split("-")?.getOrNull(1)

    @Test
    fun `the calls to document-service, rag-service and analytics-service carry the caller's trace`() {
        val (traceId, _) = tracing.inTrace {
            DocumentServiceClient(url, signer, tracing.registry).purgeTenant("tenant-a")
            RagServiceClient(url, signer, tracing.registry).deleteAllConversations("tenant-a")
            AnalyticsServiceClient(url, signer, tracing.registry).getTenantStats("tenant-a")
        }

        assertEquals(3, traceparents.size)
        assertEquals(listOf(traceId, traceId, traceId), traceparents.map(::traceIdOf))
        assertEquals(3, traceparents.toSet().size, "each call is a span of its own")
    }

    @Test
    fun `a client given no registry sends no trace header`() {
        DocumentServiceClient(url, signer).purgeTenant("tenant-a")

        assertNull(traceparents.single())
    }
}
