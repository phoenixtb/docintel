package com.docintel.gateway.tracing

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.docintel.gateway.config.ScrubbedSpanExporter
import com.docintel.gateway.support.GatewayTestInfra
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.actuate.autoconfigure.tracing.SpanExporters
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * With tracing on, a request and the backend call made for it are one trace that starts at the
 * gateway: the backend receives the W3C `traceparent` header with the trace id the gateway works
 * under, never one the caller chose, and the gateway's log lines for the request carry that id. Redis points at a port nothing listens on so that a filter
 * inside the chain writes a line. Spans are exported to the stub server, which ignores them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TracePropagationTest {

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @Autowired
    private lateinit var spanExporters: SpanExporters

    private val lines = Lines()
    private val root get() = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger

    class Lines : AppenderBase<ILoggingEvent>() {
        val seen = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        override fun append(event: ILoggingEvent) {
            seen += event.formattedMessage to HashMap(event.mdcPropertyMap)
        }
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
            registry.add("spring.data.redis.host") { "127.0.0.1" }
            registry.add("spring.data.redis.port") { GatewayTestInfra.closedPort }
            registry.add("management.tracing.enabled") { true }
            registry.add("management.tracing.sampling.probability") { 1.0 }
            registry.add("management.otlp.tracing.endpoint") { "${GatewayTestInfra.wireMockUrl}/v1/traces" }
        }
    }

    @BeforeEach
    fun setUp() {
        GatewayTestInfra.resetStubs()
        GatewayTestInfra.wireMock.stubFor(post(urlPathEqualTo("/query")).willReturn(okJson("""{"answer": "a"}""")))
        lines.start()
        root.addAppender(lines)
    }

    @AfterEach
    fun tearDown() {
        root.detachAppender(lines)
        lines.stop()
    }

    private fun query() {
        webTestClient.post()
            .uri("/api/v1/query")
            .headers { it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme", subject = "user-1")) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"query": "q"}""")
            .exchange()
            .expectStatus().isOk
    }

    /** The `traceparent` the backend received, as (trace id, span id). */
    private fun receivedByBackend(): Pair<String, String> {
        val request = GatewayTestInfra.wireMock.findAll(postRequestedFor(urlPathEqualTo("/query"))).single()
        val parts = request.getHeader("traceparent").split("-")
        assertEquals(4, parts.size, "not a W3C traceparent: $parts")
        return parts[1] to parts[2]
    }

    @Test
    fun `a trace the caller names is not continued`() {
        webTestClient.post()
            .uri("/api/v1/query")
            .headers {
                it.setBearerAuth(GatewayTestInfra.token(tenantId = "acme", subject = "user-1"))
                it.set("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
                it.set("tracestate", "vendor=value")
                it.set("baggage", "userId=someone-else")
            }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"query": "q"}""")
            .exchange()
            .expectStatus().isOk

        val (traceId, _) = receivedByBackend()
        assertNotEquals("0af7651916cd43dd8448eb211c80319c", traceId)
        val request = GatewayTestInfra.wireMock.findAll(postRequestedFor(urlPathEqualTo("/query"))).single()
        assertFalse(request.containsHeader("tracestate"), "the caller's tracestate reached the backend")
        assertFalse(request.containsHeader("baggage"), "the caller's baggage reached the backend")
    }

    @Test
    fun `every span exporter is behind the scrubber`() {
        assertTrue(spanExporters.list().isNotEmpty())
        assertTrue(spanExporters.list().all { it is ScrubbedSpanExporter }, spanExporters.list().toString())
    }

    @Test
    fun `a request that arrives without a trace starts one, and its log lines carry the id the backend received`() {
        query()

        val (traceId, _) = receivedByBackend()
        assertTrue(traceId.matches(Regex("[0-9a-f]{32}")), traceId)

        // Written by QuotaEnforcementFilter when Redis gives no answer, on a Lettuce or timer thread.
        val line = lines.seen.firstOrNull { it.first.startsWith("Query quota not checked") }
        assertNotNull(line, "the quota filter's line was not written: ${lines.seen.map { it.first }}")
        assertEquals(traceId, line.second["traceId"])
    }
}
