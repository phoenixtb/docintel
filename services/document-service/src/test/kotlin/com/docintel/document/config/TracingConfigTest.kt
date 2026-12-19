package com.docintel.document.config

import io.micrometer.tracing.otel.bridge.CompositeSpanExporter
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What reaches the trace store: real OpenTelemetry spans go through the predicate and the
 * scrubber of [TracingConfig], chained as Spring Boot chains them, and the test reads what
 * would be sent.
 */
class TracingConfigTest {

    private val sent = CopyOnWriteArrayList<SpanData>()
    private val store = object : SpanExporter {
        override fun export(spans: Collection<SpanData>): CompletableResultCode {
            sent += spans
            return CompletableResultCode.ofSuccess()
        }
        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }
    private val tracer = SdkTracerProvider.builder()
        .addSpanProcessor(
            SimpleSpanProcessor.create(
                CompositeSpanExporter(
                    listOf(ScrubbedSpanExporter(store)), listOf(TracingConfig().noActuatorSpans()), emptyList(), emptyList(),
                )
            )
        )
        .build()
        .get("test")

    private fun span(vararg tags: Pair<String, String>) {
        val builder = tracer.spanBuilder("http get")
        tags.forEach { (key, value) -> builder.setAttribute(key, value) }
        builder.startSpan().end()
    }

    private fun tagsOf(attributes: io.opentelemetry.api.common.Attributes): Map<String, String> =
        attributes.asMap().map { (key, value) -> key.key to value.toString() }.toMap()

    private fun sentTags(): List<Map<String, String>> = sent.map { tagsOf(it.attributes) }

    @Test
    fun `a span is sent with the path of its request and without the query`() {
        span("http.url" to "/internal/documents?q=salary+of+jane", "uri" to "/internal/documents", "method" to "GET")
        span("http.uri" to "http://document-service:8080/internal/documents?size=1&q=jane")

        assertEquals(
            listOf(
                mapOf("http.url" to "/internal/documents", "uri" to "/internal/documents", "method" to "GET"),
                mapOf("http.uri" to "http://document-service:8080/internal/documents"),
            ),
            sentTags(),
        )
    }

    @Test
    fun `a tag that is not a url keeps its question mark`() {
        span("http.url" to "/internal/documents", "exception" to "what?")

        assertEquals("what?", sent.single().attributes.get(AttributeKey.stringKey("exception")))
    }

    @Test
    fun `a failed span is sent with the exception's type and without its message or stack trace`() {
        // As the tracing bridge records a failed observation: the exception, then the status with its message.
        val failure = IllegalArgumentException("Failed to convert 'size' with value: 'salary-of-jane'")
        val span = tracer.spanBuilder("http get").startSpan()
        span.recordException(failure)
        span.setStatus(StatusCode.ERROR, failure.message!!)
        span.addEvent("retry")
        span.end()

        val data = sent.single()
        assertEquals(StatusCode.ERROR, data.status.statusCode)
        assertEquals("", data.status.description)
        assertEquals(
            listOf(
                "exception" to mapOf("exception.type" to "java.lang.IllegalArgumentException"),
                "retry" to emptyMap(),
            ),
            data.events.map { it.name to tagsOf(it.attributes) },
        )
    }

    @Test
    fun `the span of a probe or a scrape is not sent`() {
        span("uri" to "/actuator/health/readiness")
        span("http.url" to "/actuator/prometheus", "uri" to "UNKNOWN")
        span("http.url" to "/internal/documents", "uri" to "/internal/documents")

        assertEquals(listOf("/internal/documents"), sentTags().map { it["uri"] })
    }
}
