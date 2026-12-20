"""
tests/test_rag_service_stream.py — unit tests for RAGService.stream() / query().

All external dependencies (embedders, retriever, OPA, reranker, prompt builder,
LLM, cache, DB) are mocked so tests run offline without any running services.
"""

import asyncio
from typing import AsyncIterator
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from pydantic import BaseModel, ValidationError

from src.events import (
    ErrorCode,
    ErrorEvent,
    PipelineError,
    QueryOutcome,
    MetadataEvent,
    QueuedEvent,
    RoutingEvent,
    SourcesEvent,
    ThinkingTokenEvent,
    TokenEvent,
)
from src.pipelines.query import RAGService
from src.config import Settings
from src.tracing import QueryTrace


# ---------------------------------------------------------------------------
# Shared helpers
# ---------------------------------------------------------------------------

def _make_doc(content: str = "Test chunk", score: float = 0.8) -> MagicMock:
    doc = MagicMock()
    doc.id = "chunk-001"
    doc.content = content
    doc.score = score
    doc.meta = {
        "document_id": "doc-001",
        "filename": "test.pdf",
        "chunk_index": 0,
        "document_type": "contracts",
    }
    return doc


def _make_settings(**overrides) -> Settings:
    defaults = {
        "QDRANT_URL": "http://localhost:6333",
        "LLM_CHAT_URL": "http://localhost:11434/v1",
        "LLM_EMBED_URL": "http://localhost:11430/v1",
        "LLM_API_KEY": "none",
        "LLM_MODEL": "test-model",
        "LLM_EMBED_MODEL": "test-embed",
        "RAG_CACHE_REPLAY_CHUNK_CHARS": "24",
        "RAG_CACHE_REPLAY_CHUNK_DELAY_MS": "0",  # instant in tests
        **{k.upper(): str(v) for k, v in overrides.items()},
    }
    import os
    with patch.dict(os.environ, defaults, clear=False):
        return Settings()


def _make_service(settings: Settings | None = None) -> RAGService:
    svc = RAGService(settings or _make_settings())
    svc._ready = True

    svc._dense_embedder = MagicMock()
    svc._dense_embedder.run.return_value = {"embedding": [0.1] * 1024}

    svc._sparse_embedder = MagicMock()
    svc._sparse_embedder.run.return_value = {"sparse_embedding": None}

    svc._cache_checker = None
    svc._cache_writer = None

    svc._retriever = MagicMock()
    svc._retriever.run.return_value = {"documents": [_make_doc()]}

    svc._opa_validator = MagicMock()
    svc._opa_validator.run.return_value = {"documents": [_make_doc()]}

    svc._reranker = MagicMock()
    svc._reranker.run.return_value = {"documents": [_make_doc()]}

    svc._prompt_builder = MagicMock()
    svc._prompt_builder.run.return_value = {"messages": [{"role": "user", "content": "Q?"}]}

    return svc


def _make_stream_kwargs(svc: RAGService, **overrides) -> dict:
    from docintel_common.security import Classification, UserContext
    user_ctx = UserContext(
        user_id=overrides.get("user_id", "user-1"),
        org_id="tenant-1",
        tenant_id="tenant-1",
        role="tenant_user",
        roles=["query:execute"],
        clearance=Classification.INTERNAL,
    )
    return {
        "question": "What is the termination clause?",
        "tenant_id": "tenant-1",
        "user_context": user_ctx,
        "user_id": "user-1",
        "history": None,
        "context_state": None,
        "document_type": None,
        "top_k": 5,
        "min_score": None,
        "use_cache": False,
        "use_reranking": True,
        "effective_model": "test-model",
        "effective_thinking": False,
        "settings": svc._settings,
        "llm_semaphore": asyncio.Semaphore(3),
        "request_id": "req-001",
        **overrides,
    }


async def _collect(gen: AsyncIterator) -> list:
    return [event async for event in gen]


def _patch_llm(
    svc: RAGService,
    tokens: list[str],
    thinking: list[str] | None = None,
    usage: dict | None = None,
):
    """
    Patch build_streaming_generator so that calling llm.run() enqueues tokens
    into the queue that stream() reads.  Returns the patch context manager.

    usage: if given, emits a trailing no-content chunk carrying
    meta["usage"] — mirrors the real trailing chunk an engine sends when it
    honours stream_options.include_usage (see llm_adapter.extract_usage).
    """
    thinking = thinking or []

    def _fake_build(**kwargs):
        callback = kwargs["streaming_callback"]
        llm_mock = MagicMock()

        def _run_side_effect(messages):
            for t in thinking:
                chunk = MagicMock()
                chunk.content = None
                chunk.meta = {"reasoning_content": t}
                callback(chunk)
            for tok in tokens:
                chunk = MagicMock()
                chunk.content = tok
                chunk.meta = {}
                callback(chunk)
            if usage is not None:
                chunk = MagicMock()
                chunk.content = ""
                chunk.meta = {"usage": usage}
                callback(chunk)

        llm_mock.run.side_effect = _run_side_effect
        return llm_mock

    return patch("src.pipelines.query.build_streaming_generator", side_effect=_fake_build)


# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------

@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_emits_metadata_first():
    """First event from stream() must be MetadataEvent with cache_hit=False."""
    svc = _make_service()
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc)))
    first = events[0]
    assert isinstance(first, MetadataEvent)
    assert first.cache_hit is False
    assert first.query_id == "req-001"


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_emits_routing_event():
    """stream() must yield a RoutingEvent after MetadataEvent."""
    svc = _make_service()
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc)))
    routing_events = [e for e in events if isinstance(e, RoutingEvent)]
    assert len(routing_events) == 1


@pytest.mark.asyncio
@pytest.mark.unit
@pytest.mark.parametrize("document_type", [None, "all"])
async def test_a_question_without_a_document_type_is_searched_for_in_all_of_them(document_type):
    svc = _make_service()
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, document_type=document_type)))

    assert svc._retriever.run.call_args.kwargs["domain_filter"] is None
    assert [e for e in events if isinstance(e, RoutingEvent)] == [RoutingEvent(domain=None, explicit=False)]


