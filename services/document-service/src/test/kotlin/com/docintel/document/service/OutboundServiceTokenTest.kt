package com.docintel.document.service

import com.docintel.document.filter.ServiceTokenSigner
import com.docintel.document.filter.ServiceTokenVerifier
import com.docintel.document.filter.ServiceVerification
import com.docintel.document.filter.VerifiedService
import com.docintel.document.support.TestServices
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
 * What document-service puts on the wire when it calls ingestion-service: a service token that
 * ingestion-service, and no other backend, accepts as document-service acting for the tenant
 * of the call.
 */
class OutboundServiceTokenTest {

    private data class Received(val path: String, val token: String?, val tenantHeader: String?)

    private val clock = Clock.fixed(Instant.parse("2026-01-15T10:00:00Z"), ZoneOffset.UTC)
    private val signer = ServiceTokenSigner("document-service", TestServices.self.toECPrivateKey(), clock)
    private val received = CopyOnWriteArrayList<Received>()
    private lateinit var server: HttpServer
    private lateinit var client: VectorStoreClient

    @BeforeEach
    fun startIngestion() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received += Received(
                exchange.requestURI.path,
                exchange.requestHeaders.getFirst("X-Internal-Service-Token"),
                exchange.requestHeaders.getFirst("X-Tenant-Id"),
            )
            val body = """{"deleted": true}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        client = VectorStoreClient("http://127.0.0.1:${server.address.port}", signer)
    }

    @AfterEach
    fun stopIngestion() = server.stop(0)

    /** The called backend's view: it trusts document-service's key and accepts only its own name. */
    private fun asVerifiedBy(audience: String, token: String?): ServiceVerification =
        ServiceTokenVerifier(mapOf("document-service" to listOf(TestServices.self.toECPublicKey())), audience, clock)
            .verify(token.orEmpty())

    private fun assertSignedForIngestion(tenantId: String, call: Received) {
        val verified =
            assertInstanceOf(ServiceVerification.Verified::class.java, asVerifiedBy("ingestion-service", call.token))
        assertEquals(VerifiedService("document-service", tenantId), verified.caller)
        assertNull(call.tenantHeader, "the tenant travels in the token only")
        assertEquals(
            ServiceVerification.Refused("audience is not document-service"),
            asVerifiedBy("document-service", call.token),
        )
    }

    @Test
    fun `deleting a tenant's vectors is signed for ingestion-service and that tenant`() {
        assertTrue(runBlocking { client.deleteTenantVectors("tenant-a") })

        assertEquals("/vectors/tenant-a", received.single().path)
        assertSignedForIngestion("tenant-a", received.single())
    }

    @Test
    fun `deleting one document's vectors is signed for ingestion-service and that tenant`() {
        val documentId = UUID.fromString("00000000-0000-0000-0000-000000000001")

        assertTrue(runBlocking { client.deleteDocumentVectors("tenant-b", documentId) })

        assertEquals("/vectors/tenant-b/$documentId", received.single().path)
        assertSignedForIngestion("tenant-b", received.single())
    }
}
