package com.docintel.gateway.logging

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Gateway log lines carry the ids of the request they belong to. Redis and document-service
 * point at a port nothing listens on, which makes two filters and the upstream error handler
 * each write a line: one inside the filter chain after the tenant is known, one outside it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LogContextTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    private val lines = Lines()
    private val root get() = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger

    /** A line as written: its text and the MDC of the thread that wrote it, read at that moment. */
    data class Line(val logger: String, val text: String, val mdc: Map<String, String>)

    class Lines : AppenderBase<ILoggingEvent>() {
        val seen = CopyOnWriteArrayList<Line>()
        override fun append(event: ILoggingEvent) {
            seen += Line(event.loggerName, event.formattedMessage, HashMap(event.mdcPropertyMap))
        }
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
            val closed = "127.0.0.1"
            registry.add("spring.data.redis.host") { closed }
            registry.add("spring.data.redis.port") { GatewayTestInfra.closedPort }
            registry.add("DOCUMENT_SERVICE_URL") { "http://$closed:${GatewayTestInfra.closedPort}" }
        }
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
        lines.start()
        root.addAppender(lines)
    }

    @AfterEach
    fun tearDown() {
        root.detachAppender(lines)
        lines.stop()
    }

    @Test
    fun `a line written inside the filter chain carries the request, tenant and user ids`() {
        GatewayTestInfra.wireMock.stubFor(post(urlPathEqualTo("/query")).willReturn(okJson("""{"answer": "a"}""")))

        webTestClient.post()
            .uri("/api/v1/query")
            .header("X-Request-Id", "log-context-1")
            .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme", subject = "user-1")) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"query": "q"}""")
            .exchange()
            .expectStatus().isOk

        // Written by QuotaEnforcementFilter when Redis gives no answer, on a Lettuce or timer thread.
        val line = lines.seen.firstOrNull { it.text.startsWith("Query quota not checked") }
        assertNotNull(line, "the quota filter's line was not written: ${lines.seen.map { it.text }}")
        assertEquals("log-context-1", line.mdc[LogContext.REQUEST_ID])
        assertEquals("acme", line.mdc[LogContext.TENANT_ID])
        assertEquals("user-1", line.mdc[LogContext.USER_ID])
    }

    @Test
    fun `the lines of a request the error handler answered carry its ids and the status sent`() {
        webTestClient.get()
            .uri("/api/v1/documents")
            .header("X-Request-Id", "log-context-2")
            .headers { it.setBearerAuth(GatewayTestInfra.token()) }
            .exchange()
            .expectStatus().isEqualTo(503)

        val line = lines.seen.firstOrNull { it.text.startsWith("Upstream failure") }
        assertNotNull(line, "the handler's line was not written: ${lines.seen.map { it.text }}")
        assertEquals("log-context-2", line.mdc[LogContext.REQUEST_ID])
        assertEquals("acme", line.mdc[LogContext.TENANT_ID])

        // The access line of the same request is written after the chain failed, by the handler's commit.
        val access = lines.seen.single { it.logger == "com.docintel.gateway.access" }
        assertTrue(access.text.startsWith("GET /api/v1/documents -> 503 in "), access.text)
        assertEquals("log-context-2", access.mdc[LogContext.REQUEST_ID])
        assertEquals("acme", access.mdc[LogContext.TENANT_ID])
    }

    @Test
    fun `one request's ids do not appear on another request's lines`() {
        GatewayTestInfra.wireMock.stubFor(post(urlPathEqualTo("/query")).willReturn(okJson("""{"answer": "a"}""")))

        listOf("log-context-a" to "acme", "log-context-b" to "globex").forEach { (requestId, tenant) ->
            webTestClient.post()
                .uri("/api/v1/query")
                .header("X-Request-Id", requestId)
                .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = tenant)) }
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"query": "q"}""")
                .exchange()
                .expectStatus().isOk
        }

        val quotaLines = lines.seen.filter { it.text.startsWith("Query quota not checked") }
        assertEquals(
            setOf("log-context-a" to "acme", "log-context-b" to "globex"),
            quotaLines.map { it.mdc[LogContext.REQUEST_ID] to it.mdc[LogContext.TENANT_ID] }.toSet(),
        )
    }

    @Test
    fun `no line holds the access token or a cookie value`() {
        val token = GatewayTestInfra.token()

        webTestClient.get()
            .uri("/api/v1/documents")
            .headers { it.setBearerAuth(token) }
            .cookie("SESSION", "cookie-value-that-must-not-be-logged")
            .exchange()
            .expectStatus().isEqualTo(503)

        assertTrue(lines.seen.isNotEmpty())
        lines.seen.forEach { line ->
            val everything = line.text + line.mdc.values.joinToString(" ")
            assertFalse(token in everything, "the access token is in a line of ${line.logger}")
            assertFalse("cookie-value-that-must-not-be-logged" in everything, "a cookie value is in a line of ${line.logger}")
        }
    }
}
