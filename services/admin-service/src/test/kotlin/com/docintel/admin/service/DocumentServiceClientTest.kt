package com.docintel.admin.service

import com.docintel.admin.filter.ServiceTokenSigner
import com.docintel.admin.support.TestServices
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.web.client.HttpServerErrorException
import java.net.InetSocketAddress
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The request the client sends and the answers it reads, against a stub HTTP server. The route
 * and the body are the ones document-service's `TenantDataControllerTest` asserts on its side.
 */
class DocumentServiceClientTest {

    private val signer = ServiceTokenSigner("admin-service", TestServices.self.toECPrivateKey(), Clock.systemUTC())
    private val requests = CopyOnWriteArrayList<String>()
    private var status = 200
    private var body = "{}"
    private lateinit var server: HttpServer
    private lateinit var client: DocumentServiceClient

    @BeforeEach
    fun startBackend() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path}"
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        client = DocumentServiceClient("http://127.0.0.1:${server.address.port}", signer)
    }

    @AfterEach
    fun stopBackend() = server.stop(0)

    @Test
    fun `asks for the tenant's removal and returns how many documents remain`() {
        body = """{"tenant_id": "tenant-a", "documents_remaining": 3}"""

        assertEquals(3L, client.purgeTenant("tenant-a"))
        assertEquals(listOf("DELETE /internal/tenant-data"), requests)
    }

    @Test
    fun `an answer without the count is an error, never read as nothing remaining`() {
        body = """{"tenant_id": "tenant-a"}"""

        assertThrows(IllegalStateException::class.java) { client.purgeTenant("tenant-a") }
    }

    @Test
    fun `a failure of document-service is thrown`() {
        status = 500

        assertThrows(HttpServerErrorException::class.java) { client.purgeTenant("tenant-a") }
    }
}