@pytest.mark.asyncio
@pytest.mark.unit
async def test_a_document_type_the_caller_names_limits_the_search_to_it():
    svc = _make_service()
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, document_type="contracts")))

    assert svc._retriever.run.call_args.kwargs["domain_filter"] == {
        "key": "document_type", "match": {"value": "contracts"},
    }
    assert [e for e in events if isinstance(e, RoutingEvent)] == [RoutingEvent(domain="contracts", explicit=True)]


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_invokes_opa_validator():
    """
    OPA validator's run() must be called with documents, user_context, and
    request_id.  This is the headline regression test for the streaming security gap.
    """
    svc = _make_service()
    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc)))
    svc._opa_validator.run.assert_called_once()
    call_kwargs = svc._opa_validator.run.call_args.kwargs
    assert "documents" in call_kwargs
    assert "user_context" in call_kwargs
    assert call_kwargs.get("request_id") == "req-001"


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_skips_opa_when_retrieval_empty():
    """Empty retrieval → OPA is not called → no-docs path."""
    svc = _make_service()
    svc._retriever.run.return_value = {"documents": []}
    with _patch_llm(svc, []):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc)))
    svc._opa_validator.run.assert_not_called()
    token_events = [e for e in events if isinstance(e, TokenEvent)]
    assert token_events  # no-docs message emitted as TokenEvent


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_no_docs_yields_terminal_text_then_sources():
    """No docs after OPA → single TokenEvent (no-docs msg) then SourcesEvent(empty)."""
    svc = _make_service()
    svc._opa_validator.run.return_value = {"documents": []}
    with _patch_llm(svc, []):
        with patch("src.stores.QdrantClient", side_effect=Exception("no qdrant")):
            events = await _collect(svc.stream(**_make_stream_kwargs(svc)))
    token_events = [e for e in events if isinstance(e, TokenEvent)]
    sources_events = [e for e in events if isinstance(e, SourcesEvent)]
    assert token_events
    assert sources_events
    assert sources_events[-1].sources == []
    assert sources_events[-1].done is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_cache_hit_typewriter_chunks():
    """
    Cache hit with 100-char response and chunk_chars=24 →
    at least 4 TokenEvents, then SourcesEvent.
    """
    svc = _make_service()
    svc._cache_checker = MagicMock()
    cached_text = "A" * 100
    svc._cache_checker.run.return_value = {
        "cache_hit": True,
        "cached_response": cached_text,
        "cached_sources": [],
    }
    settings = _make_settings(rag_cache_replay_chunk_chars=24, rag_cache_replay_chunk_delay_ms=0)
    svc._settings = settings
    kwargs = _make_stream_kwargs(svc, use_cache=True, settings=settings)
    events = await _collect(svc.stream(**kwargs))

    token_events = [e for e in events if isinstance(e, TokenEvent)]
    sources_events = [e for e in events if isinstance(e, SourcesEvent)]
    # 100 chars / 24 = 4 full + 1 remainder = 5 chunks
    assert len(token_events) == 5
    assert "".join(e.text for e in token_events) == cached_text
    assert sources_events[-1].done is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_cache_hit_zero_delay_no_sleep():
    """delay_ms=0 → cache replay completes without any asyncio.sleep call."""
    svc = _make_service()
    svc._cache_checker = MagicMock()
    svc._cache_checker.run.return_value = {
        "cache_hit": True,
        "cached_response": "short",
        "cached_sources": [],
    }
    settings = _make_settings(rag_cache_replay_chunk_chars=10, rag_cache_replay_chunk_delay_ms=0)
    svc._settings = settings
    kwargs = _make_stream_kwargs(svc, use_cache=True, settings=settings)
    with patch("asyncio.sleep", new_callable=AsyncMock) as mock_sleep:
        await _collect(svc.stream(**kwargs))
    mock_sleep.assert_not_called()


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_yields_queued_event_when_semaphore_locked():
    """When all semaphore slots are occupied, a QueuedEvent is emitted."""
    svc = _make_service()
    semaphore = asyncio.Semaphore(1)
    await semaphore.acquire()  # hold the only slot

    async def _release():
        # Yield long enough for stream() to emit QueuedEvent and block on acquire
        await asyncio.sleep(0.05)
        semaphore.release()

    with _patch_llm(svc, ["answer"]):
        release_task = asyncio.create_task(_release())
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, llm_semaphore=semaphore)))
        await release_task

    queued_events = [e for e in events if isinstance(e, QueuedEvent)]
    assert len(queued_events) == 1


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_thinking_tokens_only_when_thinking_enabled():
    """ThinkingTokenEvents only appear when effective_thinking=True."""
    svc = _make_service()
    thinking_text = ["I think ", "carefully..."]
    answer_text = ["The answer."]

    def _fake_extract(chunk):
        return chunk.meta.get("reasoning_content", "")

    with _patch_llm(svc, answer_text, thinking=thinking_text):
        with patch("src.pipelines.query.extract_reasoning_content", side_effect=_fake_extract):
            # With thinking disabled
            events_no_think = await _collect(
                svc.stream(**_make_stream_kwargs(svc, effective_thinking=False))
            )
            # With thinking enabled
            events_think = await _collect(
                svc.stream(**_make_stream_kwargs(svc, effective_thinking=True))
            )

    think_events_off = [e for e in events_no_think if isinstance(e, ThinkingTokenEvent)]
    think_events_on = [e for e in events_think if isinstance(e, ThinkingTokenEvent)]
    assert think_events_off == []
    assert len(think_events_on) == len(thinking_text)


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_persists_conversation_after_completion():
    """When conversation_id is set, _persist task is created with final answer."""
    svc = _make_service()
    created_tasks = []

    original_create_task = asyncio.create_task

    def _track_task(coro, **kwargs):
        task = original_create_task(coro, **kwargs)
        created_tasks.append(task)
        return task

    with _patch_llm(svc, ["The", " answer."]):
        with patch("asyncio.create_task", side_effect=_track_task):
            events = await _collect(
                svc.stream(**_make_stream_kwargs(svc, conversation_id="conv-001"))
            )
    # At least one task was created (for persistence)
    assert created_tasks
    # SourcesEvent is still in the stream
    sources_events = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources_events


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_writes_cache_after_completion():
    """When use_cache=True and answer is non-empty, cache_writer.run is invoked."""
    svc = _make_service()
    svc._cache_writer = MagicMock()
    writer_called = []

    def _fake_writer_run(**kwargs):
        writer_called.append(kwargs)

    svc._cache_writer.run.side_effect = _fake_writer_run

    with _patch_llm(svc, ["cached answer"]):
        with patch("asyncio.create_task") as mock_create_task:
            # We need to actually run the coroutine that create_task would run
            coros = []

            def _run_coro(coro, **kwargs):
                task = asyncio.ensure_future(coro)
                coros.append(task)
                return task

            mock_create_task.side_effect = _run_coro
            events = await _collect(
                svc.stream(**_make_stream_kwargs(svc, use_cache=True))
            )
            # Allow tasks to complete
            if coros:
                await asyncio.gather(*coros, return_exceptions=True)

    assert svc._cache_writer.run.called
    # What decides who may be served the entry: the asker and the chunks of the answer.
    written = writer_called[0]
    assert written["user_context"].role == "tenant_user"
    assert [d.id for d in written["documents"]] == [
        d.id for d in svc._reranker.run.return_value["documents"]
    ]


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_handles_client_disconnect():
    """
    Closing the generator mid-stream (aclose) cancels the LLM task.
    Calling aclose() on an async generator raises GeneratorExit inside it.
    """
    svc = _make_service()

    # Use a slow "LLM" that never finishes (will be cancelled)
    def _slow_build(**kwargs):
        callback = kwargs["streaming_callback"]
        llm_mock = MagicMock()

        async def _slow_run(messages):
            await asyncio.sleep(60)

        llm_mock.run.side_effect = lambda messages: None
        return llm_mock

    with patch("src.pipelines.query.build_streaming_generator", side_effect=_slow_build):
        gen = svc.stream(**_make_stream_kwargs(svc))
        # Consume just the first event (MetadataEvent) then close
        first = await gen.__anext__()
        assert isinstance(first, MetadataEvent)
        # Closing should not raise — GeneratorExit is handled internally
        await gen.aclose()


