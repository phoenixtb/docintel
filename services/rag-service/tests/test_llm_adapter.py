"""
Unit tests for LLM adapter (ThinkingAwareChatGenerator, extract_reasoning_content,
build_streaming_generator).

No running infrastructure: chunks are parsed by the real OpenAI SDK and go through Haystack's
own stream loop; one test streams them from a local HTTP server.
"""

import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import AsyncMock, patch

import pytest
from fastapi import FastAPI
from haystack.components.generators.chat.openai import OpenAIChatGenerator
from haystack.dataclasses import ChatMessage, StreamingChunk
from haystack.utils import Secret
from openai.types.chat import ChatCompletionChunk

from src.components.llm_adapter import (
    ThinkingAwareChatGenerator,
    build_streaming_generator,
    check_thinking_adapter,
    extract_lmforge_status,
    extract_reasoning_content,
    extract_usage,
)


def _raw_chunk(delta: dict | None = None, **top_level) -> ChatCompletionChunk:
    """A chunk as the OpenAI SDK parses it: fields outside the schema land in model_extra."""
    choices = [] if delta is None else [{"index": 0, "delta": delta}]
    return ChatCompletionChunk.model_validate(
        {
            "id": "c1",
            "object": "chat.completion.chunk",
            "created": 0,
            "model": "m",
            "choices": choices,
            **top_level,
        }
    )


def _stream(*raw_chunks: ChatCompletionChunk) -> list[StreamingChunk]:
    """What the callback receives when Haystack's own stream loop handles these chunks."""
    received: list[StreamingChunk] = []
    generator = ThinkingAwareChatGenerator(api_key=Secret.from_token("none"), model="m")
    generator._handle_stream_response(list(raw_chunks), received.append)
    return received


@pytest.mark.unit
class TestExtensionFieldsReachTheCallback:
    def test_reasoning_content_reaches_the_callback_beside_the_content(self):
        (chunk,) = _stream(_raw_chunk({"content": "hello", "reasoning_content": "I am thinking"}))
        assert chunk.content == "hello"
        assert extract_reasoning_content(chunk) == "I am thinking"

    def test_a_chunk_without_reasoning_has_none(self):
        (chunk,) = _stream(_raw_chunk({"content": "hello"}))
        assert extract_reasoning_content(chunk) is None
        assert "reasoning_content" not in chunk.meta

    @pytest.mark.parametrize("status", ["call2_prefill", "call3_future"])
    def test_an_lmforge_status_at_the_top_level_is_forwarded_as_it_is(self, status):
        (chunk,) = _stream(_raw_chunk({"content": None}, lmforge={"status": status}))
        assert extract_lmforge_status(chunk) == status

    def test_an_lmforge_status_inside_delta_is_forwarded(self):
        (chunk,) = _stream(_raw_chunk({"content": None, "lmforge": {"status": "call2_prefill"}}))
        assert extract_lmforge_status(chunk) == "call2_prefill"

    @pytest.mark.parametrize("extension", [{}, {"lmforge": {"reasoning_len": 3}}, {"lmforge": "x"}])
    def test_a_chunk_without_an_lmforge_status_has_none(self, extension):
        (chunk,) = _stream(_raw_chunk({"content": "word"}, **extension))
        assert extract_lmforge_status(chunk) is None
        assert "lmforge_status" not in chunk.meta

    def test_the_trailing_chunk_without_choices_carries_the_usage(self):
        usage = {"prompt_tokens": 5, "completion_tokens": 7, "total_tokens": 12}
        (chunk,) = _stream(_raw_chunk(usage=usage))
        assert extract_usage(chunk)["total_tokens"] == 12
        assert extract_reasoning_content(chunk) is None


class _ModelServer(BaseHTTPRequestHandler):
    events: list[dict] = []
    requests: list[dict] = []

    def do_POST(self) -> None:
        body = self.rfile.read(int(self.headers["Content-Length"]))
        type(self).requests.append(json.loads(body))
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        for event in type(self).events:
            self.wfile.write(f"data: {json.dumps(event)}\n\n".encode())
        self.wfile.write(b"data: [DONE]\n\n")

    def log_message(self, *_: object) -> None:
        pass


