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
from src.components.llm_adapter import Completion
from src.components.observability import FOLLOW_UPS
from src.components.summarizer import AnchoredSummarizer
from src.events import QueryOutcome, SourcesEvent, TokenEvent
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
                usage = {"prompt_tokens": 90, "completion_tokens": 12}
                answer = json.dumps({"choices": [{"message": {"content": stub.reply}}], "usage": usage}).encode()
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
    reply = await _rewriter(model).run(question=question, history=history, model="answering-model")
    return reply.text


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


@pytest.mark.parametrize(
    "reply",
    [
        f"<think>\nIt is about Kiromic.\n</think>\n\n{REWRITTEN}",
        f"<think>\n\n</think>\n\n{REWRITTEN}",
        f"Search question: {REWRITTEN}",
        f"Question: {REWRITTEN}",
    ],
)
async def test_reasoning_and_a_label_are_not_part_of_the_question(model, reply):
    model.reply = reply
    assert await _rewrite(model) == REWRITTEN


@pytest.mark.parametrize(
    "reply",
    [
        "", "  \n ", '""', "x" * 501, "Question:", "```\nWhat does it say?\n```",
        f"Here is the search question:\n\n{REWRITTEN}", "<think>\nstill thinking",
    ],
)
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


async def test_the_last_exchange_stands_apart_from_the_earlier_ones(model):
    later = [{"role": "user", "content": "And the Borden one?"}, {"role": "assistant", "content": "60 days."}]
    await _rewrite(model, history=[*HISTORY, *later])
    prompt = model.requests[0]["messages"][0]["content"]
    earlier, rest = prompt.split("<last_exchange>")
    last, _ = rest.split("</last_exchange>")
    assert "Kiromic" in earlier and "Borden" not in earlier
    assert "And the Borden one?" in last and "60 days." in last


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
        **({"side_effect": rewritten} if not isinstance(rewritten, str) else {"return_value": Completion(rewritten, prompt_tokens=90, completion_tokens=12)})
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
    assert TYPED not in caplog.text


async def test_waits_for_a_free_model_slot_only_until_the_timeout():
    svc = _service(rag_follow_up_timeout_s="0.05")
    slots = asyncio.Semaphore(1)
    await slots.acquire()
    found = await svc._search_question(TYPED, HISTORY, "m", slots, "req", QueryOutcome())
    assert found == TYPED
    svc._follow_up_rewriter.run.assert_not_called()


async def test_a_rewriting_that_hangs_is_given_up_and_frees_its_slot():
    async def hang(**_: object) -> Completion:
        await asyncio.Event().wait()
        return Completion(REWRITTEN)

    svc = _service(rewritten=hang, rag_follow_up_timeout_s="0.05")
    slots = asyncio.Semaphore(1)
    assert await svc._search_question(TYPED, HISTORY, "m", slots, "req", QueryOutcome()) == TYPED
    assert not slots.locked()


async def test_the_tokens_of_the_rewriting_count_for_the_query():
    svc = _service()
    outcome = QueryOutcome()
    with _patch_llm(svc, ["Delaware."], usage={"prompt_tokens": 1000, "completion_tokens": 100}):
        await _collect(svc.stream(**_make_stream_kwargs(svc, question=TYPED, history=HISTORY, outcome=outcome)))
    assert outcome.tokens_used == {"prompt": 1090, "completion": 112}


@pytest.mark.parametrize(
    ("rewritten", "result"),
    [(REWRITTEN, "rewritten"), (TYPED, "unchanged"), (RuntimeError(), "failed"), (TimeoutError(), "timeout")],
)
async def test_what_became_of_a_follow_up_is_counted(rewritten, result):
    count = FOLLOW_UPS.labels(result)._value
    before = count.get()
    await _ask(_service(rewritten=rewritten))
    assert count.get() == before + 1


# ── The summary of a long conversation ──────────────────────────────────────


async def test_a_long_backlog_is_summarised_in_bounded_steps_and_in_a_model_slot(model, monkeypatch):
    stored = [{"role": ("user", "assistant")[i % 2], "content": f"m{i} " + "x" * 5000} for i in range(60)]
    state = {"session_summary": None, "summary_upto_count": 0, "total_message_count": 60}

    def update(_id, *, summary, upto_count, **_):
        state.update(session_summary=summary, summary_upto_count=upto_count)

    monkeypatch.setattr("src.db.get_conversation_summary_state", lambda *_, **__: dict(state))
    monkeypatch.setattr("src.db.get_messages_slice", lambda *_, offset, limit, **__: stored[offset : offset + limit])
    monkeypatch.setattr("src.db.update_conversation_summary", update)
    monkeypatch.setattr("src.db.add_message", lambda *_, **__: None)
    model.reply = "A summary."
    svc, slots = _service(), asyncio.Semaphore(1)

    def compress():
        return svc._maybe_compress_history("c", "t", "u", AnchoredSummarizer(model.url), "m", slots)

    await slots.acquire()
    waiting = asyncio.create_task(compress())
    await asyncio.sleep(0)
    await compress()  # the next turn ends meanwhile: nothing to do, the first one is at it
    assert model.requests == []
    slots.release()
    await waiting
    await compress()

    assert state["summary_upto_count"] == 20
    first, second = (r["messages"][0]["content"] for r in model.requests)
    assert "m9 " in first and "m10 " not in first
    assert "m10 " in second and "A summary." in second
    assert max(len(first), len(second)) < 17_000
