"""
docintel_common.telemetry: what a traced FastAPI service sends on and stores.

One application is traced for the whole module (the SDK allows one provider per process); its
spans are read from memory through the same scrubber and batch processor the OTLP exporter sits
behind. The callee is a real HTTP server on localhost: the httpx instrumentation works on the
network transport.
"""

from __future__ import annotations

import asyncio
import json
import logging
import threading
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer

import httpx
import httpx2
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from opentelemetry import trace
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter
from opentelemetry.trace import SpanKind, StatusCode

from docintel_common import telemetry
from docintel_common.messaging import envelope_fields
from docintel_common.tracing import EcsJsonFormatter

CALLER_TRACE = "0af7651916cd43dd8448eb211c80319c"
CALLER_SPAN = "b7ad6b7169203331"
TRACEPARENT = f"00-{CALLER_TRACE}-{CALLER_SPAN}-01"


class Callee:
    """A backend the traced service calls; remembers the `traceparent` of each request."""

    def __init__(self) -> None:
        received = self.received = []

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802 - http.server's name
                received.append(self.headers.get("traceparent"))
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"{}")

            def log_message(self, *args: object) -> None:
                pass

        self._server = HTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self._server.server_port}"
        threading.Thread(target=self._server.serve_forever, daemon=True).start()

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()


class Traced:
    def __init__(self, client: TestClient, exporter: InMemorySpanExporter, callee: Callee, lines: list[dict]) -> None:
        self.client, self.callee, self.lines, self._exporter = client, callee, lines, exporter

    def spans(self) -> list:
        trace.get_tracer_provider().force_flush()
        return list(self._exporter.get_finished_spans())

    def reset(self) -> None:
        trace.get_tracer_provider().force_flush()
        self._exporter.clear()
        self.callee.received.clear()
        self.lines.clear()


@pytest.fixture(scope="module")
def traced_module() -> Traced:
    callee = Callee()
    lines: list[dict] = []
    formatter = EcsJsonFormatter("traced-service")
    log = logging.getLogger("test.telemetry")

    def write(message: str, **extra: object) -> None:
        record = log.makeRecord(log.name, logging.INFO, __file__, 0, message, (), None, extra=extra or None)
        lines.append(json.loads(formatter.format(record)))

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        assert telemetry.carry_trace_into_executor_threads() is True
        yield

    app = FastAPI(lifespan=lifespan)

    @app.get("/threaded/{document_id}")
    async def threaded(document_id: str) -> dict:
        # As rag-service runs a pipeline step: a blocking call on the loop's default executor.
        await asyncio.get_running_loop().run_in_executor(None, httpx.get, f"{callee.url}/vectors/{document_id}")
        return {}

    @app.get("/documents/{document_id}")
    async def document(document_id: str, q: str = "") -> dict:
        write("handling")
        write("from a stream entry", traceId="f" * 32)
        async with httpx.AsyncClient() as client:
            await client.get(f"{callee.url}/vectors/{document_id}?q=salary-of-jane")
        if q == "boom":
            raise ValueError(f"cannot search for {q}")
        return {}

    @app.get("/sdk/{document_id}")
    async def sdk(document_id: str) -> dict:
        # As the OpenAI SDK calls a model server: through httpx2, not httpx.
        async with httpx2.AsyncClient() as client:
            await client.get(f"{callee.url}/embeddings/{document_id}?q=salary-of-jane")
        return {}

    @app.get("/sdk-threaded/{document_id}")
    async def sdk_threaded(document_id: str) -> dict:
        # As rag-service embeds a question: the SDK's blocking client on an executor thread.
        await asyncio.get_running_loop().run_in_executor(None, httpx2.get, f"{callee.url}/embeddings/{document_id}")
        return {}

    @app.post("/uploads")
    async def upload() -> dict:
        return {"traceparent": envelope_fields(datetime.now(timezone.utc))["traceparent"]}

    @app.get("/health")
    async def health() -> dict:
        return {}

    patch = pytest.MonkeyPatch()
    patch.setenv("TRACING_ENABLED", "true")
    patch.setenv("TRACING_SAMPLING_PROBABILITY", "1.0")
    exporter = InMemorySpanExporter()
    assert telemetry.configure_tracing(app, service="traced-service", exporter=exporter) is True

    with TestClient(app, raise_server_exceptions=False) as client:  # runs the lifespan
        patch.undo()
        traced = Traced(client, exporter, callee, lines)
        traced.write = write  # type: ignore[attr-defined]
        yield traced
    callee.stop()