@pytest.mark.unit
def test_a_streamed_answer_keeps_thinking_status_and_usage_through_the_real_sdk():
    """`run()` against a local HTTP server: the request we send and every field we read back."""

    def event(**fields) -> dict:
        base = {"id": "c1", "object": "chat.completion.chunk", "created": 0, "model": "m"}
        return {**base, "choices": [], **fields}

    def delta(**fields) -> dict:
        return event(choices=[{"index": 0, "delta": fields}])

    class Server(_ModelServer):
        requests = []
        events = [
            delta(role="assistant", content=""),
            delta(reasoning_content="hmm"),
            event(choices=[{"index": 0, "delta": {}}], lmforge={"status": "call2_prefill"}),
            delta(content="Thirty "),
            delta(content="days."),
            event(usage={"prompt_tokens": 5, "completion_tokens": 7, "total_tokens": 12}),
        ]

    server = HTTPServer(("127.0.0.1", 0), Server)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    received: list[StreamingChunk] = []
    try:
        result = build_streaming_generator(
            model="m",
            chat_url=f"http://127.0.0.1:{server.server_port}/v1",
            api_key="none",
            streaming_callback=received.append,
            think=True,
            max_tokens=100,
            temperature=0.6,
            timeout=10,
            max_retries=0,
        ).run(messages=[ChatMessage.from_user("How long?")])
    finally:
        server.shutdown()
        server.server_close()

    assert [r for r in map(extract_reasoning_content, received) if r] == ["hmm"]
    assert [s for s in map(extract_lmforge_status, received) if s] == ["call2_prefill"]
    assert "".join(c.content for c in received) == "Thirty days." == result["replies"][0].text
    assert extract_usage(received[-1])["total_tokens"] == 12
    (request,) = Server.requests
    assert request["stream"] is True and request["think"] is True
    assert request["stream_options"] == {"include_usage": True}


@pytest.mark.unit
class TestBuildStreamingGenerator:
    """Tests for build_streaming_generator factory."""

    def test_max_tokens_always_present(self):
        """max_tokens is always set in generation_kwargs — never omitted."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
        )
        assert gen.generation_kwargs["max_tokens"] == 1024

    def test_max_tokens_thinking_budget(self):
        """Thinking mode uses llm_thinking_max_tokens, not None."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=True,
            max_tokens=8192,
            temperature=0.6,
            top_p=0.95,
        )
        assert gen.generation_kwargs["max_tokens"] == 8192

    def test_top_p_present_when_set(self):
        """top_p is included in generation_kwargs when provided."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=True,
            max_tokens=8192,
            temperature=0.6,
            top_p=0.95,
        )
        assert gen.generation_kwargs["top_p"] == pytest.approx(0.95)

    def test_top_p_absent_when_none(self):
        """top_p=None means the field is omitted (engine uses its default)."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
            top_p=None,
        )
        assert "top_p" not in gen.generation_kwargs

    def test_thinking_temperature_higher_than_standard(self):
        """Callers pass a higher temperature for thinking mode — adapter must preserve it."""
        from src.components.llm_adapter import build_streaming_generator

        gen_thinking = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=True,
            max_tokens=4000,
            temperature=0.7,
            top_p=0.8,
        )
        gen_standard = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=False,
            max_tokens=1024,
            temperature=0.2,
        )
        assert gen_thinking.generation_kwargs["temperature"] > gen_standard.generation_kwargs["temperature"]

    def test_frequency_penalty_absent_when_zero(self):
        """frequency_penalty=0.0 is not sent (avoids rejecting engines that don't understand it)."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
            frequency_penalty=0.0,
        )
        assert "frequency_penalty" not in gen.generation_kwargs

    def test_frequency_penalty_present_when_nonzero(self):
        """frequency_penalty=0.3 is included in generation_kwargs."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
            frequency_penalty=0.3,
        )
        assert gen.generation_kwargs["frequency_penalty"] == pytest.approx(0.3)

    def test_think_true_added_to_extra_body(self):
        """think=True is placed in extra_body; num_ctx is intentionally NOT sent."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=True,
            max_tokens=2000,
            temperature=0.5,
        )
        extra = gen.generation_kwargs.get("extra_body", {})
        assert extra.get("think") is True
        assert "num_ctx" not in extra

    def test_think_none_no_extra_body(self):
        """think=None produces no extra_body (non-thinking engines)."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="some-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
        )
        assert "extra_body" not in gen.generation_kwargs

    def test_returns_thinking_aware_generator_instance(self):
        """build_streaming_generator returns a ThinkingAwareChatGenerator."""
        from src.components.llm_adapter import build_streaming_generator, ThinkingAwareChatGenerator

        gen = build_streaming_generator(
            model="test",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
        )
        assert isinstance(gen, ThinkingAwareChatGenerator)

    def test_stream_options_include_usage_always_sent(self):
        """A5: stream_options.include_usage is always requested so token usage
        is available for CostTracker — OpenAI-standard, silently ignored by
        engines that don't support it."""
        from src.components.llm_adapter import build_streaming_generator

        gen = build_streaming_generator(
            model="test",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=None,
            max_tokens=1024,
            temperature=0.1,
        )
        assert gen.generation_kwargs["stream_options"] == {"include_usage": True}


