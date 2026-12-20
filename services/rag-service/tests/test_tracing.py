"""
src.tracing and the trace RAGService.stream keeps: what Langfuse is sent for one query.

The real Langfuse SDK runs; only its exporter is replaced by one that keeps spans in memory.
Each test uses its own public key, because the SDK keeps one client per key for the process.
"""

from __future__ import annotations

import json
import re
import uuid
from unittest.mock import patch

import pytest
from opentelemetry import baggage
from opentelemetry import context as otel_context
from opentelemetry import trace as otel_trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter
from opentelemetry.sdk.trace.sampling import ALWAYS_OFF, ALWAYS_ON

from src.events import ErrorCode, MetadataEvent, QueryOutcome, SourcesEvent
from src.tracing import LangfuseTracer, QueryTrace

from test_rag_service_stream import (
    _collect,
    _fail_retrieval,
    _make_service,
    _make_settings,
    _make_stream_kwargs,
    _patch_failing_llm,
    _patch_llm,
)

pytestmark = pytest.mark.unit


class Recorded:
    def __init__(self, tracer: LangfuseTracer, exporter: InMemorySpanExporter) -> None:
        self.tracer, self._exporter = tracer, exporter

    def spans(self) -> list:
        self.tracer.flush()
        return list(self._exporter.get_finished_spans())


@pytest.fixture
def recorded() -> Recorded:
    settings = _make_settings(
        LANGFUSE_PUBLIC_KEY=f"pk-test-{uuid.uuid4().hex}",
        LANGFUSE_SECRET_KEY="sk-test",
        LANGFUSE_HOST="http://127.0.0.1:9",  # nothing listens; the exporter is replaced
    )
    exporter = InMemorySpanExporter()
    tracer = LangfuseTracer(settings, span_exporter=exporter)
    assert tracer.enabled
    yield Recorded(tracer, exporter)
    tracer.shutdown()


def _json(span, key: str):
    return json.loads(span.attributes[key])


def test_a_trace_is_one_root_observation_with_the_question_the_answer_and_who_asked(recorded: Recorded) -> None:
    trace = recorded.tracer.start_trace(
        name="rag_query",
        request_id="5f0c1d1e-8f65-4b53-9a57-2f3a8d1f0a11",
        inputs={"question": "What is the notice period?"},
        user_id="user-7",
        session_id="conversation-3",
        tags=["alpha"],
    )
    assert recorded.spans() == [], "an observation is sent only once it has ended"
    trace.update(output={"answer": "Thirty days.", "source_count": 2})
    trace.end()
    trace.end()

    (span,) = recorded.spans()
    assert span.name == "rag_query"
    assert span.attributes["langfuse.internal.as_root"] is True
    assert format(span.context.trace_id, "032x") == trace.trace_id
    assert _json(span, "langfuse.observation.input") == {"question": "What is the notice period?"}
    assert _json(span, "langfuse.observation.output") == {"answer": "Thirty days.", "source_count": 2}
    assert span.attributes["langfuse.trace.name"] == "rag_query"
    assert span.attributes["user.id"] == "user-7"
    assert span.attributes["session.id"] == "conversation-3"
    assert list(span.attributes["langfuse.trace.tags"]) == ["alpha"]


def test_the_trace_id_is_32_hex_characters_and_a_function_of_the_request_id(recorded: Recorded) -> None:
    first = recorded.tracer.start_trace(name="rag_query", request_id="req-1")
    again = recorded.tracer.start_trace(name="rag_query", request_id="req-1")
    other = recorded.tracer.start_trace(name="rag_query", request_id="req-2")
    for t in (first, again, other):
        t.end()

    assert re.fullmatch(r"[0-9a-f]{32}", first.trace_id)
    assert first.trace_id == again.trace_id != other.trace_id


def test_an_error_is_recorded_as_a_level_and_a_code(recorded: Recorded) -> None:
    trace = recorded.tracer.start_trace(name="rag_query", request_id="req-1")
    trace.error("RETRIEVAL_FAILED")
    trace.end()

    (span,) = recorded.spans()
    assert span.attributes["langfuse.observation.level"] == "ERROR"
    assert span.attributes["langfuse.observation.status_message"] == "RETRIEVAL_FAILED"


def test_a_sampled_request_span_receives_nothing_of_the_query_trace(recorded: Recorded) -> None:
    """The request's span is recording, as with compose's sampling of every request: it gets
    no user, conversation, tenant or trace name, and its provider is handed no observation."""
    requests_exporter = InMemorySpanExporter()
    requests_provider = TracerProvider(sampler=ALWAYS_ON)
    requests_provider.add_span_processor(SimpleSpanProcessor(requests_exporter))

    with requests_provider.get_tracer("request").start_as_current_span("POST /query") as request_span:
        trace = recorded.tracer.start_trace(
            name="rag_query",
            request_id="req-1",
            inputs={"question": "secret?"},
            user_id="user-7",
            session_id="conversation-3",
            tags=["alpha"],
        )
        # The observation is not made current: a call the request makes next is not its child.
        assert otel_trace.get_current_span() is request_span
        trace.update(output={"answer": "also secret"})
        trace.end()

    (sent_to_tempo,) = requests_exporter.get_finished_spans()
    assert sent_to_tempo.name == "POST /query"
    assert dict(sent_to_tempo.attributes) == {}
    (sent_to_langfuse,) = recorded.spans()
    assert sent_to_langfuse.attributes["user.id"] == "user-7"
    assert sent_to_langfuse.context.trace_id != request_span.get_span_context().trace_id