@pytest.mark.asyncio
@pytest.mark.unit
async def test_query_drains_stream_into_dict():
    """
    RAGService.query() consuming a canonical event sequence returns the
    expected dict shape with correct field types.
    """
    svc = _make_service()
    with _patch_llm(svc, ["The ", "answer."]):
        result = await svc.query(**_make_stream_kwargs(svc))

    assert isinstance(result["answer"], str)
    assert result["answer"].strip() == "The answer."
    assert isinstance(result["thinking"], str)
    assert isinstance(result["sources"], list)
    assert isinstance(result["cache_hit"], bool)
    assert isinstance(result["latency_ms"], int)
    assert result["model_used"] == "test-model"


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_captures_token_usage_when_engine_reports_it():
    """
    A5: when the engine sends a trailing usage chunk, RAGService records
    prompt/completion tokens via CostTracker on the request's QueryOutcome
    (read by api/main.py after the stream completes).
    """
    svc = _make_service()
    outcome = QueryOutcome()
    usage = {"prompt_tokens": 120, "completion_tokens": 45, "total_tokens": 165}
    with _patch_llm(svc, ["The ", "answer."], usage=usage):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))

    assert outcome.tokens_used == {"prompt": 120, "completion": 45}
    assert isinstance(outcome.cost_usd, float)


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_zero_tokens_when_engine_omits_usage():
    """Engines that don't honour stream_options.include_usage leave usage absent
    — CostTracker must degrade to zero tokens/cost, not raise."""
    svc = _make_service()
    outcome = QueryOutcome()
    with _patch_llm(svc, ["The ", "answer."]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))

    assert outcome.tokens_used == {"prompt": 0, "completion": 0}
    assert outcome.cost_usd == 0.0


@pytest.mark.asyncio
@pytest.mark.unit
async def test_query_result_includes_tokens_used_and_cost():
    """query() dict result surfaces tokens_used/cost_usd for the /query handler."""
    svc = _make_service()
    usage = {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
    with _patch_llm(svc, ["answer"], usage=usage):
        result = await svc.query(**_make_stream_kwargs(svc))

    assert result["tokens_used"] == {"prompt": 10, "completion": 5}
    assert isinstance(result["cost_usd"], float)


# ---------------------------------------------------------------------------
# B3/B4 — retrieval mode, rerank candidate counts, reranker_degraded, trace_id
# ---------------------------------------------------------------------------

@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_emits_retrieval_mode_metadata():
    """Retriever reports retrieval_mode; stream() must surface it in a MetadataEvent."""
    svc = _make_service()
    outcome = QueryOutcome()
    svc._retriever.run.return_value = {"documents": [_make_doc()], "retrieval_mode": "hybrid"}
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))

    modes = [e.retrieval_mode for e in events if isinstance(e, MetadataEvent) and e.retrieval_mode is not None]
    assert modes == ["hybrid"]
    assert outcome.retrieval_mode == "hybrid"


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_emits_rerank_candidate_counts():
    """Reranker receives N docs and returns M — stream() must report both counts."""
    svc = _make_service()
    outcome = QueryOutcome()
    svc._retriever.run.return_value = {"documents": [_make_doc(), _make_doc(), _make_doc()]}
    svc._opa_validator.run.return_value = {"documents": [_make_doc(), _make_doc(), _make_doc()]}
    svc._reranker.run.return_value = {"documents": [_make_doc()], "reranker_degraded": False}
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))

    meta_with_counts = [
        e for e in events
        if isinstance(e, MetadataEvent) and e.rerank_candidates_in is not None
    ]
    assert len(meta_with_counts) == 1
    assert meta_with_counts[0].rerank_candidates_in == 3
    assert meta_with_counts[0].rerank_candidates_out == 1
    assert meta_with_counts[0].reranker_degraded is False
    assert outcome.rerank_candidates_in == 3
    assert outcome.rerank_candidates_out == 1
    assert outcome.reranker_degraded is False


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_reranker_failure_marks_degraded_with_counts():
    """Reranker exception → degraded=True, candidates_out falls back to candidates_in."""
    svc = _make_service()
    outcome = QueryOutcome()
    svc._retriever.run.return_value = {"documents": [_make_doc(), _make_doc()]}
    svc._opa_validator.run.return_value = {"documents": [_make_doc(), _make_doc()]}
    svc._reranker.run.side_effect = RuntimeError("reranker unreachable")
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))

    degraded_events = [
        e for e in events
        if isinstance(e, MetadataEvent) and e.reranker_degraded is True
    ]
    assert degraded_events
    assert outcome.reranker_degraded is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_no_trace_id_when_tracer_absent():
    """No tracer passed in → the outcome's trace_id is empty (no Langfuse dependency)."""
    svc = _make_service()
    outcome = QueryOutcome()
    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))
    assert outcome.trace_id == ""


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_opens_a_trace_for_the_request_stores_its_id_and_ends_it():
    """The query event stores the trace's own id, which is what a deep link to Langfuse needs."""
    svc = _make_service()
    outcome = QueryOutcome()
    mock_tracer = MagicMock()
    mock_tracer.enabled = True
    mock_trace = MagicMock()
    mock_trace.trace_id = "0af7651916cd43dd8448eb211c80319c"
    mock_tracer.start_trace.return_value = mock_trace

    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, tracer=mock_tracer)))

    mock_tracer.start_trace.assert_called_once()
    assert mock_tracer.start_trace.call_args.kwargs["request_id"] == "req-001"
    assert outcome.trace_id == "0af7651916cd43dd8448eb211c80319c"
    mock_trace.update.assert_called_once()
    mock_trace.error.assert_not_called()
    mock_trace.end.assert_called_once()


