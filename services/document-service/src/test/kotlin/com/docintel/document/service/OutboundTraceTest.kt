package com.docintel.document.service

import com.docintel.document.support.TestServices
import com.docintel.document.support.TestTracing
import com.docintel.identity.ServiceTokenSigner
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A call document-service makes to ingestion-service while it handles a request belongs to that
 * request's trace: it carries the W3C `traceparent` header with the trace id of the caller. The
 * calls are made the way the service makes them, blocking on a coroutine from the request thread.
 */
class OutboundTraceTest {

    private val clock = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC)
    private val signer = ServiceTokenSigner("document-service", TestServices.self.toECPrivateKey(), clock)
    private val tracing = TestTracing()
    private val traceparents = CopyOnWriteArrayList<String?>()
    private lateinit var server: HttpServer
    private val url get() = "http://127.0.0.1:${server.address.port}"

    @BeforeEach
    fun startIngestion() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            traceparents += exchange.requestHeaders.getFirst("traceparent")
            val body = """{"deleted": true}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stopIngestion() = server.stop(0)

    private fun traceIdOf(traceparent: String?): String? = traceparent?.split("-")?.getOrNull(1)

    @Test
    fun `the calls to ingestion-service carry the caller's trace`() {
        val client = VectorStoreClient(url, signer, tracing.registry)

        val (traceId, _) = tracing.inTrace {
            assertTrue(runBlocking { client.deleteTenantVectors("tenant-a") })
            assertTrue(runBlocking { client.deleteDocumentVectors("tenant-a", UUID.randomUUID()) })
        }

        assertEquals(listOf(traceId, traceId), traceparents.map(::traceIdOf))
        assertEquals(2, traceparents.toSet().size, "each call is a span of its own")
    }

    @Test
    fun `a client given no registry sends no trace header`() {
        assertTrue(runBlocking { VectorStoreClient(url, signer).deleteTenantVectors("tenant-a") })

        assertNull(traceparents.single())
    }
}