@pytest.mark.unit
class TestExtractUsage:
    """Tests for extract_usage (A5 — token usage extraction for CostTracker)."""

    def test_returns_none_when_absent(self):
        from src.components.llm_adapter import extract_usage
        from haystack.dataclasses import StreamingChunk

        chunk = StreamingChunk(content="hello")
        assert extract_usage(chunk) is None

    def test_returns_usage_dict_when_present(self):
        """Haystack's own chunk conversion writes
        chunk.meta['usage'] from the raw OpenAI usage object on the trailing
        chunk — extract_usage just reads it back out."""
        from src.components.llm_adapter import extract_usage
        from haystack.dataclasses import StreamingChunk

        chunk = StreamingChunk(content="")
        chunk.meta["usage"] = {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120}
        usage = extract_usage(chunk)
        assert usage == {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120}


@pytest.mark.unit
class TestBuildStreamingGeneratorNewParams:
    """Tests for the new sampling contract parameters (engine-agnostic routing rules).

    These tests are independent of any specific model or backend engine.
    They verify WHERE each parameter ends up (extra_body vs generation_kwargs)
    and WHEN it is omitted, using arbitrary test values.
    """

    def _gen(self, **kwargs):
        from src.components.llm_adapter import build_streaming_generator
        defaults = dict(
            model="test-model",
            chat_url="http://localhost:11434/v1",
            api_key="none",
            streaming_callback=lambda c: None,
            think=True,
            max_tokens=2000,
            temperature=0.5,
        )
        defaults.update(kwargs)
        return build_streaming_generator(**defaults)

    # ── thinking_budget ────────────────────────────────────────────────────

    def test_thinking_budget_in_extra_body_when_think_true(self):
        gen = self._gen(think=True, thinking_budget=2048)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert extra.get("thinking_budget") == 2048

    def test_thinking_budget_absent_when_think_false(self):
        gen = self._gen(think=False, thinking_budget=2048)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "thinking_budget" not in extra

    def test_thinking_budget_absent_when_think_none(self):
        gen = self._gen(think=None, thinking_budget=2048)
        assert "extra_body" not in gen.generation_kwargs

    def test_thinking_budget_absent_when_none(self):
        gen = self._gen(think=True, thinking_budget=None)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "thinking_budget" not in extra

    # ── stream_reasoning_deltas ───────────────────────────────────────────

    def test_stream_reasoning_deltas_in_extra_body_when_think_true(self):
        gen = self._gen(think=True, stream_reasoning_deltas=True)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert extra.get("stream_reasoning_deltas") is True

    def test_stream_reasoning_deltas_false_also_sent_when_think_true(self):
        gen = self._gen(think=True, stream_reasoning_deltas=False)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert extra.get("stream_reasoning_deltas") is False

    def test_stream_reasoning_deltas_absent_when_think_false(self):
        gen = self._gen(think=False, stream_reasoning_deltas=True)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "stream_reasoning_deltas" not in extra

    def test_stream_reasoning_deltas_absent_when_think_none(self):
        gen = self._gen(think=None, stream_reasoning_deltas=True)
        assert "extra_body" not in gen.generation_kwargs

    def test_stream_reasoning_deltas_absent_when_param_none(self):
        gen = self._gen(think=True, stream_reasoning_deltas=None)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "stream_reasoning_deltas" not in extra

    # ── repetition_penalty ────────────────────────────────────────────────

    def test_repetition_penalty_in_extra_body(self):
        gen = self._gen(repetition_penalty=1.1)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert extra.get("repetition_penalty") == pytest.approx(1.1)

    def test_repetition_penalty_absent_when_none(self):
        """NULL → adapter omits field → oMLX derives from frequency+presence."""
        gen = self._gen(repetition_penalty=None)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "repetition_penalty" not in extra

    # ── top_k / min_p ─────────────────────────────────────────────────────

    def test_top_k_in_extra_body(self):
        gen = self._gen(top_k=20)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert extra.get("top_k") == 20

    def test_top_k_absent_when_none(self):
        gen = self._gen(top_k=None)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "top_k" not in extra

    def test_min_p_zero_in_extra_body(self):
        """min_p=0.0 is an explicit value (not absent) and must be sent.
        0.0 is falsy in Python — the adapter must check `is not None`, not truthiness."""
        gen = self._gen(min_p=0.0)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "min_p" in extra
        assert extra["min_p"] == pytest.approx(0.0)

    def test_min_p_absent_when_none(self):
        gen = self._gen(min_p=None)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "min_p" not in extra

    # ── presence_penalty ──────────────────────────────────────────────────

    def test_presence_penalty_in_generation_kwargs(self):
        """presence_penalty is OpenAI-standard → generation_kwargs, not extra_body."""
        gen = self._gen(presence_penalty=0.3)
        assert gen.generation_kwargs.get("presence_penalty") == pytest.approx(0.3)
        extra = gen.generation_kwargs.get("extra_body", {})
        assert "presence_penalty" not in extra

    def test_presence_penalty_absent_when_none(self):
        gen = self._gen(presence_penalty=None)
        assert "presence_penalty" not in gen.generation_kwargs

    def test_presence_penalty_absent_when_zero(self):
        """0.0 is falsy — not sent to avoid polluting engines that reject unknown kwargs."""
        gen = self._gen(presence_penalty=0.0)
        assert "presence_penalty" not in gen.generation_kwargs

    # ── combined routing contract ─────────────────────────────────────────

    def test_all_params_route_to_correct_destination(self):
        """All new sampling params route to the correct destination.
        Uses arbitrary test values — no model or engine assumptions."""
        gen = self._gen(
            think=True,
            top_p=0.7,
            frequency_penalty=0.0,     # zero → omitted from generation_kwargs
            presence_penalty=0.2,      # non-zero → generation_kwargs
            repetition_penalty=1.05,   # → extra_body
            top_k=10,                  # → extra_body
            min_p=0.0,                 # explicit zero → extra_body (not omitted)
            thinking_budget=512,       # → extra_body only when think=True
        )
        kw = gen.generation_kwargs
        extra = kw.get("extra_body", {})

        # extra_body: engine-extension params
        assert extra.get("think") is True
        assert extra.get("thinking_budget") == 512
        assert extra.get("top_k") == 10
        assert "min_p" in extra and extra["min_p"] == pytest.approx(0.0)
        assert extra.get("repetition_penalty") == pytest.approx(1.05)

        # generation_kwargs: OpenAI-standard params
        assert kw.get("top_p") == pytest.approx(0.7)
        assert kw.get("presence_penalty") == pytest.approx(0.2)

        # frequency_penalty=0.0 must be omitted (falsy → not sent)
        assert "frequency_penalty" not in kw