@pytest.mark.asyncio
@pytest.mark.unit
async def test_query_result_includes_retrieval_and_rerank_fields():
    """query() dict aggregates the new B3/B4 fields for the non-streaming /query path."""
    svc = _make_service()
    svc._retriever.run.return_value = {"documents": [_make_doc(), _make_doc()], "retrieval_mode": "dense"}
    svc._opa_validator.run.return_value = {"documents": [_make_doc(), _make_doc()]}
    svc._reranker.run.return_value = {"documents": [_make_doc()], "reranker_degraded": False}
    with _patch_llm(svc, ["answer"]):
        result = await svc.query(**_make_stream_kwargs(svc))

    assert result["retrieval_mode"] == "dense"
    assert result["rerank_candidates_in"] == 2
    assert result["rerank_candidates_out"] == 1
    assert result["reranker_degraded"] is False
    assert result["trace_id"] == ""


# ---------------------------------------------------------------------------
# G2 — query expansion wiring
# ---------------------------------------------------------------------------

def _make_doc_id(doc_id: str, score: float = 0.8) -> MagicMock:
    doc = _make_doc(score=score)
    doc.id = doc_id
    return doc


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_expansion_disabled_by_default_skips_expander():
    """use_query_expansion=False (default) — expander never instantiated/called,
    retriever.run is called exactly once (no union retrieval)."""
    svc = _make_service()
    svc._query_expander = MagicMock()  # present but must not be consulted
    assert svc._settings.use_query_expansion is False
    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc)))
    svc._query_expander.run.assert_not_called()
    svc._retriever.run.assert_called_once()


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_expansion_unions_candidates_before_rerank():
    """Enabled + distinct expanded query → expander called, dense embedder
    called twice (original + expanded), retriever called twice, and the
    union (deduped by id) is what reaches the reranker."""
    settings = _make_settings(use_query_expansion=True)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._query_expander = MagicMock()
    svc._query_expander.run.return_value = {
        "original_query": "remote work",
        "expanded_query": "remote work WFH telecommute",
        "search_terms": ["remote work", "WFH", "telecommute"],
    }
    original_doc = _make_doc_id("chunk-original")
    expanded_only_doc = _make_doc_id("chunk-expanded-only")
    svc._retriever.run.side_effect = [
        {"documents": [original_doc], "retrieval_mode": "hybrid"},
        {"documents": [original_doc, expanded_only_doc]},  # expanded-query retrieval
    ]
    svc._opa_validator.run.side_effect = lambda documents, **kw: {"documents": documents}
    svc._reranker.run.side_effect = lambda query, documents: {"documents": documents, "reranker_degraded": False}

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    assert svc._dense_embedder.run.call_count == 2
    assert svc._retriever.run.call_count == 2
    rerank_call_docs = svc._reranker.run.call_args.kwargs["documents"]
    assert {d.id for d in rerank_call_docs} == {"chunk-original", "chunk-expanded-only"}

    meta_events = [e for e in events if isinstance(e, MetadataEvent) and e.query_expanded is not None]
    assert meta_events and meta_events[0].query_expanded is True
    assert outcome.query_expanded is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_expansion_noop_when_rewrite_equals_original():
    """Expander returns the same text back (no useful rewrite) — no second
    embed/retrieve call, query_expanded stays False."""
    settings = _make_settings(use_query_expansion=True)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._query_expander = MagicMock()
    svc._query_expander.run.return_value = {
        "original_query": "What is the termination clause?",
        "expanded_query": "What is the termination clause?",
        "search_terms": ["What is the termination clause?"],
    }
    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    assert svc._dense_embedder.run.call_count == 1
    assert svc._retriever.run.call_count == 1
    assert outcome.query_expanded is False


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_expansion_fails_open_on_expander_exception():
    """Expander raises (e.g. LLM unreachable) — stream() falls back to the
    original query only; no crash, query_expanded=False."""
    settings = _make_settings(use_query_expansion=True)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._query_expander = MagicMock()
    svc._query_expander.run.side_effect = RuntimeError("LMForge unreachable")

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    assert svc._dense_embedder.run.call_count == 1
    assert svc._retriever.run.call_count == 1
    assert outcome.query_expanded is False
    sources_events = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources_events  # stream completed normally despite expander failure


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_expansion_fails_open_on_timeout():
    """Expander call exceeds rag_query_expansion_timeout_s — asyncio.wait_for
    raises TimeoutError, caught and treated identically to any other failure."""
    settings = _make_settings(use_query_expansion=True, rag_query_expansion_timeout_s=0.01)
    svc = _make_service(settings)
    outcome = QueryOutcome()

    def _slow_run(query):
        import time
        time.sleep(0.2)
        return {"expanded_query": query + " slow"}

    svc._query_expander = MagicMock()
    svc._query_expander.run.side_effect = _slow_run

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    assert outcome.query_expanded is False
    assert svc._retriever.run.call_count == 1
    assert any(isinstance(e, SourcesEvent) for e in events)


