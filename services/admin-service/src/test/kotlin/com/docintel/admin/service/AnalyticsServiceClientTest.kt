package com.docintel.admin.service

import com.docintel.admin.dto.TenantQueryStats
import com.docintel.identity.ServiceTokenSigner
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
 * The requests the client sends and the answers it reads, against a stub HTTP server. The
 * routes and the stats body are the ones analytics-service-py's `tests/test_tenant_data.py`
 * asserts on its side. That each call carries a token for analytics-service and the call's
 * tenant, the only place the tenant travels, is `OutboundServiceTokenTest`.
 */
class AnalyticsServiceClientTest {

    private val signer = ServiceTokenSigner("admin-service", TestServices.self.toECPrivateKey(), Clock.systemUTC())
    private val requests = CopyOnWriteArrayList<String>()
    private var status = 200
    private var body = "{}"
    private lateinit var server: HttpServer
    private lateinit var client: AnalyticsServiceClient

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
        client = AnalyticsServiceClient("http://127.0.0.1:${server.address.port}", signer)
    }

    @AfterEach
    fun stopBackend() = server.stop(0)

    @Test
    fun `reads a tenant's stats from the route that names no tenant`() {
        body = """{"totalQueries": 8, "queriesLast24h": 4, "cacheHitRate": 0.25}"""

        val stats = client.getTenantStats("tenant-a")

        assertEquals(TenantQueryStats(totalQueries = 8, queriesLast24h = 4, cacheHitRate = 0.25), stats)
        assertEquals(listOf("GET /internal/analytics/tenant/stats"), requests)
    }

    @Test
    fun `stats are zero when analytics-service fails`() {
        status = 503
        body = """{"status": 503, "code": "ANALYTICS_STORE_UNAVAILABLE", "detail": "x"}"""

        assertEquals(TenantQueryStats(), client.getTenantStats("tenant-a"))
    }

    @Test
    fun `a removal analytics-service did not confirm is thrown, so the deletion step is retried`() {
        status = 503
        body = """{"status": 503, "code": "TENANT_REMOVAL_PENDING", "detail": "x"}"""

        assertThrows(HttpServerErrorException.ServiceUnavailable::class.java) { client.deleteTenantData("tenant-a") }
    }

    @Test
    fun `removes a tenant's data through the route that names no tenant`() {
        body = """{"tenant_id": "tenant-a", "removed": {"query_events": 2, "feedback_events": 1}}"""

        client.deleteTenantData("tenant-a")

        assertEquals(listOf("DELETE /internal/analytics/tenant"), requests)
    }
}