@pytest.fixture
def traced(traced_module: Traced) -> Traced:
    traced_module.reset()
    return traced_module


def _hex(trace_id: int) -> str:
    return format(trace_id, "032x")


def test_a_request_continues_the_callers_trace_and_its_outbound_call_carries_it_on(traced: Traced) -> None:
    traced.client.get("/documents/7", headers={"traceparent": TRACEPARENT})

    server, client = (next(s for s in traced.spans() if s.kind is kind) for kind in (SpanKind.SERVER, SpanKind.CLIENT))
    assert _hex(server.context.trace_id) == CALLER_TRACE
    assert format(server.parent.span_id, "016x") == CALLER_SPAN
    assert server.resource.attributes["service.name"] == "traced-service"
    assert server.name == "GET /documents/{document_id}"

    version, trace_id, span_id, flags = traced.callee.received[0].split("-")
    assert (version, trace_id, flags) == ("00", CALLER_TRACE, "01")
    assert span_id == format(client.context.span_id, "016x")
    assert client.parent.span_id == server.context.span_id


def test_a_call_made_through_httpx2_carries_the_trace_on_and_its_span_holds_no_query_string(traced: Traced) -> None:
    traced.client.get("/sdk/7", headers={"traceparent": TRACEPARENT})

    server, client = (next(s for s in traced.spans() if s.kind is kind) for kind in (SpanKind.SERVER, SpanKind.CLIENT))
    version, trace_id, span_id, flags = traced.callee.received[0].split("-")
    assert (version, trace_id, flags) == ("00", CALLER_TRACE, "01")
    assert span_id == format(client.context.span_id, "016x")
    assert client.parent.span_id == server.context.span_id
    assert "salary-of-jane" not in json.dumps(dict(client.attributes), default=str)


def test_a_blocking_httpx2_call_from_an_executor_thread_belongs_to_the_requests_trace(traced: Traced) -> None:
    traced.client.get("/sdk-threaded/7", headers={"traceparent": TRACEPARENT})

    server, client = (next(s for s in traced.spans() if s.kind is kind) for kind in (SpanKind.SERVER, SpanKind.CLIENT))
    assert traced.callee.received[0].split("-")[1] == CALLER_TRACE
    assert client.parent.span_id == server.context.span_id


def test_a_request_without_a_trace_starts_one(traced: Traced) -> None:
    traced.client.get("/documents/7")

    server = next(s for s in traced.spans() if s.kind is SpanKind.SERVER)
    assert server.parent is None
    assert traced.callee.received[0].split("-")[1] == _hex(server.context.trace_id)


def test_a_call_made_from_an_executor_thread_belongs_to_the_requests_trace(traced: Traced) -> None:
    traced.client.get("/threaded/7", headers={"traceparent": TRACEPARENT})

    server, client = (next(s for s in traced.spans() if s.kind is kind) for kind in (SpanKind.SERVER, SpanKind.CLIENT))
    assert traced.callee.received[0].split("-")[1] == CALLER_TRACE
    assert client.parent.span_id == server.context.span_id


def test_a_call_made_outside_any_request_starts_no_trace_and_tells_the_callee_so(traced: Traced) -> None:
    httpx.get(f"{traced.callee.url}/models")

    assert traced.spans() == []
    # The last field is the trace flags; bit 0 is "sampled" (bit 1, "random trace id", may be set).
    assert int(traced.callee.received[0].rsplit("-", 1)[1], 16) & 1 == 0, traced.callee.received


def test_a_caller_that_did_not_sample_its_trace_is_followed(traced: Traced) -> None:
    traced.client.get("/documents/7", headers={"traceparent": f"00-{CALLER_TRACE}-{CALLER_SPAN}-00"})

    assert traced.spans() == []
    assert traced.callee.received[0].split("-")[1::2] == [CALLER_TRACE, "00"]


def test_one_span_per_request_and_none_for_a_probe(traced: Traced) -> None:
    traced.client.get("/health")
    traced.client.get("/documents/7")

    assert sorted(s.kind.name for s in traced.spans()) == ["CLIENT", "SERVER"]