# ---------------------------------------------------------------------------
# G5 — conditional reranking (skip-decision logic)
# ---------------------------------------------------------------------------

@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_rerank_skip_disabled_by_default_always_reranks():
    """rag_rerank_skip_enabled=False (default) — reranker always runs, even
    when the top fused score would clear the (unused) skip threshold."""
    svc = _make_service()
    outcome = QueryOutcome()
    assert svc._settings.rag_rerank_skip_enabled is False
    svc._retriever.run.return_value = {
        "documents": [_make_doc(score=0.99)], "retrieval_mode": "hybrid",
    }
    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome)))

    svc._reranker.run.assert_called_once()
    assert outcome.rerank_skipped is False
    skipped_meta = [e for e in events if isinstance(e, MetadataEvent) and e.rerank_skipped is not None]
    assert skipped_meta and skipped_meta[0].rerank_skipped is False


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_rerank_skipped_when_fused_score_clears_gate():
    """Enabled + hybrid mode + top fused score >= threshold → reranker is
    never called; fused order/top-k is used as-is; rerank_skipped=True."""
    settings = _make_settings(rag_rerank_skip_enabled=True, rag_rerank_skip_min_score=0.8)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    docs = [_make_doc_id(f"chunk-{i}", score=0.9 - i * 0.01) for i in range(3)]
    svc._retriever.run.return_value = {"documents": docs, "retrieval_mode": "hybrid"}
    svc._opa_validator.run.side_effect = lambda documents, **kw: {"documents": documents}

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    svc._reranker.run.assert_not_called()
    assert outcome.rerank_skipped is True
    skipped_meta = [e for e in events if isinstance(e, MetadataEvent) and e.rerank_skipped is not None]
    assert skipped_meta and skipped_meta[0].rerank_skipped is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_rerank_not_skipped_below_threshold():
    """Enabled + top fused score below threshold → full rerank still runs."""
    settings = _make_settings(rag_rerank_skip_enabled=True, rag_rerank_skip_min_score=0.8)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._retriever.run.return_value = {
        "documents": [_make_doc(score=0.6)], "retrieval_mode": "hybrid",
    }
    svc._opa_validator.run.side_effect = lambda documents, **kw: {"documents": documents}

    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    svc._reranker.run.assert_called_once()
    assert outcome.rerank_skipped is False


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_rerank_never_skipped_outside_hybrid_mode():
    """Fused-score skip gate only applies to hybrid retrieval — dense-only
    scores are a different scale and must always go through full rerank,
    regardless of how high the raw score is."""
    settings = _make_settings(rag_rerank_skip_enabled=True, rag_rerank_skip_min_score=0.8)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._retriever.run.return_value = {
        "documents": [_make_doc(score=0.99)], "retrieval_mode": "dense",
    }

    with _patch_llm(svc, ["answer"]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    svc._reranker.run.assert_called_once()
    assert outcome.rerank_skipped is False


@pytest.mark.asyncio
@pytest.mark.unit
async def test_stream_rerank_skip_bypasses_tau_relevance_gate():
    """CRITICAL guard: rag_min_relevance_score (tau) is calibrated on reranker
    scores and must NEVER be evaluated against fused scores. A fused score
    that clears the (fused-scale) skip gate but sits below tau's numeric
    value must still pass through — tau is not re-applied when skipped."""
    settings = _make_settings(
        rag_rerank_skip_enabled=True,
        rag_rerank_skip_min_score=0.8,
        rag_min_relevance_score=0.95,  # deliberately higher than the fused score below
    )
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._retriever.run.return_value = {
        "documents": [_make_doc(score=0.85)], "retrieval_mode": "hybrid",
    }

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    assert outcome.rerank_skipped is True
    svc._reranker.run.assert_not_called()
    sources_events = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources_events and sources_events[0].sources  # not abstained/filtered by tau


@pytest.mark.asyncio
@pytest.mark.unit
async def test_query_result_includes_rerank_skipped_field():
    """query() dict surfaces rerank_skipped for the non-streaming /query path."""
    settings = _make_settings(rag_rerank_skip_enabled=True, rag_rerank_skip_min_score=0.8)
    svc = _make_service(settings)
    svc._retriever.run.return_value = {
        "documents": [_make_doc(score=0.9)], "retrieval_mode": "hybrid",
    }
    with _patch_llm(svc, ["answer"]):
        result = await svc.query(**_make_stream_kwargs(svc, settings=settings))

    assert result["rerank_skipped"] is True


# ── Relevance gate (tau) applies only to genuine reranker scores ──────────────
# Incident 2026-10-05: with the reranker failing, tau (calibrated on reranker
# probabilities) was applied to fused RRF scores and every answer became
# "no relevant documents".


@pytest.mark.asyncio
@pytest.mark.unit
async def test_degraded_reranker_answers_from_retrieval_order_without_tau():
    settings = _make_settings(rag_min_relevance_score=0.2)
    svc = _make_service(settings)
    fused = [_make_doc("Arca fee clause", score=0.016), _make_doc("Leave policy", score=0.015)]
    svc._opa_validator.run.return_value = {"documents": fused}
    svc._reranker.run.return_value = {
        "documents": fused, "reranker_degraded": True, "degraded_reason": "unavailable",
    }

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings)))

    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and len(sources[0].sources) == 2  # not dropped by tau
    meta = [e for e in events if isinstance(e, MetadataEvent) and e.reranker_degraded is not None]
    assert meta and meta[0].reranker_degraded is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_reranker_exception_also_answers_from_retrieval_order():
    settings = _make_settings(rag_min_relevance_score=0.2)
    svc = _make_service(settings)
    outcome = QueryOutcome()
    svc._opa_validator.run.return_value = {"documents": [_make_doc(score=0.016)]}
    svc._reranker.run.side_effect = RuntimeError("connection reset")

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, outcome=outcome, settings=settings)))

    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and sources[0].sources
    assert outcome.reranker_degraded is True


@pytest.mark.asyncio
@pytest.mark.unit
async def test_reranking_disabled_does_not_apply_tau_to_fused_scores():
    settings = _make_settings(rag_min_relevance_score=0.2)
    svc = _make_service(settings)
    svc._opa_validator.run.return_value = {"documents": [_make_doc(score=0.016)]}

    with _patch_llm(svc, ["answer"]):
        events = await _collect(
            svc.stream(**_make_stream_kwargs(svc, settings=settings, use_reranking=False))
        )

    svc._reranker.run.assert_not_called()
    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and sources[0].sources


