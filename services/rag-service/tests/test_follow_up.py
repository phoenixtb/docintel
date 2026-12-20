"""
Follow-up questions: the rewriting call against a stub of the model's HTTP API, and which
question each stage of the pipeline receives.
"""

import asyncio
import json
import logging
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import AsyncMock, MagicMock

import httpx
import pytest

from src.components.query_transform import FollowUpRewriter
from src.components.summarizer import AnchoredSummarizer
from src.events import SourcesEvent, TokenEvent
from tests.test_rag_service_stream import _collect, _make_service, _make_settings, _make_stream_kwargs, _patch_llm

HISTORY = [
    {"role": "user", "content": "What does the Kiromic agreement say about termination?"},
    {"role": "assistant", "content": "Either party may terminate with 30 days notice. [1]"},
]
TYPED = "What about governing law?"
REWRITTEN = "What does the Kiromic agreement say about governing law?"


class ModelStub:
    def __init__(self) -> None:
        self.reply = REWRITTEN
        self.status = 200
        self.requests: list[dict] = []
        stub = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                stub.requests.append({"path": self.path, "key": self.headers["Authorization"], **body})
                answer = json.dumps({"choices": [{"message": {"content": stub.reply}}]}).encode()
                self.send_response(stub.status)
                self.send_header("Content-Length", str(len(answer)))
                self.end_headers()
                self.wfile.write(answer)

            def log_message(self, *_: object) -> None:
                pass

        self._server = HTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self._server.server_port}/v1"
        threading.Thread(target=self._server.serve_forever, daemon=True).start()

    def close(self) -> None:
        self._server.shutdown()
        self._server.server_close()


@pytest.fixture
def model():
    stub = ModelStub()
    yield stub
    stub.close()


def _rewriter(model: ModelStub) -> FollowUpRewriter:
    return FollowUpRewriter(chat_url=model.url, api_key="a-key", timeout_s=5)


async def _rewrite(model: ModelStub, question: str = TYPED, history=HISTORY) -> str:
    return await _rewriter(model).run(question=question, history=history, model="answering-model")


# ── The call ────────────────────────────────────────────────────────────────


async def test_sends_the_conversation_and_the_message_to_the_given_model_without_thinking(model):
    assert await _rewrite(model) == REWRITTEN

    (request,) = model.requests
    assert request["path"] == "/v1/chat/completions"
    assert request["key"] == "Bearer a-key"
    assert request["model"] == "answering-model"
    assert request["think"] is False
    assert request["stream"] is False
    prompt = request["messages"][0]["content"]
    assert "Kiromic" in prompt and TYPED in prompt


async def test_keeps_only_the_first_line_and_drops_quotes(model):
    model.reply = f'"{REWRITTEN}"\n\nI replaced "what about".'
    assert await _rewrite(model) == REWRITTEN


@pytest.mark.parametrize("reply", ["", "  \n ", '""', "x" * 501])
async def test_a_reply_that_is_no_question_is_an_error(model, reply):
    model.reply = reply
    with pytest.raises(ValueError):
        await _rewrite(model)


async def test_an_error_status_is_an_error(model):
    model.status = 503
    with pytest.raises(httpx.HTTPStatusError):
        await _rewrite(model)


async def test_braces_in_the_conversation_are_text(model):
    await _rewrite(model, history=[{"role": "assistant", "content": "use {question} and {0}"}])
    assert "use {question} and {0}" in model.requests[0]["messages"][0]["content"]


async def test_a_long_earlier_answer_is_shortened(model):
    await _rewrite(model, history=[{"role": "assistant", "content": "a" * 5000}])
    assert len(model.requests[0]["messages"][0]["content"]) < 3000


async def test_the_summary_is_written_by_the_model_it_is_given(model):
    model.reply = "A summary."
    summary = await AnchoredSummarizer(model.url).compress("earlier", HISTORY, "answering-model")
    assert summary == "A summary."
    assert model.requests[0]["model"] == "answering-model"
    assert model.requests[0]["think"] is False


# ── The pipeline ────────────────────────────────────────────────────────────


