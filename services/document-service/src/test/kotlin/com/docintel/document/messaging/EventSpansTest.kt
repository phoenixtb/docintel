package com.docintel.document.messaging

import com.docintel.document.support.TestTracing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The trace an event carries in its envelope and the tracer's trace of the work being done are
 * one trace, through a real OpenTelemetry tracer wired as Spring Boot wires it.
 */
class EventSpansTest {

    private val tracing = TestTracing()
    private val spans = EventSpans(tracing.tracer)
    private val entryTrace = "0af7651916cd43dd8448eb211c80319c"
    private val entrySpan = "b7ad6b7169203331"

    private fun parts(traceparent: String) = traceparent.split("-")

    @Test
    fun `handling an entry is a span whose parent is the span that queued the event`() {
        var traceId: String? = null
        var parentId: String? = null
        spans.handling(StreamTopics.FILES_AVAILABLE, "00-$entryTrace-$entrySpan-01") {
            val context = tracing.tracer.currentSpan()!!.context()
            traceId = context.traceId()
            parentId = context.parentId()
        }

        assertEquals(entryTrace, traceId)
        assertEquals(entrySpan, parentId)
        assertNull(tracing.tracer.currentSpan(), "the span stayed in scope after the entry")
    }

    @Test
    fun `an event queued while an entry is handled is a child of that handling`() {
        var queued = ""
        var handlingSpan = ""
        spans.handling(StreamTopics.FILES_AVAILABLE, "00-$entryTrace-$entrySpan-01") {
            handlingSpan = tracing.tracer.currentSpan()!!.context().spanId()
            queued = spans.traceparentForNewEvent()
        }

        assertEquals(listOf("00", entryTrace, handlingSpan, "01"), parts(queued))
        assertNotEquals(entrySpan, handlingSpan)
        assertNull(EventTrace.current(), "the thread kept the entry's trace")
    }

    @Test
    fun `an entry that was not sampled is handled and passed on as not sampled`() {
        var queued = ""
        spans.handling(StreamTopics.FILES_AVAILABLE, "00-$entryTrace-$entrySpan-00") {
            queued = spans.traceparentForNewEvent()
        }

        assertEquals(entryTrace, parts(queued)[1])
        assertEquals("00", parts(queued)[3])
    }

    @Test
    fun `an entry without a usable traceparent starts a trace, and its events carry it`() {
        for (traceparent in listOf(null, "junk", "00-${"0".repeat(32)}-$entrySpan-01")) {
            var queued = ""
            var traceId = ""
            spans.handling(StreamTopics.INGESTION_COMPLETE, traceparent) {
                traceId = tracing.tracer.currentSpan()!!.context().traceId()
                queued = spans.traceparentForNewEvent()
            }
            assertEquals(traceId, parts(queued)[1])
            assertNotEquals(entryTrace, traceId)
        }
    }

    @Test
    fun `an event queued while a request is handled continues the request's trace`() {
        val (traceId, seen) = tracing.inTrace {
            tracing.tracer.currentSpan()!!.context().spanId() to spans.traceparentForNewEvent()
        }
        val (requestSpan, queued) = seen

        assertEquals(listOf("00", traceId, requestSpan, "01"), parts(queued))
    }

    @Test
    fun `an event queued outside a request and outside an entry starts a trace`() {
        val first = spans.traceparentForNewEvent()

        assertTrue(EventTrace.traceIdOf(first) != null)
        assertNotEquals(first, spans.traceparentForNewEvent())
    }

    @Test
    fun `a handler's exception is rethrown and leaves no span or trace on the thread`() {
        assertThrows(IllegalStateException::class.java) {
            spans.handling(StreamTopics.FILES_AVAILABLE, "00-$entryTrace-$entrySpan-01") { error("boom") }
        }

        assertNull(tracing.tracer.currentSpan())
        assertNull(EventTrace.current())
    }

    @Test
    fun `without a tracer the entry's own traceparent is the trace, as before`() {
        val plain = EventSpans(null)
        var during: String? = null
        plain.handling(StreamTopics.FILES_AVAILABLE, "00-$entryTrace-$entrySpan-01") { during = plain.traceparentForNewEvent() }

        assertEquals("00-$entryTrace-$entrySpan-01", during)
        assertNull(EventTrace.current())
    }
}