@pytest.mark.asyncio
@pytest.mark.unit
async def test_healthy_reranker_scores_below_tau_are_filtered_to_abstention():
    settings = _make_settings(rag_min_relevance_score=0.2)
    svc = _make_service(settings)
    svc._reranker.run.return_value = {
        "documents": [_make_doc(score=0.05)], "reranker_degraded": False, "degraded_reason": None,
    }

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings)))

    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and sources[0].sources == []  # abstained: below tau on the reranker scale


@pytest.mark.asyncio
@pytest.mark.unit
async def test_healthy_reranker_scores_above_tau_are_kept():
    settings = _make_settings(rag_min_relevance_score=0.2)
    svc = _make_service(settings)
    svc._reranker.run.return_value = {
        "documents": [_make_doc(score=0.22), _make_doc(score=0.01)],
        "reranker_degraded": False, "degraded_reason": None,
    }

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings)))

    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and len(sources[0].sources) == 1


@pytest.mark.asyncio
@pytest.mark.unit
async def test_answerable_query_keeps_supporting_chunks_down_to_the_context_floor():
    """tau decides answerability on the TOP chunk; supporting clauses between the
    context floor and tau stay in the prompt (gating each chunk at tau stripped them)."""
    settings = _make_settings(rag_min_relevance_score=0.7, rag_min_context_score=0.2)
    svc = _make_service(settings)
    svc._reranker.run.return_value = {
        "documents": [
            _make_doc("fee clause", score=0.94),
            _make_doc("services", score=0.62),
            _make_doc("records", score=0.22),
            _make_doc("title page", score=0.15),
        ],
        "reranker_degraded": False, "degraded_reason": None,
    }

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings, top_k=5)))

    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and len(sources[0].sources) == 3  # 0.94, 0.62, 0.22 — not the 0.15


@pytest.mark.asyncio
@pytest.mark.unit
async def test_query_abstains_when_the_top_chunk_is_below_tau_even_above_the_floor():
    settings = _make_settings(rag_min_relevance_score=0.7, rag_min_context_score=0.2)
    svc = _make_service(settings)
    svc._reranker.run.return_value = {
        "documents": [_make_doc(score=0.6), _make_doc(score=0.5)],
        "reranker_degraded": False, "degraded_reason": None,
    }

    with _patch_llm(svc, ["answer"]):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings)))

    sources = [e for e in events if isinstance(e, SourcesEvent)]
    assert sources and sources[0].sources == []


def _answer_stream_settings_and_service():
    settings = _make_settings(rag_min_relevance_score=0.7, rag_min_context_score=0.2)
    svc = _make_service(settings)
    svc._reranker.run.return_value = {
        "documents": [_make_doc("fee clause", score=0.94)],
        "reranker_degraded": False, "degraded_reason": None,
    }
    return settings, svc


@pytest.mark.asyncio
@pytest.mark.unit
async def test_refusal_appended_to_a_streamed_answer_is_not_sent():
    """qwen3.5:2b sometimes ends a cited answer with the prompt's refusal sentence."""
    settings, svc = _answer_stream_settings_and_service()
    tokens = ["The fee is 0.20% ", "[1].", "\n\n", "I don't have that ", "information in the ",
              "available documents."]

    with _patch_llm(svc, tokens):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings)))

    streamed = "".join(e.text for e in events if isinstance(e, TokenEvent))
    assert streamed.strip() == "The fee is 0.20% [1]."


@pytest.mark.asyncio
@pytest.mark.unit
async def test_a_bare_refusal_from_the_model_is_still_sent():
    settings, svc = _answer_stream_settings_and_service()
    tokens = ["I don't have that ", "information in the ", "available documents."]

    with _patch_llm(svc, tokens):
        events = await _collect(svc.stream(**_make_stream_kwargs(svc, settings=settings)))

    streamed = "".join(e.text for e in events if isinstance(e, TokenEvent))
    assert streamed == "I don't have that information in the available documents."


# ---------------------------------------------------------------------------
# Per-request outcome — RAGService is one object shared by all requests
# ---------------------------------------------------------------------------

def _patch_llm_with_usage_per_model(usage_by_model: dict[str, dict]):
    """Like _patch_llm, but the trailing usage chunk depends on the model asked for."""

    def _fake_build(**kwargs):
        callback = kwargs["streaming_callback"]
        usage = usage_by_model[kwargs["model"]]
        llm_mock = MagicMock()

        def _run(messages):
            token = MagicMock()
            token.content = "answer"
            token.meta = {}
            callback(token)
            trailer = MagicMock()
            trailer.content = ""
            trailer.meta = {"usage": usage}
            callback(trailer)

        llm_mock.run.side_effect = _run
        return llm_mock

    return patch("src.pipelines.query.build_streaming_generator", side_effect=_fake_build)