def _service(rewritten=REWRITTEN, **settings):
    svc = _make_service(_make_settings(**settings))
    svc._domain_router = MagicMock()
    svc._domain_filter_builder = MagicMock()
    svc._domain_filter_builder.run.return_value = {"detected_domain": None, "domain_filter": None}
    svc._domain_router.run.return_value = {}
    svc._follow_up_rewriter.run = AsyncMock(
        **({"side_effect": rewritten} if not isinstance(rewritten, str) else {"return_value": rewritten})
    )
    return svc


async def _ask(svc, **overrides):
    kwargs = _make_stream_kwargs(svc, question=TYPED, **{"history": HISTORY, **overrides})
    with _patch_llm(svc, ["Delaware."]):
        return await _collect(svc.stream(**kwargs))


def _searched_for(svc) -> set[str]:
    return {
        svc._dense_embedder.run.call_args.kwargs["text"],
        svc._sparse_embedder.run.call_args.kwargs["text"],
        svc._domain_router.run.call_args.kwargs["text"],
        svc._reranker.run.call_args.kwargs["query"],
    }


async def test_documents_are_found_and_judged_by_the_rewritten_question():
    svc = _service()
    await _ask(svc)
    assert _searched_for(svc) == {REWRITTEN}


async def test_the_prompt_keeps_the_words_the_user_typed():
    svc = _service()
    await _ask(svc)
    assert svc._prompt_builder.run.call_args.kwargs["query"] == TYPED


async def test_the_nothing_found_text_quotes_the_words_the_user_typed(monkeypatch):
    svc = _service()
    svc._opa_validator.run.return_value = {"documents": []}
    qdrant = MagicMock()
    qdrant.count.return_value.count = 3
    monkeypatch.setattr("src.stores.create_qdrant_client", lambda _: qdrant)
    text = "".join(e.text for e in await _ask(svc) if isinstance(e, TokenEvent))
    assert TYPED in text and REWRITTEN not in text


async def test_the_model_that_answers_rewrites():
    svc = _service()
    await _ask(svc, effective_model="tenant-model")
    assert svc._follow_up_rewriter.run.call_args.kwargs["model"] == "tenant-model"


@pytest.mark.parametrize(
    ("settings", "overrides"),
    [({}, {"history": None}), ({}, {"history": []}), ({"rag_rewrite_follow_ups": "false"}, {})],
    ids=["no conversation", "new conversation", "switched off"],
)
async def test_a_question_is_searched_for_as_typed_when_there_is_nothing_to_resolve(settings, overrides):
    svc = _service(**settings)
    await _ask(svc, **overrides)
    svc._follow_up_rewriter.run.assert_not_called()
    assert _searched_for(svc) == {TYPED}


async def test_a_long_message_is_searched_for_as_typed():
    svc = _service()
    with _patch_llm(svc, ["x"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, question="word " * 101, history=HISTORY)))
    svc._follow_up_rewriter.run.assert_not_called()


async def test_a_failing_model_costs_the_context_and_not_the_answer(caplog):
    svc = _service(rewritten=RuntimeError("503 for prompt: Kiromic"))
    with caplog.at_level(logging.INFO):
        events = await _ask(svc)
    assert _searched_for(svc) == {TYPED}
    assert isinstance(events[-1], SourcesEvent)
    assert "Kiromic" not in caplog.text


async def test_the_rewritten_question_is_not_logged(caplog):
    with caplog.at_level(logging.INFO):
        await _ask(_service())
    assert "changed=True" in caplog.text
    assert "Kiromic" not in caplog.text


async def test_waits_for_a_free_model_slot_only_until_the_timeout():
    svc = _service(rag_follow_up_timeout_s="0.05")
    slots = asyncio.Semaphore(1)
    await slots.acquire()
    found = await svc._search_question(TYPED, HISTORY, "m", slots, "req")
    assert found == TYPED
    svc._follow_up_rewriter.run.assert_not_called()


async def test_a_rewriting_that_hangs_is_given_up_and_frees_its_slot():
    async def hang(**_: object) -> str:
        await asyncio.Event().wait()
        return REWRITTEN

    svc = _service(rewritten=hang, rag_follow_up_timeout_s="0.05")
    slots = asyncio.Semaphore(1)
    assert await svc._search_question(TYPED, HISTORY, "m", slots, "req") == TYPED
    assert not slots.locked()
