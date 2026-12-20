package com.docintel.document.messaging

import io.micrometer.tracing.Span
import io.micrometer.tracing.Tracer
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/**
 * Joins the trace an event carries by hand (`traceparent` in its envelope, [EventTrace]) to the
 * tracer that follows HTTP requests, in both directions:
 *
 * - an event queued while a request is handled continues the request's trace;
 * - handling a stream entry is a span of the trace the entry carries, so the calls made and
 *   the events queued meanwhile are its children.
 *
 * Without a tracer (plain tests) only the hand-carried trace remains, as before.
 */
@Component
class EventSpans(private val tracer: Tracer?) {

    @Autowired
    constructor(tracer: ObjectProvider<Tracer>) : this(tracer.ifAvailable)

    /**
     * The `traceparent` for an event queued now: the span the thread works under (a stream
     * entry being handled, else an HTTP request), else a new trace (a scheduled job).
     */
    fun traceparentForNewEvent(): String =
        EventTrace.current() ?: tracer?.currentSpan()?.let(::traceparentOf) ?: EventTrace.start()

    /**
     * Run [block] as the handling of one entry of [stream] that arrived with [traceparent]
     * (null or malformed: the handling starts a trace of its own). An exception [block] throws
     * marks the span failed and is rethrown.
     */
    fun <T> handling(stream: String, traceparent: String?, block: () -> T): T {
        val tracer = this.tracer ?: return EventTrace.under(traceparent, block)
        val builder = tracer.spanBuilder().name("$stream process").kind(Span.Kind.CONSUMER)
            .tag("messaging.system", "redis")
            .tag("messaging.destination.name", stream)
        parentOf(tracer, traceparent)?.let(builder::setParent) ?: builder.setNoParent()
        val span = builder.start()
        try {
            tracer.withSpan(span).use {
                // Events queued by the handler read the trace from EventTrace: give it this span,
                // so they become its children. A span that is not a real one (a no-op tracer)
                // has no ids; the entry's own traceparent then stays in force.
                return EventTrace.under(traceparentOf(span) ?: traceparent, block)
            }
        } catch (failure: Throwable) {
            span.error(failure)
            throw failure
        } finally {
            span.end()
        }
    }

    private fun parentOf(tracer: Tracer, traceparent: String?): io.micrometer.tracing.TraceContext? {
        val parts = traceparent?.takeIf { EventTrace.traceIdOf(it) != null }?.split("-") ?: return null
        return tracer.traceContextBuilder()
            .traceId(parts[1])
            .spanId(parts[2])
            .sampled(parts[3].toInt(16) and 1 == 1)
            .build()
    }

    private fun traceparentOf(span: Span): String? {
        val context = span.context()
        val candidate = "00-${context.traceId()}-${context.spanId()}-${if (context.sampled() == true) "01" else "00"}"
        return candidate.takeIf { EventTrace.traceIdOf(it) != null }
    }
}