@pytest.mark.asyncio
@pytest.mark.unit
async def test_a_request_that_overlaps_another_keeps_its_own_outcome():
    """A is paused after its first event while B runs to the end, and paused
    again on its last event (usage already recorded) while C runs to the end.
    With one shared slot B would wipe A's trace id and C would replace A's
    token counts before A's caller reads them."""
    svc = _make_service()
    svc._retriever.run.side_effect = lambda **kw: {
        "documents": [_make_doc()],
        "retrieval_mode": "hybrid" if kw["user_context"].user_id == "user-a" else "dense",
    }
    tracer = MagicMock()
    tracer.enabled = True
    tracer.start_trace.side_effect = lambda **kw: QueryTrace(trace_id=f"trace-of-{kw['request_id']}")
    usage = {
        "model-a": {"prompt_tokens": 100, "completion_tokens": 10, "total_tokens": 110},
        "model-b": {"prompt_tokens": 7, "completion_tokens": 3, "total_tokens": 10},
        "model-c": {"prompt_tokens": 900, "completion_tokens": 90, "total_tokens": 990},
    }
    outcome_a, outcome_b, outcome_c = QueryOutcome(), QueryOutcome(), QueryOutcome()

    with _patch_llm_with_usage_per_model(usage):
        stream_a = svc.stream(
            **_make_stream_kwargs(
                svc,
                user_id="user-a",
                request_id="req-a",
                effective_model="model-a",
                tracer=tracer,
                outcome=outcome_a,
            )
        )
        await stream_a.__anext__()  # A has started and is waiting to be read

        await _collect(
            svc.stream(
                **_make_stream_kwargs(
                    svc,
                    user_id="user-b",
                    request_id="req-b",
                    effective_model="model-b",
                    use_reranking=False,
                    outcome=outcome_b,
                )
            )
        )
        while not isinstance(await stream_a.__anext__(), SourcesEvent):
            pass  # A has recorded its usage; its caller has not read it yet

        await _collect(
            svc.stream(
                **_make_stream_kwargs(
                    svc,
                    user_id="user-c",
                    request_id="req-c",
                    effective_model="model-c",
                    outcome=outcome_c,
                )
            )
        )
        await _collect(stream_a)

    assert outcome_c.tokens_used == {"prompt": 900, "completion": 90}
    assert outcome_a.trace_id == "trace-of-req-a"
    assert outcome_a.tokens_used == {"prompt": 100, "completion": 10}
    assert outcome_a.retrieval_mode == "hybrid"
    assert outcome_b.trace_id == ""
    assert outcome_b.tokens_used == {"prompt": 7, "completion": 3}
    assert outcome_b.retrieval_mode == "dense"


@pytest.mark.asyncio
@pytest.mark.unit
async def test_requests_running_at_the_same_time_keep_their_own_token_counts():
    svc = _make_service()
    models = [f"model-{i}" for i in range(8)]
    usage = {
        m: {"prompt_tokens": 10 + i, "completion_tokens": i, "total_tokens": 10 + 2 * i}
        for i, m in enumerate(models)
    }
    outcomes = [QueryOutcome() for _ in models]

    with _patch_llm_with_usage_per_model(usage):
        await asyncio.gather(
            *(
                _collect(
                    svc.stream(
                        **_make_stream_kwargs(
                            svc, request_id=f"req-{i}", effective_model=m, outcome=outcomes[i]
                        )
                    )
                )
                for i, m in enumerate(models)
            )
        )

    assert [o.tokens_used for o in outcomes] == [
        {"prompt": 10 + i, "completion": i} for i in range(len(models))
    ]


@pytest.mark.asyncio
@pytest.mark.unit
async def test_cache_hit_reports_no_usage_from_an_earlier_request():
    svc = _make_service()
    with _patch_llm(
        svc, ["answer"], usage={"prompt_tokens": 50, "completion_tokens": 5, "total_tokens": 55}
    ):
        await _collect(svc.stream(**_make_stream_kwargs(svc)))

    svc._cache_checker = MagicMock()
    svc._cache_checker.run.return_value = {
        "cache_hit": True,
        "cached_response": "cached",
        "cached_sources": [],
    }
    settings = _make_settings(rag_cache_replay_chunk_delay_ms=0)
    outcome = QueryOutcome()
    await _collect(
        svc.stream(
            **_make_stream_kwargs(svc, use_cache=True, settings=settings, outcome=outcome)
        )
    )

    assert outcome.tokens_used == {"prompt": 0, "completion": 0}
    assert outcome.cost_usd == 0.0
    assert outcome.thinking_truncated is False


def test_the_service_keeps_no_per_request_attributes():
    import inspect

    from src.pipelines import query

    assert "self._last_" not in inspect.getsource(query)


# ---------------------------------------------------------------------------
# Errors — a code for the client, the cause for the log
# ---------------------------------------------------------------------------

_CAUSE = "connect to qdrant.internal:6333 failed for collection tenant_tenant-1 key=s3cr3t"


def _fail_embedding(svc: RAGService) -> None:
    svc._dense_embedder.run.side_effect = RuntimeError(_CAUSE)


def _fail_retrieval(svc: RAGService) -> None:
    svc._retriever.run.side_effect = RuntimeError(_CAUSE)


def _fail_access_check(svc: RAGService) -> None:
    svc._opa_validator.run.side_effect = RuntimeError(_CAUSE)


def _fail_prompt_build(svc: RAGService) -> None:
    svc._prompt_builder.run.side_effect = RuntimeError(_CAUSE)


def _patch_failing_llm():
    def _fake_build(**kwargs):
        llm_mock = MagicMock()
        llm_mock.run.side_effect = RuntimeError(_CAUSE)
        return llm_mock

    return patch("src.pipelines.query.build_streaming_generator", side_effect=_fake_build)


@pytest.mark.asyncio
@pytest.mark.unit
@pytest.mark.parametrize(
    ("break_stage", "code"),
    [
        (_fail_embedding, ErrorCode.EMBEDDING_FAILED),
        (_fail_retrieval, ErrorCode.RETRIEVAL_FAILED),
        (_fail_access_check, ErrorCode.ACCESS_CHECK_FAILED),
        (_fail_prompt_build, ErrorCode.PROMPT_BUILD_FAILED),
        (lambda svc: None, ErrorCode.GENERATION_FAILED),
    ],
)
async def test_a_failed_stage_ends_the_stream_with_its_code_and_no_exception_text(
    break_stage, code
):
    from src.api.main import _serialize_sse

    svc = _make_service()
    break_stage(svc)
    with _patch_failing_llm():
        events = await _collect(svc.stream(**_make_stream_kwargs(svc)))

    assert events[-1] == ErrorEvent(code=code)
    assert [e for e in events if isinstance(e, ErrorEvent)] == [events[-1]]
    wire = "".join(_serialize_sse(e) for e in events)
    for fragment in ("qdrant.internal", "tenant_tenant-1", "s3cr3t", "RuntimeError"):
        assert fragment not in wire


@pytest.mark.asyncio
@pytest.mark.unit
async def test_a_failed_stage_is_logged_with_its_cause_and_request_id(caplog):
    svc = _make_service()
    _fail_retrieval(svc)
    with caplog.at_level("ERROR", logger="src.pipelines.query"):
        await _collect(svc.stream(**_make_stream_kwargs(svc, request_id="req-log")))

    assert any("req-log" in r.getMessage() and "s3cr3t" in r.getMessage() for r in caplog.records)


