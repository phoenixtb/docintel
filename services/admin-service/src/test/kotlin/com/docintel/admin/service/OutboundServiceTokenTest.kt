package com.docintel.admin.service

import com.docintel.admin.filter.ServiceTokenSigner
import com.docintel.admin.filter.ServiceTokenVerifier
import com.docintel.admin.filter.ServiceVerification
import com.docintel.admin.filter.VerifiedService
import com.docintel.admin.support.TestServices
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What admin-service puts on the wire when it calls another backend: a service token that the
 * called backend, and no other, accepts as admin-service acting for the tenant of the call.
 */
class OutboundServiceTokenTest {

    private data class Received(val path: String, val token: String?, val tenantHeader: String?)

    private val clock = Clock.fixed(Instant.parse("2026-01-15T10:00:00Z"), ZoneOffset.UTC)
    private val signer = ServiceTokenSigner("admin-service", TestServices.self.toECPrivateKey(), clock)
    private val received = CopyOnWriteArrayList<Received>()
    private lateinit var server: HttpServer
    private lateinit var url: String

    @BeforeEach
    fun startBackend() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received += Received(
                exchange.requestURI.path,
                exchange.requestHeaders.getFirst("X-Internal-Service-Token"),
                exchange.requestHeaders.getFirst("X-Tenant-Id"),
            )
            val body = """{"documents_remaining": 0}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        url = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun stopBackend() = server.stop(0)

    /** The called backend's view: it trusts admin-service's key and accepts only its own name. */
    private fun asVerifiedBy(audience: String, token: String?): ServiceVerification =
        ServiceTokenVerifier(mapOf("admin-service" to listOf(TestServices.self.toECPublicKey())), audience, clock)
            .verify(token.orEmpty())

    private fun assertSignedFor(audience: String, tenantId: String, call: Received) {
        val verified = assertInstanceOf(ServiceVerification.Verified::class.java, asVerifiedBy(audience, call.token))
        assertEquals(VerifiedService("admin-service", tenantId), verified.caller)
        assertNull(call.tenantHeader, "the tenant travels in the token only")
        OTHER_BACKENDS.filter { it != audience }.forEach { other ->
            assertEquals(
                ServiceVerification.Refused("audience is not $other"), asVerifiedBy(other, call.token),
            )
        }
    }

    @Test
    fun `the document-service client signs for document-service and the tenant being deleted`() {
        DocumentServiceClient(url, signer).purgeTenant("tenant-a")

        assertSignedFor("document-service", "tenant-a", received.single())
    }

    @Test
    fun `the rag-service client signs for rag-service and the tenant being deleted`() {
        RagServiceClient(url, signer).deleteAllConversations("tenant-a")

        assertSignedFor("rag-service", "tenant-a", received.single())
    }

    @Test
    fun `the analytics client signs every call for analytics-service and that call's tenant`() {
        val client = AnalyticsServiceClient(url, signer)

        client.getTenantStats("tenant-a")
        client.deleteTenantData("tenant-b")

        assertEquals(2, received.size)
        assertSignedFor("analytics-service", "tenant-a", received[0])
        assertSignedFor("analytics-service", "tenant-b", received[1])
        assertNotEquals(received[0].token, received[1].token)
    }

    private companion object {
        val OTHER_BACKENDS = listOf("document-service", "rag-service", "analytics-service", "admin-service")
    }
}