def test_no_span_holds_a_query_string(traced: Traced) -> None:
    traced.client.get("/documents/7?q=salary-of-jane")

    spans = traced.spans()
    assert len(spans) == 2
    for span in spans:
        for key, value in span.attributes.items():
            assert "salary" not in str(value) and "?" not in str(value), (span.name, key, value)
    client = next(s for s in spans if s.kind is SpanKind.CLIENT)
    assert client.attributes["http.url"] == f"{traced.callee.url}/vectors/7"


def test_no_span_holds_the_callers_user_agent_or_a_captured_header(traced: Traced) -> None:
    from opentelemetry.sdk.trace import ReadableSpan

    traced.client.get("/documents/7", headers={"User-Agent": "Browser/1 (someone's laptop)"})
    for span in traced.spans():
        assert not [k for k, v in span.attributes.items() if "laptop" in str(v)], span.attributes

    captured = ReadableSpan(
        name="GET",
        attributes={"http.request.header.authorization": ("Bearer x",), "http.response.header.set_cookie": ("s=1",), "http.method": "GET"},
    )
    assert dict(telemetry.scrubbed(captured).attributes) == {"http.method": "GET"}


def test_a_failed_request_is_stored_with_the_exceptions_type_and_without_its_message(traced: Traced) -> None:
    assert traced.client.get("/documents/7?q=boom").status_code == 500

    server = next(s for s in traced.spans() if s.kind is SpanKind.SERVER)
    assert server.status.status_code is StatusCode.ERROR
    assert server.status.description is None
    assert [(e.name, dict(e.attributes)) for e in server.events] == [("exception", {"exception.type": "ValueError"})]


def test_a_log_line_written_while_a_request_is_handled_carries_its_trace_and_span_ids(traced: Traced) -> None:
    traced.client.get("/documents/7", headers={"traceparent": TRACEPARENT})

    server = next(s for s in traced.spans() if s.kind is SpanKind.SERVER)
    line = next(line for line in traced.lines if line["message"] == "handling")
    assert line["traceId"] == CALLER_TRACE
    assert line["spanId"] == format(server.context.span_id, "016x")


def test_a_trace_id_given_with_the_line_wins_and_the_requests_span_id_is_left_out(traced: Traced) -> None:
    traced.client.get("/documents/7", headers={"traceparent": TRACEPARENT})

    line = next(line for line in traced.lines if line["message"] == "from a stream entry")
    assert line["traceId"] == "f" * 32
    assert "spanId" not in line


def test_a_line_written_outside_a_request_has_no_trace_id(traced: Traced) -> None:
    traced.write("starting")  # type: ignore[attr-defined]

    assert "traceId" not in traced.lines[0] and "spanId" not in traced.lines[0]


ENTRY = f"00-{CALLER_TRACE}-{CALLER_SPAN}-01"
OTHER = "00-11111111111111111111111111111111-2222222222222222-01"


def _now() -> datetime:
    return datetime.now(timezone.utc)


def test_an_event_published_while_a_request_is_served_carries_the_requests_trace(traced: Traced) -> None:
    published = traced.client.post("/uploads", headers={"traceparent": TRACEPARENT}).json()["traceparent"]

    server = next(s for s in traced.spans() if s.kind is SpanKind.SERVER)
    assert published == f"00-{CALLER_TRACE}-{server.context.span_id:016x}-01"


