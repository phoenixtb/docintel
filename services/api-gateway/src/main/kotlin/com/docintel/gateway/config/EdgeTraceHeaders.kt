package com.docintel.gateway.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory

/**
 * A trace starts at the gateway. The gateway is the public edge, and a caller's trace headers
 * would let anyone choose the trace id their request is stored under (joining or polluting
 * another trace) and set the sampled flag, which overrides the sampling rate. They are removed
 * before the server observation reads them, which is before any `WebFilter` runs; hence a
 * decorator of the HTTP handler. `baggage` goes too: it is forwarded to backends as sent.
 */
@Configuration(proxyBeanMethods = false)
class EdgeTraceHeaders {

    @Bean
    fun dropCallerTraceHeaders(): HttpHandlerDecoratorFactory = HttpHandlerDecoratorFactory { handler ->
        HttpHandler { request, response ->
            if (HEADERS.none { request.headers.containsKey(it) }) {
                handler.handle(request, response)
            } else {
                handler.handle(request.mutate().headers { headers -> HEADERS.forEach(headers::remove) }.build(), response)
            }
        }
    }

    companion object {
        /** W3C Trace Context and Baggage, and the B3 forms. */
        val HEADERS = listOf(
            "traceparent", "tracestate", "baggage", "b3", "X-B3-TraceId", "X-B3-SpanId", "X-B3-ParentSpanId", "X-B3-Sampled", "X-B3-Flags",
        )
    }
}
