package com.docintel.document.support

import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import io.micrometer.observation.transport.SenderContext
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.handler.DefaultTracingObservationHandler
import io.micrometer.tracing.handler.PropagatingSenderTracingObservationHandler
import io.micrometer.tracing.otel.bridge.OtelBaggageManager
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext
import io.micrometer.tracing.otel.bridge.OtelPropagator
import io.micrometer.tracing.otel.bridge.OtelTracer
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.sdk.trace.SdkTracerProvider

/**
 * An observation registry wired as Spring Boot wires it when tracing is on: observations become
 * OpenTelemetry spans, and a client call is given the W3C `traceparent` header. Nothing is
 * exported.
 */
class TestTracing {
    private val otel = SdkTracerProvider.builder().build().get("test")
    private val context = OtelCurrentTraceContext()
    private val tracer = OtelTracer(otel, context, {}, OtelBaggageManager(context, emptyList(), emptyList()))

    val registry: ObservationRegistry = ObservationRegistry.create().apply {
        observationConfig()
            .observationHandler(
                // First match wins: a client call gets the propagating handler, the rest the default.
                ObservationHandler.FirstMatchingCompositeObservationHandler(
                    PropagatingSenderTracingObservationHandler<SenderContext<Any>>(
                        tracer, OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel),
                    ),
                    DefaultTracingObservationHandler(tracer),
                )
            )
    }

    /** Runs [block] inside a span, as a request being handled is, and returns that span's trace id. */
    fun <T> inTrace(block: () -> T): Pair<String, T> {
        val observation = Observation.start("test.request", registry)
        return observation.openScope().use {
            val traceId = tracer.currentSpan()!!.context().traceId()
            val result = block()
            observation.stop()
            traceId to result
        }
    }
}