def test_handling_an_entry_is_a_span_whose_parent_queued_the_event(traced: Traced, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("TRACING_ENABLED", "true")
    with telemetry.handling_event("documents.ready", ENTRY, message_id="1-0"):
        httpx.get(f"{traced.callee.url}/vectors/7")
        answer = envelope_fields(_now(), traceparent=ENTRY)["traceparent"]
        about_another = envelope_fields(_now(), traceparent=OTHER)["traceparent"]

    consumer, client = (next(s for s in traced.spans() if s.kind is kind) for kind in (SpanKind.CONSUMER, SpanKind.CLIENT))
    assert consumer.name == "documents.ready process"
    assert (format(consumer.context.trace_id, "032x"), format(consumer.parent.span_id, "016x")) == (CALLER_TRACE, CALLER_SPAN)
    assert dict(consumer.attributes) == {
        "messaging.system": "redis", "messaging.destination.name": "documents.ready", "messaging.message.id": "1-0",
    }
    # The call made and the event published while handling are children of the handling.
    assert client.parent.span_id == consumer.context.span_id
    assert traced.callee.received[0].split("-")[1] == CALLER_TRACE
    assert answer == f"00-{CALLER_TRACE}-{consumer.context.span_id:016x}-01"
    # An event the caller ties to another trace keeps that trace.
    assert about_another == OTHER
    assert telemetry.current_traceparent() is None


@pytest.mark.parametrize("traceparent", [None, "junk", "00-" + "0" * 32 + "-b7ad6b7169203331-01"])
def test_an_entry_without_a_usable_traceparent_starts_a_trace(
    traced: Traced, monkeypatch: pytest.MonkeyPatch, traceparent: str | None
) -> None:
    monkeypatch.setenv("TRACING_ENABLED", "true")
    with telemetry.handling_event("documents.ready", traceparent):
        published = envelope_fields(_now())["traceparent"]

    consumer = traced.spans()[0]
    assert consumer.parent is None
    assert published.split("-")[1] == format(consumer.context.trace_id, "032x") != CALLER_TRACE


def test_an_entry_that_was_not_sampled_is_handled_without_a_span_and_passed_on_as_not_sampled(
    traced: Traced, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("TRACING_ENABLED", "true")
    with telemetry.handling_event("documents.ready", f"00-{CALLER_TRACE}-{CALLER_SPAN}-00"):
        published = envelope_fields(_now())["traceparent"]

    assert traced.spans() == []
    assert published.split("-")[1] == CALLER_TRACE
    assert int(published.rsplit("-", 1)[1], 16) & 1 == 0


def test_outside_any_span_an_event_keeps_the_trace_of_its_cause_or_starts_one(traced: Traced) -> None:
    assert envelope_fields(_now(), traceparent=ENTRY)["traceparent"] == ENTRY
    first, second = (envelope_fields(_now())["traceparent"] for _ in range(2))
    assert first != second and first.endswith("-01")


def test_with_tracing_off_an_entry_is_handled_without_a_span(traced: Traced, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("TRACING_ENABLED", raising=False)
    with telemetry.handling_event("documents.ready", ENTRY):
        assert telemetry.current_traceparent() is None
        assert envelope_fields(_now(), traceparent=ENTRY)["traceparent"] == ENTRY

    assert traced.spans() == []


def test_a_pool_of_its_own_carries_the_entrys_trace_and_is_a_plain_pool_with_tracing_off(
    traced: Traced, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("TRACING_ENABLED", "true")
    with telemetry.thread_pool(max_workers=1) as pool, telemetry.handling_event("documents.ready", ENTRY):
        pool.submit(httpx.get, f"{traced.callee.url}/embed").result()
    assert traced.callee.received[0].split("-")[1] == CALLER_TRACE

    monkeypatch.delenv("TRACING_ENABLED")
    with telemetry.thread_pool(max_workers=1) as pool:
        assert type(pool) is ThreadPoolExecutor


def test_the_executor_is_left_alone_with_tracing_off(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("TRACING_ENABLED", raising=False)

    async def call() -> tuple[bool, object]:
        changed = telemetry.carry_trace_into_executor_threads()
        return changed, getattr(asyncio.get_running_loop(), "_default_executor", None)

    assert asyncio.run(call()) == (False, None)


def test_tracing_is_off_unless_switched_on(monkeypatch: pytest.MonkeyPatch) -> None:
    app = FastAPI()
    for value in (None, "", "false", "1", "yes"):
        if value is None:
            monkeypatch.delenv("TRACING_ENABLED", raising=False)
        else:
            monkeypatch.setenv("TRACING_ENABLED", value)
        assert telemetry.configure_tracing(app, service="off") is False
    assert not getattr(app, "_is_instrumented_by_opentelemetry", False)


@pytest.mark.parametrize("value", ["1.5", "-0.1", "half", "nan"])
def test_a_sampling_probability_that_is_not_a_share_is_refused(monkeypatch: pytest.MonkeyPatch, value: str) -> None:
    monkeypatch.setenv("TRACING_SAMPLING_PROBABILITY", value)

    with pytest.raises(ValueError, match="TRACING_SAMPLING_PROBABILITY"):
        telemetry.sampling_probability()


def test_the_sampling_probability_defaults_to_one_in_ten(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("TRACING_SAMPLING_PROBABILITY", raising=False)
    assert telemetry.sampling_probability() == 0.1
    monkeypatch.setenv("TRACING_SAMPLING_PROBABILITY", "0")
    assert telemetry.sampling_probability() == 0.0