@pytest.mark.asyncio
@pytest.mark.unit
async def test_a_failed_search_is_logged_with_the_reason_behind_the_store_error(caplog):
    """The store's own message is "Error during hybrid search", whatever went wrong."""
    svc = _make_service()
    error = RuntimeError("Error during hybrid search")
    error.__cause__ = ConnectionError("Server disconnected")
    svc._retriever.run.side_effect = error
    with caplog.at_level("ERROR", logger="src.pipelines.query"):
        await _collect(svc.stream(**_make_stream_kwargs(svc)))

    assert "ConnectionError: Server disconnected" in caplog.text


@pytest.mark.asyncio
@pytest.mark.unit
async def test_the_log_of_an_unreadable_search_response_does_not_quote_it(caplog):
    class Point(BaseModel):
        score: float

    svc = _make_service()
    error = RuntimeError("Error during hybrid search")
    with pytest.raises(ValidationError) as unreadable:
        Point.model_validate({"score": "the salary is 4417"})
    error.__cause__ = unreadable.value
    svc._retriever.run.side_effect = error
    with caplog.at_level("ERROR", logger="src.pipelines.query"):
        await _collect(svc.stream(**_make_stream_kwargs(svc)))

    assert "ValidationError" in caplog.text
    assert "4417" not in caplog.text


@pytest.mark.asyncio
@pytest.mark.unit
async def test_query_raises_the_pipeline_error_code_not_the_cause():
    svc = _make_service()
    _fail_retrieval(svc)

    with pytest.raises(PipelineError) as raised:
        await svc.query(**_make_stream_kwargs(svc))

    assert raised.value.code is ErrorCode.RETRIEVAL_FAILED
    assert "s3cr3t" not in str(raised.value)


# ---------------------------------------------------------------------------
# Outbound bounds — the embedder and reranker are built with the configured limits
# ---------------------------------------------------------------------------

def test_warm_up_gives_the_embedder_and_reranker_their_timeouts_and_retry_limits():
    settings = _make_settings(
        LLM_EMBED_TIMEOUT_S="4", LLM_EMBED_MAX_RETRIES="1",
        RERANKER_TIMEOUT_S="9", RERANKER_CONNECT_TIMEOUT_S="1", RERANKER_MAX_RETRIES="0",
        RERANKER_BREAKER_FAILURES="2", RERANKER_BREAKER_OPEN_S="7",
        USE_CACHE="false",
    )
    svc = RAGService(settings)
    with (
        patch("src.pipelines.query.BM25SparseTextEmbedder"),
        patch("src.pipelines.query.SecureRetriever"),
        patch("src.pipelines.query.OpaChunkValidator"),
    ):
        svc.warm_up()

    assert svc._dense_embedder.client.timeout == 4.0
    assert svc._dense_embedder.client.max_retries == 1
    assert (svc._reranker.timeout, svc._reranker.connect_timeout) == (9.0, 1.0)
    assert svc._reranker.max_retries == 0
    assert svc._reranker._breaker._failure_threshold == 2
    assert svc._reranker._breaker._open_seconds == 7.0


@pytest.mark.parametrize(
    "bad",
    [{"RERANKER_TIMEOUT_S": "0"}, {"RERANKER_BREAKER_FAILURES": "0"}, {"LLM_EMBED_MAX_RETRIES": "9"}],
)
def test_outbound_limits_that_cannot_work_stop_the_service_at_startup(bad):
    from pydantic import ValidationError

    with pytest.raises(ValidationError):
        _make_settings(**bad)


@pytest.mark.asyncio
@pytest.mark.unit
@pytest.mark.parametrize(("asked", "recorded"), [("contracts", "contracts"), ("all", None), (None, None)])
async def test_the_cache_is_read_and_written_for_the_document_type_of_the_question(asked, recorded):
    svc = _make_service()
    svc._cache_checker = MagicMock()
    svc._cache_checker.run.return_value = {"cache_hit": False}
    svc._cache_writer = MagicMock()

    with _patch_llm(svc, ["Delaware."]):
        await _collect(svc.stream(**_make_stream_kwargs(svc, use_cache=True, document_type=asked)))
        pending = asyncio.all_tasks() - {asyncio.current_task()}
        await asyncio.gather(*pending, return_exceptions=True)

    assert svc._cache_checker.run.call_args.kwargs["document_type"] == recorded
    assert svc._cache_writer.run.call_args.kwargs["document_type"] == recorded


@pytest.mark.asyncio
@pytest.mark.unit
async def test_a_turn_with_conversation_history_neither_reads_nor_writes_the_cache():
    """A follow-up is answered from the asker's earlier turns as well as from the
    chunks: cached, it would reach the next caller who asks 'repeat that'."""
    svc = _make_service()
    svc._cache_checker = MagicMock()
    svc._cache_checker.run.return_value = {
        "cache_hit": True,
        "cached_response": "someone else's follow-up answer",
        "cached_sources": [],
    }
    svc._cache_writer = MagicMock()
    history = [
        {"role": "user", "content": "Which desk holds the relocation budget?"},
        {"role": "assistant", "content": "Desk BASALTWREN."},
    ]

    with _patch_llm(svc, ["Desk BASALTWREN, as said."]):
        events = await _collect(
            svc.stream(**_make_stream_kwargs(svc, use_cache=True, history=history))
        )
        # A cache write, had one been scheduled, is a task: let every one finish.
        pending = asyncio.all_tasks() - {asyncio.current_task()}
        await asyncio.gather(*pending, return_exceptions=True)

    svc._cache_checker.run.assert_not_called()
    svc._cache_writer.run.assert_not_called()
    answer = "".join(e.text for e in events if isinstance(e, TokenEvent))
    assert answer == "Desk BASALTWREN, as said."


@pytest.mark.unit
def test_sources_do_not_show_who_else_is_named_on_the_document():
    from src.pipelines.query import _build_sources

    doc = _make_doc()
    doc.meta.update(
        {"classification": "internal", "allowed_roles": ["tenant_admin"], "allowed_users": ["u7"]}
    )

    metadata = _build_sources([doc])[0]["metadata"]

    assert not {"classification", "allowed_roles", "allowed_users"} & metadata.keys()
    assert metadata["document_id"] == doc.meta["document_id"]