def test_baggage_of_the_request_does_not_reach_the_query_trace(recorded: Recorded) -> None:
    token = otel_context.attach(baggage.set_baggage("langfuse_trace_metadata_planted", "by-a-caller"))
    try:
        trace = recorded.tracer.start_trace(name="rag_query", request_id="req-1", user_id="user-7")
        assert baggage.get_baggage("langfuse_trace_metadata_planted") == "by-a-caller", "the request keeps its own"
        trace.end()
    finally:
        otel_context.detach(token)

    (span,) = recorded.spans()
    assert span.attributes["user.id"] == "user-7"
    assert not [k for k, v in span.attributes.items() if "planted" in k or v == "by-a-caller"]


def test_a_request_that_is_not_sampled_is_still_recorded_in_langfuse(recorded: Recorded) -> None:
    unsampled = TracerProvider(sampler=ALWAYS_OFF)

    with unsampled.get_tracer("request").start_as_current_span("POST /query"):
        trace = recorded.tracer.start_trace(name="rag_query", request_id="req-1")
        trace.end()

    (span,) = recorded.spans()
    assert format(span.context.trace_id, "032x") == trace.trace_id


def test_the_langfuse_client_leaves_the_process_wide_tracer_provider_alone() -> None:
    before = otel_trace.get_tracer_provider()
    tracer = LangfuseTracer(
        _make_settings(
            LANGFUSE_PUBLIC_KEY=f"pk-test-{uuid.uuid4().hex}",
            LANGFUSE_SECRET_KEY="sk-test",
            LANGFUSE_HOST="http://127.0.0.1:9",
        ),
        span_exporter=InMemorySpanExporter(),
    )
    try:
        assert tracer.enabled
        assert otel_trace.get_tracer_provider() is before
        assert tracer._client._resources.tracer_provider is tracer._provider is not before
    finally:
        tracer.shutdown()


def test_without_credentials_nothing_is_traced() -> None:
    tracer = LangfuseTracer(_make_settings(LANGFUSE_PUBLIC_KEY="", LANGFUSE_SECRET_KEY=""))

    trace = tracer.start_trace(name="rag_query", request_id="req-1")
    trace.update(output={"answer": "x"})
    trace.error("X")
    trace.end()

    assert tracer.enabled is False
    assert trace.trace_id == ""


@pytest.mark.asyncio
async def test_a_trace_that_cannot_be_started_or_ended_does_not_fail_the_query(recorded: Recorded) -> None:
    svc = _make_service()
    with (
        patch.object(recorded.tracer._client, "start_observation", side_effect=RuntimeError("boom")),
        _patch_llm(svc, ["answer"]),
    ):
        outcome = QueryOutcome()
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, tracer=recorded.tracer)))
    assert isinstance(events[-1], SourcesEvent) and outcome.trace_id == ""

    class Broken:
        def update(self, **_: object) -> None:
            raise RuntimeError("boom")

        end = update

    trace = QueryTrace(Broken(), "0" * 32)
    trace.update(output={})
    trace.error("X")
    trace.end()


@pytest.mark.asyncio
async def test_a_completed_query_is_sent_with_its_answer_and_its_id_is_the_outcomes(recorded: Recorded) -> None:
    svc = _make_service()
    outcome = QueryOutcome()
    with _patch_llm(svc, ["The ", "answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, tracer=recorded.tracer)))

    (span,) = recorded.spans()
    assert outcome.trace_id == format(span.context.trace_id, "032x")
    assert _json(span, "langfuse.observation.output")["answer"] == "The answer"
    assert "langfuse.observation.level" not in span.attributes


@pytest.mark.asyncio
async def test_a_query_that_ends_in_an_error_event_is_sent_with_the_code(recorded: Recorded) -> None:
    svc = _make_service()
    _fail_retrieval(svc)
    with _patch_failing_llm():
        await _collect(svc.stream(**_make_stream_kwargs(svc, tracer=recorded.tracer)))

    (span,) = recorded.spans()
    assert span.attributes["langfuse.observation.level"] == "ERROR"
    assert span.attributes["langfuse.observation.status_message"] == ErrorCode.RETRIEVAL_FAILED.value
    assert "langfuse.observation.output" not in span.attributes


@pytest.mark.asyncio
async def test_a_query_the_client_abandons_is_still_sent(recorded: Recorded) -> None:
    svc = _make_service()
    with _patch_llm(svc, ["answer"]):
        gen = svc.stream(**_make_stream_kwargs(svc, tracer=recorded.tracer))
        assert isinstance(await gen.__anext__(), MetadataEvent)
        assert recorded.spans() == []
        await gen.aclose()

    (span,) = recorded.spans()
    assert span.end_time is not None
