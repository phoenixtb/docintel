"""
Request traces for a FastAPI service (docs/adr/0013-traces-to-tempo.md).

`configure_tracing(app, service=...)` makes every request the service handles a span that
continues the caller's trace, and every call it makes with httpx or httpx2 (the OpenAI SDK's
transport) a client span that carries `traceparent` on. Finished spans go to the trace store over OTLP/HTTP, in batches, from a
background thread; a store that is down costs the spans of that time and nothing else.

The switches are the ones the Kotlin services read:

    TRACING_ENABLED               "true" switches tracing on; anything else: this module does nothing
    TRACING_SAMPLING_PROBABILITY  share of new traces kept, 0.0 to 1.0, default 0.1; a caller's
                                  decision is followed when the caller sent one
    OTLP_TRACES_ENDPOINT          default http://localhost:4318/v1/traces

Needs the `otel` extra; the imports are inside the functions so that a process with tracing
off, or a consumer of another submodule, does not load the SDK.
"""

from __future__ import annotations

import asyncio
import importlib.util
import logging
import os
import re
from contextlib import contextmanager
from concurrent.futures import Future, ThreadPoolExecutor
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from collections.abc import Callable, Iterator, Sequence

    from opentelemetry.sdk.trace import ReadableSpan
    from opentelemetry.sdk.trace.export import SpanExporter, SpanExportResult

logger = logging.getLogger(__name__)

DEFAULT_ENDPOINT = "http://localhost:4318/v1/traces"
DEFAULT_SAMPLING_PROBABILITY = 0.1

# Probes and scrapes arrive every few seconds and say nothing about a request. Each entry is a
# regular expression searched in the request URL.
UNTRACED_URLS = r"/health$,/metrics$"

# Attributes the HTTP instrumentation puts a URL in. A query string can hold what a user typed.
_URL_ATTRIBUTES = ("http.url", "http.target", "url.full")
# Removed whole: the query, the end user's browser (the gateway forwards User-Agent), and any
# header an operator switched on with OTEL_INSTRUMENTATION_HTTP_CAPTURE_HEADERS_*.
_DROPPED_ATTRIBUTES = ("url.query", "http.user_agent", "user_agent.original")
_DROPPED_PREFIXES = ("http.request.header.", "http.response.header.")
_EXCEPTION_TYPE = "exception.type"


def tracing_enabled() -> bool:
    return os.environ.get("TRACING_ENABLED", "").strip().lower() == "true"


def sampling_probability() -> float:
    """The configured share of new traces to keep. Raises on a value that is not a share."""
    raw = os.environ.get("TRACING_SAMPLING_PROBABILITY", "").strip()
    if not raw:
        return DEFAULT_SAMPLING_PROBABILITY
    try:
        value = float(raw)
    except ValueError:
        value = -1.0
    if not 0.0 <= value <= 1.0:
        raise ValueError(f"TRACING_SAMPLING_PROBABILITY must be between 0.0 and 1.0, got {raw!r}")
    return value


def scrubbed(span: ReadableSpan) -> ReadableSpan:
    """
    The span as it may leave the service: a URL without its query string, no user agent and no
    captured header, an event as its name (an exception: its type, without message or stack
    trace), a status as its code without the description (which is the same message). The full exception is in the log, on a line with the span's ids.
    """
    from opentelemetry.sdk.trace import Event, ReadableSpan
    from opentelemetry.trace import Status

    attributes: dict[str, Any] = dict(span.attributes or {})
    for key in _URL_ATTRIBUTES:
        if isinstance(attributes.get(key), str):
            attributes[key] = attributes[key].split("?", 1)[0]
    for key in [k for k in attributes if k in _DROPPED_ATTRIBUTES or k.startswith(_DROPPED_PREFIXES)]:
        del attributes[key]
    events = [
        Event(
            event.name,
            {_EXCEPTION_TYPE: event.attributes[_EXCEPTION_TYPE]}
            if event.attributes and _EXCEPTION_TYPE in event.attributes
            else None,
            event.timestamp,
        )
        for event in span.events
    ]
    return ReadableSpan(
        name=span.name,
        context=span.context,
        parent=span.parent,
        resource=span.resource,
        attributes=attributes,
        events=events,
        links=span.links,
        kind=span.kind,
        status=Status(span.status.status_code),
        start_time=span.start_time,
        end_time=span.end_time,
        instrumentation_scope=span.instrumentation_scope,
    )


