package com.docintel.document.config

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.HttpMethod
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Startup validation of QDRANT_* settings and the key on outgoing calls; no network. */
class QdrantPropertiesTest {

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration::class.java))
        .withUserConfiguration(QdrantConfig::class.java)

    @Test
    fun `starts with a url and a key`() {
        runner.withPropertyValues("qdrant.url=http://qdrant:6333", "qdrant.api-key=k3y-value").run { ctx ->
            assertNull(ctx.startupFailure)
            assertNotNull(ctx.getBean(QdrantProperties::class.java))
        }
    }

    @Test
    fun `refuses to start without an api key`() {
        runner.withPropertyValues("qdrant.url=http://qdrant:6333", "qdrant.api-key=")
            .run { ctx -> assertNotNull(ctx.startupFailure) }
    }

    @Test
    fun `refuses to start when the url is not an http URL`() {
        runner.withPropertyValues("qdrant.url=qdrant:6333", "qdrant.api-key=k3y-value")
            .run { ctx -> assertNotNull(ctx.startupFailure) }
    }

    @Test
    fun `toString never reveals the key`() {
        val rendered = QdrantProperties("http://qdrant:6333", "k3y-value").toString()

        assertFalse("k3y-value" in rendered)
        assertTrue("qdrant:6333" in rendered)
    }

    @Test
    fun `every request of the client carries the key in the api-key header`() {
        val rest = QdrantProperties("http://qdrant:6333", "k3y-value").restTemplate()
        val server = MockRestServiceServer.bindTo(rest).build()
        server.expect(requestTo("http://qdrant:6333/collections/documents_t1"))
            .andExpect(method(HttpMethod.GET))
            .andExpect(header("api-key", "k3y-value"))
            .andRespond(withSuccess())
        server.expect(requestTo("http://qdrant:6333/collections/documents_t1"))
            .andExpect(method(HttpMethod.DELETE))
            .andExpect(header("api-key", "k3y-value"))
            .andRespond(withSuccess())

        rest.getForObject("http://qdrant:6333/collections/documents_t1", String::class.java)
        rest.delete("http://qdrant:6333/collections/documents_t1")

        server.verify()
    }

    @Test
    fun `no call is made on the connection of an earlier one, which Qdrant may be closing`() {
        val callers = mutableListOf<InetSocketAddress>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            callers += exchange.remoteAddress
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val rest = QdrantProperties(url, "k3y-value").restTemplate()

            repeat(2) { rest.postForObject("$url/points/count", mapOf("exact" to true), String::class.java) }
            rest.delete("$url/collections/documents_t1")
        } finally {
            server.stop(0)
        }

        assertEquals(3, callers.toSet().size)
    }
}