@pytest.mark.unit
class TestCheckThinkingAdapter:
    def test_passes_with_the_installed_haystack(self):
        check_thinking_adapter()

    def test_raises_when_haystack_no_longer_calls_the_overridden_method(self):
        def without_the_hook(self, chat_completion, callback):
            for _ in chat_completion:
                callback(StreamingChunk(content=""))

        with (
            patch.object(OpenAIChatGenerator, "_handle_stream_response", without_the_hook),
            pytest.raises(RuntimeError, match="thinking tokens would be dropped"),
        ):
            check_thinking_adapter()

    @pytest.mark.asyncio
    async def test_the_service_does_not_start_when_the_check_fails(self):
        from src.api import main

        with (
            patch.object(main, "Settings"),
            patch.object(main, "load_identity_public_keys"),
            patch.object(main, "load_service_public_keys"),
            patch.object(main, "carry_trace_into_executor_threads"),
            patch.object(main, "LangfuseTracer"),
            patch.object(main, "_probe_llm_engine", AsyncMock()),
            patch.object(main, "_prewarm_chat_model", AsyncMock()),
            patch.object(main, "_ensure_qdrant_ready", side_effect=AssertionError("started")),
            patch.object(main, "check_thinking_adapter", side_effect=RuntimeError("dropped")),
            pytest.raises(RuntimeError, match="dropped"),
        ):
            async with main.lifespan(FastAPI()):
                pass