def scrubbing(exporter: SpanExporter) -> SpanExporter:
    """`exporter` behind `scrubbed`: nothing reaches it that `scrubbed` would have removed."""
    from opentelemetry.sdk.trace.export import SpanExporter

    class ScrubbedSpanExporter(SpanExporter):
        def export(self, spans: Sequence[ReadableSpan]) -> SpanExportResult:
            return exporter.export([scrubbed(span) for span in spans])

        def shutdown(self) -> None:
            exporter.shutdown()

        def force_flush(self, timeout_millis: int = 30000) -> bool:
            return exporter.force_flush(timeout_millis)

    return ScrubbedSpanExporter()


def configure_tracing(app: Any, *, service: str, exporter: SpanExporter | None = None) -> bool:
    """
    Trace the requests `app` (a FastAPI application) serves and the httpx and httpx2 calls the
    process makes. Call once, at import or start-up, before the first request. Returns whether tracing
    was switched on. `exporter` replaces the OTLP exporter (tests); it is scrubbed all the same.
    """
    if not tracing_enabled():
        return False

    from opentelemetry import trace
    from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor
    from opentelemetry.instrumentation.httpx import HTTPXClientInstrumentor
    from opentelemetry.sdk.resources import Resource
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor

    probability = sampling_probability()
    if exporter is None:
        from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter

        endpoint = os.environ.get("OTLP_TRACES_ENDPOINT", "").strip() or DEFAULT_ENDPOINT
        exporter = OTLPSpanExporter(endpoint=endpoint, timeout=5)

    provider = TracerProvider(
        resource=Resource.create({"service.name": service}),
        sampler=_requests_only(probability),
    )
    provider.add_span_processor(BatchSpanProcessor(scrubbing(exporter)))
    # Global, so that a span opened by hand anywhere in the process belongs to the same store.
    trace.set_tracer_provider(provider)

    FastAPIInstrumentor.instrument_app(
        app,
        tracer_provider=provider,
        excluded_urls=UNTRACED_URLS,
        # One span per request, not one more for every chunk of a streamed answer.
        exclude_spans=["receive", "send"],
    )
    HTTPXClientInstrumentor().instrument(tracer_provider=provider)
    # The OpenAI SDK sends through httpx2, a separate package with its own client classes.
    if importlib.util.find_spec("httpx2") is not None:
        from opentelemetry.instrumentation.httpx import HTTPX2ClientInstrumentor

        HTTPX2ClientInstrumentor().instrument(tracer_provider=provider)
    logger.info("Tracing on: service=%s sampling=%s", service, probability)
    return True


def _requests_only(probability: float) -> Any:
    """
    The sampler: a caller's decision is followed; a new trace is kept with `probability`; and a
    call the process makes on its own, outside any request (a model download at start-up, a
    client library's background flush, a poller), starts no trace. Such a call still goes out
    with a `traceparent`, marked not sampled, so the callee stores nothing for it either.
    """
    from opentelemetry import trace
    from opentelemetry.sdk.trace.sampling import Decision, ParentBased, Sampler, SamplingResult, TraceIdRatioBased

    followed = ParentBased(TraceIdRatioBased(probability))

    class RequestsOnly(Sampler):
        def should_sample(  # noqa: PLR0913 - the SDK's signature
            self, parent_context, trace_id, name, kind=None, attributes=None, links=None, trace_state=None
        ) -> SamplingResult:
            has_parent = trace.get_current_span(parent_context).get_span_context().is_valid
            if not has_parent and kind is trace.SpanKind.CLIENT:
                return SamplingResult(Decision.DROP)
            return followed.should_sample(parent_context, trace_id, name, kind, attributes, links, trace_state)

        def get_description(self) -> str:
            return f"RequestsOnly({followed.get_description()})"

    return RequestsOnly()


