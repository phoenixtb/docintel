package com.docintel.document.config

import io.micrometer.tracing.exporter.SpanExportingPredicate
import io.micrometer.tracing.exporter.SpanFilter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * What of a finished span is sent to the trace store (docs/adr/0013-traces-to-tempo.md).
 *
 * Health probes and metric scrapes arrive every few seconds and say nothing about a request;
 * their spans are dropped at export. The observation itself stays, so the request timers of
 * the actuator endpoints are unchanged.
 *
 * A query string can hold what a user typed, and the trace store is read by more people than
 * the data is: a span keeps the path of a request and never its query.
 */
@Configuration(proxyBeanMethods = false)
class TracingConfig {

    @Bean
    fun noActuatorSpans(): SpanExportingPredicate = SpanExportingPredicate { span ->
        PATH_TAGS.none { tag -> span.tags[tag]?.startsWith(ACTUATOR_PATH) == true }
    }

    @Bean
    fun noQueryStrings(): SpanFilter = SpanFilter { span ->
        if (URL_TAGS.any { tag -> span.tags[tag]?.contains('?') == true }) {
            span.setTags(span.tags.mapValues { (tag, value) -> if (tag in URL_TAGS) value.substringBefore('?') else value })
        }
        span
    }

    private companion object {
        const val ACTUATOR_PATH = "/actuator"

        /** The request path as Spring's server observations tag it: the route pattern, the path. */
        val PATH_TAGS = listOf("uri", "http.url")

        /** Every tag Spring's and the gateway's HTTP observations put a request URL in. */
        val URL_TAGS = setOf("uri", "http.url", "http.uri")
    }
}
