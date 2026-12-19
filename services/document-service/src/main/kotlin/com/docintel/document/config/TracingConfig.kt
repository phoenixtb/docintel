package com.docintel.document.config

import io.micrometer.tracing.exporter.SpanExportingPredicate
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.EventData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.data.StatusData
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.actuate.autoconfigure.tracing.SpanExporters
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * What of a finished span is sent to the trace store (docs/adr/0013-traces-to-tempo.md).
 *
 * Health probes and metric scrapes arrive every few seconds and say nothing about a request;
 * their spans are dropped at export. The observation itself stays, so the request timers of
 * the actuator endpoints are unchanged.
 *
 * The trace store is read by more people than the data is, so every exporter is wrapped in
 * [ScrubbedSpanExporter].
 */
@Configuration(proxyBeanMethods = false)
class TracingConfig {

    @Bean
    fun noActuatorSpans(): SpanExportingPredicate = SpanExportingPredicate { span ->
        PATH_TAGS.none { tag -> span.tags[tag]?.startsWith(ACTUATOR_PATH) == true }
    }

    /** Replaces Boot's list of exporters with the same exporters, each behind the scrubber. */
    @Bean
    fun spanExporters(exporters: ObjectProvider<SpanExporter>): SpanExporters =
        SpanExporters.of(exporters.orderedStream().map<SpanExporter> { ScrubbedSpanExporter(it) }.toList())

    private companion object {
        const val ACTUATOR_PATH = "/actuator"

        /** The request path as Spring's server observations tag it: the route pattern, the path. */
        val PATH_TAGS = listOf("uri", "http.url")
    }
}

/**
 * Sends spans on without the parts that can hold what a user typed:
 *
 * - a URL attribute keeps its path and loses its query string;
 * - a recorded exception keeps its type and loses its message and stack trace (the message of
 *   a binding or parsing failure quotes the rejected parameter or body);
 * - the status keeps its code and loses its description, which is the same message.
 *
 * The full exception is in the service's log, on a line with the span's `traceId`.
 */
class ScrubbedSpanExporter(private val delegate: SpanExporter) : SpanExporter {

    override fun export(spans: Collection<SpanData>): CompletableResultCode = delegate.export(spans.map(::Scrubbed))

    override fun flush(): CompletableResultCode = delegate.flush()

    override fun shutdown(): CompletableResultCode = delegate.shutdown()

    private class Scrubbed(span: SpanData) : DelegatingSpanData(span) {
        private val attributes: Attributes = span.attributes.toBuilder().apply {
            URL_KEYS.forEach { key -> span.attributes.get(key)?.let { put(key, it.substringBefore('?')) } }
        }.build()

        private val events: List<EventData> = span.events.map { event ->
            val type = event.attributes.get(EXCEPTION_TYPE)
            EventData.create(
                event.epochNanos,
                event.name,
                if (type == null) Attributes.empty() else Attributes.of(EXCEPTION_TYPE, type),
            )
        }

        private val status: StatusData = StatusData.create(span.status.statusCode, "")

        override fun getAttributes(): Attributes = attributes
        override fun getEvents(): List<EventData> = events
        override fun getStatus(): StatusData = status
    }

    private companion object {
        /** Every attribute Spring's and the gateway's HTTP observations put a request URL in. */
        val URL_KEYS = listOf("uri", "http.url", "http.uri").map { AttributeKey.stringKey(it) }
        val EXCEPTION_TYPE: AttributeKey<String> = AttributeKey.stringKey("exception.type")
    }
}