def thread_pool(**kwargs: Any) -> ThreadPoolExecutor:
    """
    A `ThreadPoolExecutor` (same arguments) whose functions run under the span that was current
    where they were submitted; with tracing off, a plain one. A pool starts each function with
    an empty context, so a call made from a worker thread would otherwise be outside the trace.

    Only the trace context travels: other context variables of the caller stay behind.
    """
    if not tracing_enabled():
        return ThreadPoolExecutor(**kwargs)
    from opentelemetry import context as trace_context

    class TraceCarryingExecutor(ThreadPoolExecutor):
        def submit(self, fn: Callable[..., Any], /, *args: Any, **kwargs: Any) -> Future[Any]:
            captured = trace_context.get_current()

            def under_the_callers_span() -> Any:
                token = trace_context.attach(captured)
                try:
                    return fn(*args, **kwargs)
                finally:
                    trace_context.detach(token)

            return super().submit(under_the_callers_span)

    return TraceCarryingExecutor(**kwargs)


def carry_trace_into_executor_threads() -> bool:
    """
    Make `loop.run_in_executor(None, ...)` run its function under the span that was current
    where it was called, by giving the running loop a `thread_pool()` as its default executor.
    Call from the lifespan. Does nothing, and returns False, with tracing off.
    """
    if not tracing_enabled():
        return False
    # Same size and thread names as the executor asyncio would have made.
    asyncio.get_running_loop().set_default_executor(thread_pool(thread_name_prefix="asyncio"))
    return True


def current_traceparent() -> str | None:
    """The W3C `traceparent` of the span the caller runs under; None outside a span."""
    try:
        from opentelemetry import trace
    except ImportError:
        return None
    context = trace.get_current_span().get_span_context()
    if not context.is_valid:
        return None
    return f"00-{context.trace_id:032x}-{context.span_id:016x}-{int(context.trace_flags) & 0xFF:02x}"


_TRACEPARENT = re.compile(r"^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$")


@contextmanager
def handling_event(stream: str, traceparent: str | None, *, message_id: str | None = None) -> Iterator[None]:
    """
    Run the body as the handling of one entry of `stream` that arrived with `traceparent`: a
    consumer span whose parent is the span that queued the event, so the calls made and the
    events published meanwhile belong to that trace. An entry without a usable `traceparent`
    starts a trace. With tracing off the body just runs.
    """
    if not tracing_enabled():
        yield
        return
    from opentelemetry import trace
    from opentelemetry.trace import NonRecordingSpan, SpanContext, SpanKind, TraceFlags

    parent = None
    match = _TRACEPARENT.match(traceparent or "")
    if match and int(match.group(1), 16) and int(match.group(2), 16):
        parent = trace.set_span_in_context(
            NonRecordingSpan(
                SpanContext(
                    trace_id=int(match.group(1), 16),
                    span_id=int(match.group(2), 16),
                    is_remote=True,
                    trace_flags=TraceFlags(int(match.group(3), 16)),
                )
            )
        )
    attributes = {"messaging.system": "redis", "messaging.destination.name": stream}
    if message_id:
        attributes["messaging.message.id"] = message_id
    tracer = trace.get_tracer("docintel_common.telemetry")
    # With no parent, an empty context: the entry must not join whatever span is current here.
    with tracer.start_as_current_span(
        f"{stream} process", context=parent or trace.set_span_in_context(trace.INVALID_SPAN), kind=SpanKind.CONSUMER,
        attributes=attributes,
    ):
        yield


def current_trace_ids() -> tuple[str, str] | None:
    """(trace id, span id) of the span the caller runs under, as hex; None outside a span."""
    try:
        from opentelemetry import trace
    except ImportError:
        return None
    context = trace.get_current_span().get_span_context()
    if not context.is_valid:
        return None
    return format(context.trace_id, "032x"), format(context.span_id, "016x")
