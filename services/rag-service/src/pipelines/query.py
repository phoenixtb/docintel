"""
RAGService — unified query orchestration.

Both /query and /query/stream go through RAGService.stream(), an async generator
that yields typed PipelineEvents.  RAGService.query() drains that generator into
the legacy dict shape consumed by /query.

Flow (stream):
  1. MetadataEvent(cache_hit=False)
  2. Follow-up rewrite (conversations only), then dense + sparse embed
  3. Cache check → on hit: typewriter TokenEvents → SourcesEvent → return
  4. Route (domain filter) → RoutingEvent
  5. SecureRetriever
  6. OpaChunkValidator (A6/A7 — closes streaming security gap)
  7. Rerank (optional)
  8. Min-score / top-k filter
  9. No-docs branch → TokenEvent(sentinel) → SourcesEvent(empty) → return
 10. PromptBuilder
 11. QueuedEvent (if semaphore saturated)
 12. Streaming LLM → ThinkingTokenEvent* / TokenEvent+
 13. Build sources
 14. Cache write (fire-and-forget)
 15. Persist conversation (fire-and-forget)
 16. SourcesEvent(done=True)
"""

import asyncio
import json
import logging
import threading
import time
from collections.abc import AsyncGenerator, AsyncIterator
from contextlib import aclosing
from typing import TYPE_CHECKING, Any

from docintel_common.domain import DOMAIN_LABELS
from docintel_common.security import UserContext
from haystack.components.embedders.openai_text_embedder import OpenAITextEmbedder
from haystack.utils import Secret
from haystack_integrations.components.routers.transformers import TransformersZeroShotTextRouter

from ..components.cache import SemanticCacheChecker, SemanticCacheWriter
from ..components.embedders import BM25SparseTextEmbedder
from ..components.llm_adapter import (
    build_streaming_generator,
    extract_lmforge_status,
    extract_reasoning_content,
    extract_usage,
)
from ..components.model_profile_resolver import ModelProfileResolver
from ..components.observability import FOLLOW_UPS, CostTracker
from ..components.opa import OpaChunkValidator
from ..components.prompt import PromptBuilder
from ..components.query_transform import FollowUpRewriter, QueryExpander
from ..components.reranker import LmforgeReranker
from ..components.retrieval import SecureRetriever
from ..components.routing import DomainFilterBuilder
from ..config import Settings, get_settings
from ..events import (
    ErrorCode,
    ErrorEvent,
    MetadataEvent,
    PipelineError,
    PipelineEvent,
    QueryOutcome,
    QueuedEvent,
    RoutingEvent,
    SourcesEvent,
    StatusEvent,
    ThinkingTokenEvent,
    TokenEvent,
)
from ..tracing import LangfuseTracer, QueryTrace
from ..utils.asyncio import _run_db
from .answer_guard import TrailingRefusalGuard

if TYPE_CHECKING:
    from ..components.summarizer import AnchoredSummarizer

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Section label helper (for source citations)
# ---------------------------------------------------------------------------


def _build_section_label(meta: dict[str, Any], chunk_index: int) -> str:
    if meta.get("page") is not None:
        return f"p. {meta['page']}"
    item_idx = meta.get("item_index")
    doc_idx = meta.get("doc_index")
    if item_idx is not None and doc_idx is not None:
        return f"sample {item_idx}, doc {doc_idx}"
    return f"chunk {chunk_index}"


def _parse_json_answer(raw: str) -> str:
    """Extract 'answer' from JSON-wrapped LLM response, fallback to raw text."""
    try:
        parsed = json.loads(raw.strip())
        if isinstance(parsed, dict) and "answer" in parsed:
            answer: str = parsed["answer"]
            return answer
    except json.JSONDecodeError, TypeError:
        pass
    return raw


# Messages one summary call absorbs. The prompt has to fit a small local model's context and
# its answer the call's timeout, also for a conversation that was never summarised.
_SUMMARY_MAX_MESSAGES = 10

_SOURCE_META_HIDDEN = frozenset({"content", "classification", "allowed_roles", "allowed_users"})


def _build_sources(documents: list[Any]) -> list[dict[str, Any]]:
    """Build the canonical source list from Haystack Document objects."""
    sources = []
    for i, doc in enumerate(documents):
        chunk_idx = doc.meta.get("chunk_index", i)
        content = doc.content or ""
        sources.append(
            {
                "ref_id": i + 1,
                "chunk_id": doc.id,
                "document_id": doc.meta.get("document_id", ""),
                "filename": doc.meta.get("filename", "Unknown"),
                "section": _build_section_label(doc.meta, chunk_idx),
                "chunk_index": chunk_idx,
                "score": doc.score or 0.0,
                "content": content[:600],
                "domain": doc.meta.get("document_type") or doc.meta.get("domain") or "",
                # Without the ACL: who else is named on a document is not for its readers.
                "metadata": {k: v for k, v in doc.meta.items() if k not in _SOURCE_META_HIDDEN},
            }
        )
    return sources


# ---------------------------------------------------------------------------
# RAGService
# ---------------------------------------------------------------------------


class RAGService:
    """
    High-level service that orchestrates the full RAG query flow.

    Both /query and /query/stream use RAGService.stream(), which is the single
    source of truth for the embed → cache → route → retrieve → opa → rerank →
    prompt → llm flow.

    Owns:
      - Dense + sparse embedders
      - Semantic cache checker / writer
      - Domain router (optional)
      - Retriever, OPA validator, reranker, prompt builder (direct references,
        no longer wrapped in a Haystack pipeline at runtime)
      - Conversation helpers (PostgreSQL)

    Instantiated once at startup; warm_up() is called in the FastAPI lifespan.
    """

    def __init__(self, settings: Settings | None = None):
        self._settings = settings or get_settings()
        self._ready = False
        self._warm_up_lock = threading.Lock()

        # Embedders
        self._dense_embedder: OpenAITextEmbedder | None = None
        self._sparse_embedder: BM25SparseTextEmbedder | None = None

        # Semantic cache
        self._cache_checker: SemanticCacheChecker | None = None
        self._cache_writer: SemanticCacheWriter | None = None

        # Domain routing
        self._domain_router: TransformersZeroShotTextRouter | None = None
        self._domain_filter_builder: DomainFilterBuilder | None = None

        # Core RAG components (direct references, replacing Haystack pipeline)
        self._retriever: SecureRetriever | None = None
        self._opa_validator: OpaChunkValidator | None = None
        self._reranker: LmforgeReranker | None = None
        self._prompt_builder: PromptBuilder | None = None

        self._follow_up_rewriter = FollowUpRewriter(
            chat_url=self._settings.llm_chat_url,
            api_key=self._settings.llm_api_key,
            timeout_s=self._settings.rag_follow_up_timeout_s,
        )

        # G2 — query expansion (optional, disabled by default)
        self._query_expander: QueryExpander | None = None

        # Conversations being summarised by this process (_maybe_compress_history).
        self._summarising: set[str] = set()

        # Cost/token accounting — per-tenant in-memory accumulator
        self._cost_tracker = CostTracker()

    # ── Initialisation ───────────────────────────────────────────────────────

    def warm_up(self) -> None:
        """
        Initialise and warm up all components.

        Called once at application startup (FastAPI lifespan). Subsequent calls
        are no-ops. Thread-safe: concurrent calls block until the first completes.
        """
        if self._ready:
            return
        with self._warm_up_lock:
            if self._ready:
                return

            cfg = self._settings

            self._dense_embedder = OpenAITextEmbedder(
                model=cfg.llm_embed_model,
                api_base_url=cfg.llm_embed_url,
                api_key=Secret.from_token(cfg.llm_api_key),
                timeout=cfg.llm_embed_timeout_s,
                max_retries=cfg.llm_embed_max_retries,
            )
            # Haystack 3 creates the OpenAI client here, not in the constructor.
            self._dense_embedder.warm_up()

            self._sparse_embedder = BM25SparseTextEmbedder()
            self._sparse_embedder.warm_up()

            if cfg.use_cache:
                self._cache_checker = SemanticCacheChecker(
                    qdrant_url=cfg.qdrant_url,
                    threshold=cfg.rag_cache_similarity_threshold,
                    qdrant_api_key=cfg.qdrant_api_key,
                    embedding_dim=cfg.qdrant_embedding_dim,
                )
                self._cache_writer = SemanticCacheWriter(
                    qdrant_url=cfg.qdrant_url, qdrant_api_key=cfg.qdrant_api_key
                )

            if cfg.rag_use_domain_routing:
                try:
                    self._domain_router = TransformersZeroShotTextRouter(
                        labels=DOMAIN_LABELS,
                        model=cfg.rag_domain_router_model,
                    )
                    self._domain_router.warm_up()
                    self._domain_filter_builder = DomainFilterBuilder()
                except Exception as e:
                    logger.warning("Domain router unavailable, routing disabled: %s", e)
                    self._domain_router = None

            # Core components — instantiate and warm up individually (no pipeline wrapper)
            self._retriever = SecureRetriever(settings=cfg)
            self._opa_validator = OpaChunkValidator(opa_url=cfg.opa_url)
            self._reranker = LmforgeReranker(
                url=cfg.reranker_url,
                model=cfg.reranker_model,
                top_k=cfg.rag_reranker_top_k,
                timeout=cfg.reranker_timeout_s,
                connect_timeout=cfg.reranker_connect_timeout_s,
                max_retries=cfg.reranker_max_retries,
                breaker_failures=cfg.reranker_breaker_failures,
                breaker_open_s=cfg.reranker_breaker_open_s,
            )
            self._prompt_builder = PromptBuilder()

            if cfg.use_query_expansion:
                self._query_expander = QueryExpander(llm_model=cfg.llm_expansion_model)

            self._ready = True
            logger.info(
                "RAGService ready (cache=%s, domain_routing=%s)",
                cfg.use_cache,
                cfg.rag_use_domain_routing,
            )

    # ── Conversation helpers ─────────────────────────────────────────────────

    def _load_conversation_history(
        self,
        conversation_id: str,
        tenant_id: str,
        user_id: str,
    ) -> tuple[list[dict[str, Any]], dict[str, Any]]:
        """
        Returns (history_messages, context_state).

        Only the owner's conversation is read: for any other (tenant, user) the
        repository finds nothing and the history is empty, as for an unknown id.

        history_messages: list sent to LLM —
            [optional system summary msg] + last VERBATIM_RECENT user/assistant turns

        context_state: metadata for the SSE stream —
            {has_summary, summarized_turns, verbatim_turns}
        """
        cfg = self._settings
        verbatim = cfg.conversation_verbatim_recent

        empty_state = {"has_summary": False, "summarized_turns": 0, "verbatim_turns": 0}

        try:
            from ..db import get_conversation_summary_state, get_recent_messages

            state = get_conversation_summary_state(
                conversation_id, tenant_id=tenant_id, user_id=user_id
            )
            session_summary = state["session_summary"]
            summary_upto_count = state["summary_upto_count"]

            recent = get_recent_messages(
                conversation_id, tenant_id=tenant_id, user_id=user_id, limit=verbatim
            )

            history: list[dict[str, Any]] = []
            if session_summary:
                history.append(
                    {
                        "role": "system",
                        "content": f"Earlier in this conversation:\n{session_summary}",
                    }
                )

            history.extend(recent)

            verbatim_count = len(recent)
            summarized_turns = summary_upto_count // 2

            context_state = {
                "has_summary": bool(session_summary),
                "summarized_turns": summarized_turns,
                "verbatim_turns": verbatim_count // 2,
            }

            return history, context_state

        except Exception as e:
            logger.warning("Could not load conversation history: %s", e)
        return [], empty_state

    async def _maybe_compress_history(
        self,
        conversation_id: str,
        tenant_id: str,
        user_id: str,
        summarizer: AnchoredSummarizer,
        model: str,
        llm_semaphore: asyncio.Semaphore,
    ) -> None:
        """
        Anchored iterative compression (fire-and-forget).

        Triggers when total user/assistant messages exceed the threshold.
        Compresses only the newly-evictable span into the existing summary anchor, at most
        _SUMMARY_MAX_MESSAGES at a time: a longer backlog is worked off turn by turn.

        One at a time per conversation: a turn that ends while the summary of the turn before
        is being written leaves its messages to the next turn, instead of summarising both again.
        """
        if conversation_id in self._summarising:
            return
        self._summarising.add(conversation_id)
        cfg = self._settings
        threshold = cfg.conversation_summary_threshold
        verbatim = cfg.conversation_verbatim_recent

        try:
            from ..db import (
                add_message,
                get_conversation_summary_state,
                get_messages_slice,
                update_conversation_summary,
            )

            state = get_conversation_summary_state(
                conversation_id, tenant_id=tenant_id, user_id=user_id
            )
            total = state["total_message_count"]

            if total <= threshold:
                return

            summary_upto = state["summary_upto_count"]
            evictable_end = total - verbatim

            if evictable_end <= summary_upto:
                return

            evictable_count = evictable_end - summary_upto
            if evictable_count < 2:
                return

            new_span = get_messages_slice(
                conversation_id,
                tenant_id=tenant_id,
                user_id=user_id,
                offset=summary_upto,
                limit=min(evictable_count, _SUMMARY_MAX_MESSAGES),
            )

            if not new_span:
                return

            async with llm_semaphore:
                new_summary = await summarizer.compress(
                    existing_summary=state["session_summary"],
                    new_span=new_span,
                    model=model,
                )

            new_upto = summary_upto + len(new_span)
            update_conversation_summary(
                conversation_id,
                tenant_id=tenant_id,
                user_id=user_id,
                summary=new_summary,
                upto_count=new_upto,
            )

            compressed_turns = len(new_span) // 2
            add_message(
                conversation_id,
                "context_summary",
                new_summary,
                tenant_id=tenant_id,
                user_id=user_id,
                metadata={
                    "type": "context_compression",
                    "compressed_turns": compressed_turns,
                    "summary_upto_count": new_upto,
                },
            )

            logger.info(
                "Conversation %s compressed: %d new turns absorbed (total summarized: %d)",
                conversation_id,
                compressed_turns,
                new_upto // 2,
            )

        except Exception as e:
            # The type only: the text can hold the conversation.
            logger.warning("History compression failed (non-fatal): %s", type(e).__name__)
        finally:
            self._summarising.discard(conversation_id)

    # ── Follow-up helper ─────────────────────────────────────────────────────

    async def _search_question(
        self,
        question: str,
        history: list[dict[str, Any]] | None,
        model: str,
        llm_semaphore: asyncio.Semaphore,
        request_id: str,
        outcome: QueryOutcome,
    ) -> str:
        """
        The question to search for: the user's own, or, inside a conversation, one that can be
        understood without it. Falls back to the user's own on any failure, so a slow or
        missing model costs a follow-up its context and never its answer.
        """
        if (
            not self._settings.rag_rewrite_follow_ups
            or not history
            or not self._follow_up_rewriter.applies_to(question, history)
        ):
            return question
        started = time.monotonic()
        try:
            async with asyncio.timeout(self._settings.rag_follow_up_timeout_s), llm_semaphore:
                reply = await self._follow_up_rewriter.run(
                    question=question, history=history, model=model
                )
        except Exception as e:
            FOLLOW_UPS.labels("timeout" if isinstance(e, TimeoutError) else "failed").inc()
            # The type only: an engine's error text can quote the prompt.
            logger.warning(
                "Follow-up not rewritten, searching for it as typed: query_id=%s %s",
                request_id,
                type(e).__name__,
            )
            return question
        rewritten = reply.text
        outcome.tokens_used = {
            "prompt": reply.prompt_tokens,
            "completion": reply.completion_tokens,
        }
        FOLLOW_UPS.labels("unchanged" if rewritten == question else "rewritten").inc()
        logger.info(
            "Follow-up rewritten: query_id=%s changed=%s seconds=%.2f",
            request_id,
            rewritten != question,
            time.monotonic() - started,
        )
        return rewritten

    # ── Domain routing helper ────────────────────────────────────────────────

    def _resolve_domain_filter(
        self,
        question: str,
        document_type: str | None,
    ) -> tuple[str | None, dict[str, Any] | None]:
        """
        Returns (detected_domain, domain_filter).

        Priority:
          1. Explicit document_type from caller
          2. Auto-detect via domain router (if enabled)
          3. None → search all domains
        """
        if document_type and document_type != "all":
            return document_type, {"key": "document_type", "match": {"value": document_type}}

        if self._domain_router and self._domain_filter_builder:
            try:
                router_output = self._domain_router.run(text=question)
                filter_result = self._domain_filter_builder.run(**router_output)
                return filter_result["detected_domain"], filter_result["domain_filter"]
            except Exception as e:
                logger.warning("Domain routing failed, searching all domains: %s", e)

        return None, None

    # ── Primary streaming generator ──────────────────────────────────────────

    async def stream(
        self,
        *,
        question: str,
        tenant_id: str,
        user_context: UserContext,
        user_id: str | None,
        history: list[dict[str, Any]] | None,
        context_state: dict[str, Any] | None,
        document_type: str | None,
        top_k: int | None,
        min_score: float | None,
        use_cache: bool,
        use_reranking: bool,
        effective_model: str,
        effective_thinking: bool,
        settings: Settings,
        llm_semaphore: asyncio.Semaphore,
        request_id: str,
        model_profile_resolver: ModelProfileResolver | None = None,
        conversation_id: str | None = None,
        summarizer: AnchoredSummarizer | None = None,
        tracer: LangfuseTracer | None = None,
        retrieve_only: bool = False,
        outcome: QueryOutcome | None = None,
    ) -> AsyncIterator[PipelineEvent]:
        """
        Unified RAG streaming generator — single source of truth for both paths.

        Yields the events of `_stream` unchanged and owns the query's Langfuse trace around
        them: the trace is opened here and closed whichever way the stream ends — completion,
        an early return, an error event, or the client going away — because an observation
        that is never ended is never sent.
        """
        if outcome is None:
            outcome = QueryOutcome()
        trace = QueryTrace()
        if tracer is not None and tracer.enabled:
            trace = tracer.start_trace(
                name="rag_query",
                request_id=request_id,
                inputs={"question": question},
                user_id=user_id,
                session_id=conversation_id,
                tags=[tenant_id],
            )
            # What the query event stores and the UI deep-links to: the trace's own id.
            outcome.trace_id = trace.trace_id
        try:
            # aclosing: when this generator is closed or cancelled, `_stream` is closed with
            # it and not when the garbage collector finds it, so its LLM task is cancelled.
            async with aclosing(
                self._stream(
                    question=question,
                    tenant_id=tenant_id,
                    user_context=user_context,
                    user_id=user_id,
                    history=history,
                    context_state=context_state,
                    document_type=document_type,
                    top_k=top_k,
                    min_score=min_score,
                    use_cache=use_cache,
                    use_reranking=use_reranking,
                    effective_model=effective_model,
                    effective_thinking=effective_thinking,
                    settings=settings,
                    llm_semaphore=llm_semaphore,
                    request_id=request_id,
                    model_profile_resolver=model_profile_resolver,
                    conversation_id=conversation_id,
                    summarizer=summarizer,
                    retrieve_only=retrieve_only,
                    trace=trace,
                    outcome=outcome,
                )
            ) as events:
                async for event in events:
                    if isinstance(event, ErrorEvent):
                        trace.error(event.code.value)
                    yield event
        except Exception as exc:
            trace.error(type(exc).__name__)
            raise
        finally:
            trace.end()

    async def _stream(
        self,
        *,
        question: str,
        tenant_id: str,
        user_context: UserContext,
        user_id: str | None,
        history: list[dict[str, Any]] | None,
        context_state: dict[str, Any] | None,
        document_type: str | None,
        top_k: int | None,
        min_score: float | None,
        use_cache: bool,
        use_reranking: bool,
        effective_model: str,
        effective_thinking: bool,
        settings: Settings,
        llm_semaphore: asyncio.Semaphore,
        request_id: str,
        model_profile_resolver: ModelProfileResolver | None = None,
        conversation_id: str | None = None,
        summarizer: AnchoredSummarizer | None = None,
        retrieve_only: bool = False,
        trace: QueryTrace,
        outcome: QueryOutcome,
    ) -> AsyncGenerator[PipelineEvent]:
        """
        The query itself.

        Yields typed PipelineEvents in stream order. Callers serialize to SSE
        (streaming handler) or aggregate into a dict (query handler).

        retrieve_only: short-circuit after the min-score/top-k gate (step 8),
        skipping prompt build + LLM generation. Embed/retrieve/rerank/gate all
        still run — used for cheap CI/local retrieval-quality checks.

        outcome: filled in with the per-request values that are not events
        (token usage, cost, trace id, …). This object is shared by every
        concurrent request, so nothing about one request is stored on self.
        """
        loop = asyncio.get_running_loop()
        cfg = settings
        effective_top_k = top_k if top_k is not None else cfg.rag_default_top_k
        effective_min_score = min_score if min_score is not None else cfg.rag_min_relevance_score

        if not self._ready:
            await loop.run_in_executor(None, self.warm_up)

        # ── 1. Initial metadata ───────────────────────────────────────────────
        initial_context = (
            context_state if (context_state and context_state.get("has_summary")) else None
        )
        yield MetadataEvent(
            query_id=request_id,
            cache_hit=False,
            context_state=initial_context,
        )

        # ── 2. Embed ──────────────────────────────────────────────────────────
        # Everything that finds and judges documents uses search_question. The prompt, the
        # stored conversation and the texts shown keep the user's own words.
        search_question = await self._search_question(
            question, history, effective_model, llm_semaphore, request_id, outcome
        )
        if search_question != question:
            trace.update(output={"search_question": search_question})
        try:
            embed_result = await loop.run_in_executor(
                None,
                lambda: self._dense_embedder.run(text=search_question),  # type: ignore[union-attr]
            )
            query_embedding: list[float] = embed_result["embedding"]

            sparse_result = await loop.run_in_executor(
                None,
                lambda: self._sparse_embedder.run(text=search_question),  # type: ignore[union-attr]
            )
            query_sparse_embedding = sparse_result.get("sparse_embedding")
        except Exception as e:
            logger.error("Embedding failed: query_id=%s %s", request_id, e)
            yield ErrorEvent(code=ErrorCode.EMBEDDING_FAILED)
            return

        # ── 3. Cache check ────────────────────────────────────────────────────
        # An answer with a conversation behind it is built from that conversation as
        # well as from the retrieved chunks: it may repeat what an earlier turn read
        # from a document the next asker may not read, and it is the asker's own
        # exchange. The cache entry records the chunks' ACLs only, so such a turn is
        # neither answered from the cache nor written to it.
        cacheable = use_cache and not history
        if cacheable and self._cache_checker:
            try:
                cache_result = await loop.run_in_executor(
                    None,
                    lambda: self._cache_checker.run(  # type: ignore[union-attr]
                        query_embedding=query_embedding,
                        tenant_id=tenant_id,
                        user_context=user_context,
                    ),
                )
                if cache_result["cache_hit"]:
                    yield MetadataEvent(query_id=request_id, cache_hit=True)
                    cached_text: str = cache_result["cached_response"] or ""
                    chunk_size = cfg.rag_cache_replay_chunk_chars
                    delay_ms = cfg.rag_cache_replay_chunk_delay_ms
                    for i in range(0, len(cached_text), chunk_size):
                        yield TokenEvent(text=cached_text[i : i + chunk_size])
                        if delay_ms > 0:
                            await asyncio.sleep(delay_ms / 1000)
                    yield SourcesEvent(
                        sources=list(cache_result.get("cached_sources") or []),
                        done=True,
                    )
                    return
            except Exception as e:
                logger.warning("Cache check failed (continuing without cache): %s", e)

        # ── 3b. Query expansion (G2 — optional, off by default) ─────────────────
        # Rewrites the query with a small fast model to bridge vocabulary gaps
        # (e.g. "WFH" vs "remote work"). Bounded by a hard wall-clock timeout and
        # fails open to the original query on any error/timeout/no-op rewrite —
        # expansion must never block or degrade retrieval. The expanded query is
        # embedded separately and its candidates are unioned in at retrieval time
        # (step 5); the reranker (step 7) is what handles precision on the wider
        # candidate set, so widening recall here is safe.
        expanded_embedding: list[float] | None = None
        expanded_sparse_embedding = None
        if cfg.use_query_expansion and self._query_expander is not None:
            expanded_query = search_question
            try:
                expand_result = await asyncio.wait_for(
                    loop.run_in_executor(
                        None,
                        lambda: self._query_expander.run(query=search_question),  # type: ignore[union-attr]
                    ),
                    timeout=cfg.rag_query_expansion_timeout_s,
                )
                expanded_query = expand_result.get("expanded_query", search_question)
            except Exception as e:
                logger.warning("Query expansion failed/timed out, using original query only: %s", e)

            if expanded_query and expanded_query.strip() != search_question.strip():
                try:
                    exp_embed_result = await loop.run_in_executor(
                        None,
                        lambda: self._dense_embedder.run(text=expanded_query),  # type: ignore[union-attr]
                    )
                    exp_sparse_result = await loop.run_in_executor(
                        None,
                        lambda: self._sparse_embedder.run(text=expanded_query),  # type: ignore[union-attr]
                    )
                    expanded_embedding = exp_embed_result["embedding"]
                    expanded_sparse_embedding = exp_sparse_result.get("sparse_embedding")
                    outcome.query_expanded = True
                except Exception as e:
                    logger.warning(
                        "Embedding expanded query failed, using original candidates only: %s", e
                    )
                    expanded_embedding = None

        # ── 4. Route ──────────────────────────────────────────────────────────
        try:
            detected_domain, domain_filter = await loop.run_in_executor(
                None,
                lambda: self._resolve_domain_filter(search_question, document_type),
            )
        except Exception as e:
            logger.warning("Domain routing failed (fallback to all): %s", e)
            detected_domain, domain_filter = None, None

        explicit = bool(document_type and document_type != "all")
        yield RoutingEvent(domain=detected_domain, explicit=explicit)

        # ── 5. Retrieve ───────────────────────────────────────────────────────
        try:
            retrieval_result = await loop.run_in_executor(
                None,
                lambda: self._retriever.run(  # type: ignore[union-attr]
                    query_embedding=query_embedding,
                    query_sparse_embedding=query_sparse_embedding,
                    tenant_id=tenant_id,
                    user_context=user_context,
                    domain_filter=domain_filter,
                ),
            )
            retrieved_docs = retrieval_result["documents"]
            outcome.retrieval_mode = retrieval_result.get("retrieval_mode", "dense")
        except Exception as e:
            logger.error("Retrieval failed: query_id=%s %s", request_id, e)
            yield ErrorEvent(code=ErrorCode.RETRIEVAL_FAILED)
            return

        # G2 — union in candidates retrieved via the expanded query, deduped by
        # chunk id. Failure here is non-fatal: fall back to the original-query
        # candidates already retrieved above.
        if expanded_embedding is not None:
            try:
                expanded_retrieval = await loop.run_in_executor(
                    None,
                    lambda: self._retriever.run(  # type: ignore[union-attr]
                        query_embedding=expanded_embedding,
                        query_sparse_embedding=expanded_sparse_embedding,
                        tenant_id=tenant_id,
                        user_context=user_context,
                        domain_filter=domain_filter,
                    ),
                )
                seen_ids = {d.id for d in retrieved_docs}
                for d in expanded_retrieval["documents"]:
                    if d.id not in seen_ids:
                        retrieved_docs.append(d)
                        seen_ids.add(d.id)
            except Exception as e:
                logger.warning(
                    "Expanded-query retrieval failed, continuing with original candidates: %s", e
                )

        yield MetadataEvent(
            query_id=request_id,
            cache_hit=False,
            retrieval_mode=outcome.retrieval_mode,
            query_expanded=outcome.query_expanded,
        )

        # ── 6. OPA validate (A6/A7) ───────────────────────────────────────────
        if retrieved_docs:
            try:
                opa_result = await loop.run_in_executor(
                    None,
                    lambda: self._opa_validator.run(  # type: ignore[union-attr]
                        documents=retrieved_docs,
                        user_context=user_context,
                        request_id=request_id,
                    ),
                )
                documents = opa_result["documents"]
            except Exception as e:
                logger.error("OPA validation failed (fail-closed): query_id=%s %s", request_id, e)
                yield ErrorEvent(code=ErrorCode.ACCESS_CHECK_FAILED)
                return
        else:
            documents = []

        # ── 7. Rerank (or skip — G5) ──────────────────────────────────────────
        # True only when the documents carry genuine reranker probabilities —
        # the one scale tau (step 8) is calibrated on. Stays False when reranking
        # is off, skipped (G5) or degraded, where documents keep fused RRF scores.
        reranker_scored = False
        if use_reranking and documents:
            candidates_in = len(documents)
            top_fused_score = documents[0].score or 0.0

            # G5 — after RRF fusion, a top candidate whose fused score clears a
            # calibrated confidence margin already reflects strong dense+sparse
            # consensus (that's what a high RRF score means): skip the reranker
            # round-trip entirely for these queries.
            #
            # GUARD — tau/skip interaction (see plan G5): rag_min_relevance_score
            # (tau, step 8 below) was calibrated on RERANKER scores. Fused RRF
            # scores live on a different, much smaller numeric scale, so tau must
            # NEVER be evaluated against un-reranked documents — that would either
            # gate everything out or nothing, depending on which side of the scale
            # gap it lands on. rag_rerank_skip_min_score is a SEPARATE threshold,
            # calibrated directly on the fused-score distribution (same
            # methodology as calibrate_threshold.py, see docstring in config.py)
            # to sit comfortably above the abstention/near-miss region. Clearing
            # it is only possible for queries that would unambiguously pass tau
            # anyway, so the skip decision itself doubles as this query's
            # relevance gate — step 8 does not re-apply tau when rerank was
            # skipped. Any query whose top fused score falls at or below that
            # bar (including every near-miss/abstain case observed during
            # calibration) always takes the full rerank + tau path unchanged —
            # the gate is either decisive-and-skipped or reranked, never both
            # skipped and ambiguous.
            can_skip_rerank = (
                cfg.rag_rerank_skip_enabled
                and outcome.retrieval_mode == "hybrid"
                and top_fused_score >= cfg.rag_rerank_skip_min_score
            )

            if can_skip_rerank:
                # Fused order from Qdrant's RRF is already the correct ranking —
                # just cap to the same candidate count the reranker would have
                # returned, so downstream top_k/prompt sizing is unaffected.
                documents = documents[: cfg.rag_reranker_top_k]
                outcome.reranker_degraded = False
                outcome.rerank_skipped = True
            else:
                try:
                    rerank_result = await loop.run_in_executor(
                        None,
                        lambda: self._reranker.run(  # type: ignore[union-attr]
                            query=search_question,
                            documents=documents,
                        ),
                    )
                    documents = rerank_result["documents"]
                    outcome.reranker_degraded = bool(rerank_result.get("reranker_degraded"))
                    if outcome.reranker_degraded:
                        logger.warning(
                            "Reranker degraded (%s): answering from retrieval order, "
                            "relevance threshold not applied",
                            rerank_result.get("degraded_reason"),
                        )
                    else:
                        reranker_scored = True
                except Exception as e:
                    logger.warning("Reranker failed, falling back to retrieval order: %s", e)
                    outcome.reranker_degraded = True

            logger.info(
                "rerank_gate mode=%s skipped=%s degraded=%s top_fused=%.4f n_in=%d n_out=%d",
                outcome.retrieval_mode,
                outcome.rerank_skipped,
                outcome.reranker_degraded,
                top_fused_score,
                candidates_in,
                len(documents),
            )

            outcome.rerank_candidates_in = candidates_in
            outcome.rerank_candidates_out = len(documents)
            yield MetadataEvent(
                query_id=request_id,
                cache_hit=False,
                reranker_degraded=outcome.reranker_degraded,
                rerank_candidates_in=outcome.rerank_candidates_in,
                rerank_candidates_out=outcome.rerank_candidates_out,
                rerank_skipped=outcome.rerank_skipped,
            )

        # ── 8. Min-score / top-k filter ───────────────────────────────────────
        # tau (effective_min_score) is calibrated on RERANKER probabilities, so it
        # applies only when the reranker actually scored the documents. Fused RRF
        # scores (reranking off, G5 skip, or degraded reranker) live on another
        # scale; gating them with tau silently turned every answer into "no
        # relevant documents" during reranker outages. When skipped,
        # rag_rerank_skip_min_score already served as the gate; when degraded or
        # off, generation's grounding instructions handle absent information and
        # the UI shows the degraded flag.
        #
        # Two decisions, matching how tau is calibrated (on the TOP score):
        #   answerability — abstain unless the best chunk clears tau;
        #   context       — keep supporting chunks down to rag_min_context_score.
        if effective_min_score > 0.0 and reranker_scored:
            top = (documents[0].score or 0.0) if documents else 0.0
            if top >= effective_min_score:
                floor = min(cfg.rag_min_context_score, effective_min_score)
                above = [d for d in documents if (d.score or 0.0) >= floor]
            else:
                above = []
            if not above and cfg.rag_min_score_fallback_topk > 0:
                above = documents[: cfg.rag_min_score_fallback_topk]
            documents = above

        documents = documents[:effective_top_k]

        # ── 8b. Retrieve-only short-circuit (G3) ────────────────────────────────
        # Skips generation entirely — correct for both the abstain case (empty
        # documents) and the answerable case (non-empty documents); the caller
        # judges abstention from source_count, not from answer text.
        if retrieve_only:
            yield SourcesEvent(sources=_build_sources(documents), done=True)
            return

        # ── 9. No-docs branch ─────────────────────────────────────────────────
        if not documents:
            from ..prompts import NO_DOCUMENTS_RESPONSE, NO_RELEVANT_DOCUMENTS_RESPONSE

            try:
                from ..stores import create_qdrant_client

                _qc = create_qdrant_client(cfg)
                _count = _qc.count(collection_name=f"documents_{tenant_id}", exact=False).count
                no_docs_text = (
                    NO_RELEVANT_DOCUMENTS_RESPONSE.format(query=question)
                    if _count > 0
                    else NO_DOCUMENTS_RESPONSE
                )
            except Exception:
                no_docs_text = NO_DOCUMENTS_RESPONSE

            if conversation_id:
                _cid_no_docs = conversation_id
                _q_no_docs = question
                _t_no_docs = tenant_id
                _u_no_docs = user_id or ""
                _txt_no_docs = no_docs_text

                async def _persist_no_docs() -> None:
                    from ..db import add_message as _add

                    try:
                        await _run_db(
                            lambda: _add(
                                _cid_no_docs,
                                "user",
                                _q_no_docs,
                                tenant_id=_t_no_docs,
                                user_id=_u_no_docs,
                            )
                        )
                        await _run_db(
                            lambda: _add(
                                _cid_no_docs,
                                "assistant",
                                _txt_no_docs,
                                tenant_id=_t_no_docs,
                                user_id=_u_no_docs,
                                sources=[],
                            )
                        )
                    except Exception as _e:
                        logger.warning("Failed to persist no-docs conversation: %s", _e)

                asyncio.create_task(_persist_no_docs())

            yield TokenEvent(text=no_docs_text)
            yield SourcesEvent(sources=[], done=True)
            return

        # ── 10. Prompt build ──────────────────────────────────────────────────
        try:
            prompt_result = self._prompt_builder.run(  # type: ignore[union-attr]
                documents=documents,
                query=question,
                history=history or None,
            )
            messages = prompt_result["messages"]
        except Exception as e:
            logger.error("Prompt build failed: query_id=%s %s", request_id, e)
            yield ErrorEvent(code=ErrorCode.PROMPT_BUILD_FAILED)
            return

        # ── 11. Queue notification ────────────────────────────────────────────
        if llm_semaphore.locked():
            yield QueuedEvent()

        # ── 12. Streaming LLM ─────────────────────────────────────────────────
        # Resolve sampling params: DB profile → built-in defaults → env config fallback.
        # Each param resolved independently; None in profile = inherit from next level.
        if model_profile_resolver is not None:
            profile = await model_profile_resolver.resolve(effective_model, tenant_id)
        else:
            from ..components.model_profile_resolver import ModelSamplingParams

            profile = ModelSamplingParams()

        def _p(profile_val: Any, cfg_val: Any) -> Any:  # noqa: E306 — local helper, not a class
            return profile_val if profile_val is not None else cfg_val

        if effective_thinking:
            llm_temperature = _p(profile.thinking_temperature, cfg.llm_thinking_temperature)
            llm_top_p: float | None = _p(profile.thinking_top_p, cfg.llm_thinking_top_p)
            max_tokens = _p(profile.thinking_max_tokens, cfg.llm_thinking_max_tokens)
            frequency_penalty_resolved = _p(
                profile.thinking_frequency_penalty, cfg.llm_thinking_frequency_penalty
            )
            presence_penalty_resolved: float | None = _p(
                profile.thinking_presence_penalty, cfg.llm_thinking_presence_penalty
            )
            repetition_penalty_resolved: float | None = _p(
                profile.thinking_repetition_penalty, cfg.llm_thinking_repetition_penalty
            )
            top_k_resolved: int | None = _p(profile.thinking_top_k, cfg.llm_thinking_top_k)
            min_p_resolved: float | None = _p(profile.thinking_min_p, cfg.llm_thinking_min_p)
            thinking_budget_resolved: int | None = _p(
                profile.thinking_budget, cfg.llm_thinking_budget
            )
            stream_thinking_resolved: bool = _p(profile.stream_thinking, cfg.llm_stream_thinking)
        else:
            llm_temperature = _p(profile.temperature, cfg.llm_temperature)
            llm_top_p = _p(profile.top_p, cfg.llm_top_p)
            max_tokens = _p(profile.max_tokens, cfg.llm_max_tokens)
            frequency_penalty_resolved = _p(profile.frequency_penalty, cfg.llm_frequency_penalty)
            presence_penalty_resolved = (
                _p(profile.presence_penalty, cfg.llm_presence_penalty) or None
            )
            repetition_penalty_resolved = _p(profile.repetition_penalty, cfg.llm_repetition_penalty)
            top_k_resolved = _p(profile.top_k, cfg.llm_top_k)
            min_p_resolved = _p(profile.min_p, cfg.llm_min_p)
            thinking_budget_resolved = None  # never sent in non-thinking mode
            stream_thinking_resolved = False  # never sent in non-thinking mode

        queue: asyncio.Queue[Any] = asyncio.Queue()
        llm_error: list[Any] = []
        usage_holder: dict[str, Any] = {}

        def streaming_callback(chunk: Any) -> None:
            # Usage arrives on a trailing chunk with no content when the engine
            # honours stream_options.include_usage (see llm_adapter.extract_usage).
            # Captured unconditionally — this chunk carries no content/reasoning
            # so it falls through the branches below without enqueuing anything.
            usage = extract_usage(chunk)
            if usage:
                usage_holder["prompt_tokens"] = usage.get("prompt_tokens", 0)
                usage_holder["completion_tokens"] = usage.get("completion_tokens", 0)

            # LMForge lifecycle status events — only enqueue the status signal when
            # the chunk carries no content/reasoning (it's a pure lifecycle event).
            # If LMForge includes the status field on content chunks (observed in
            # v0.1.1 for call2 answer tokens), we must NOT return early — let the
            # content branch below process the actual token.
            lmf_status = extract_lmforge_status(chunk)
            has_reasoning = bool(extract_reasoning_content(chunk)) if effective_thinking else False
            has_content = bool(chunk.content)
            if lmf_status and not has_content and not has_reasoning:
                loop.call_soon_threadsafe(queue.put_nowait, ("status", lmf_status))
                return

            # Gate reasoning on effective_thinking — some engines leak reasoning_content
            # even when think:false, so we filter client-side as defence-in-depth.
            if effective_thinking:
                reasoning = extract_reasoning_content(chunk)
                if reasoning:
                    loop.call_soon_threadsafe(queue.put_nowait, ("thinking", reasoning))
                    return
            if chunk.content:
                loop.call_soon_threadsafe(queue.put_nowait, ("answer", chunk.content))

        llm = build_streaming_generator(
            model=effective_model,
            chat_url=cfg.llm_chat_url,
            api_key=cfg.llm_api_key,
            streaming_callback=streaming_callback,
            think=effective_thinking,
            max_tokens=max_tokens,
            temperature=llm_temperature,
            top_p=llm_top_p,
            frequency_penalty=frequency_penalty_resolved,
            presence_penalty=presence_penalty_resolved,
            repetition_penalty=repetition_penalty_resolved,
            top_k=top_k_resolved,
            min_p=min_p_resolved,
            thinking_budget=thinking_budget_resolved,
            stream_reasoning_deltas=stream_thinking_resolved if effective_thinking else None,
            timeout=cfg.llm_thinking_stream_timeout_s
            if effective_thinking
            else cfg.llm_stream_timeout_s,
            max_retries=cfg.llm_thinking_stream_max_retries
            if effective_thinking
            else cfg.llm_stream_max_retries,
        )

        async def run_llm() -> None:
            async with llm_semaphore:
                try:
                    await loop.run_in_executor(None, lambda: llm.run(messages=messages))
                except asyncio.CancelledError:
                    logger.info("LLM task cancelled (client disconnected)")
                except Exception as e:
                    logger.error("Streaming LLM failed: query_id=%s %s", request_id, e)
                    llm_error.append(e)
                finally:
                    queue.put_nowait(None)

        full_thinking_parts: list[str] = []
        full_answer_parts: list[str] = []
        refusal_guard = TrailingRefusalGuard()
        task = asyncio.create_task(run_llm())

        try:
            while True:
                item = await queue.get()
                if item is None:
                    break
                kind, text = item
                if kind == "thinking":
                    full_thinking_parts.append(text)
                    yield ThinkingTokenEvent(text=text)
                elif kind == "status":
                    # UX-only lifecycle signal — not accumulated into answer/thinking.
                    # "call2_prefill" → LMForge is prefilling Call 2 KV cache.
                    yield StatusEvent(
                        stage="generating_answer" if text == "call2_prefill" else text
                    )
                else:
                    released = refusal_guard.feed(text)
                    if released:
                        full_answer_parts.append(released)
                        yield TokenEvent(text=released)
            tail = refusal_guard.finish()
            if tail:
                full_answer_parts.append(tail)
                yield TokenEvent(text=tail)
        except GeneratorExit:
            task.cancel()
            logger.info("Client disconnected mid-stream, LLM task cancelled")
            return

        await task

        if llm_error and not full_answer_parts and not full_thinking_parts:
            yield ErrorEvent(code=ErrorCode.GENERATION_FAILED)
            return

        answer = "".join(full_answer_parts).strip()

        # Heuristic: flag when the reasoning hit ≥90% of the budget.
        # Approximate token count as chars/4.
        if effective_thinking and thinking_budget_resolved:
            thinking_chars = sum(len(t) for t in full_thinking_parts)
            outcome.thinking_truncated = (thinking_chars / 4) >= 0.9 * thinking_budget_resolved

        # Cost/token accounting — engines that don't honour stream_options.include_usage
        # (see extract_usage) leave usage_holder empty; CostTracker degrades to zero
        # cost/tokens in that case rather than failing the request.
        litellm_response = None
        # What rewriting a follow-up used belongs to this query as well.
        _prompt_tok = usage_holder.get("prompt_tokens", 0) + outcome.tokens_used["prompt"]
        _completion_tok = (
            usage_holder.get("completion_tokens", 0) + outcome.tokens_used["completion"]
        )
        if _prompt_tok or _completion_tok:
            litellm_response = {
                "model": effective_model,
                "usage": {
                    "prompt_tokens": _prompt_tok,
                    "completion_tokens": _completion_tok,
                    "total_tokens": _prompt_tok + _completion_tok,
                },
            }
        cost_result = self._cost_tracker.run(
            response=answer, tenant_id=tenant_id, litellm_response=litellm_response
        )
        outcome.tokens_used = cost_result["tokens_used"]
        outcome.cost_usd = cost_result["cost_usd"]

        # ── 13. Build sources ─────────────────────────────────────────────────
        sources = _build_sources(documents)

        trace_output = {"answer": answer, "source_count": len(sources)}
        if search_question != question:
            trace_output["search_question"] = search_question
        trace.update(output=trace_output)

        # ── 14. Cache write (fire-and-forget) ─────────────────────────────────
        if cacheable and self._cache_writer and answer:

            async def _write_cache() -> None:
                try:
                    await loop.run_in_executor(
                        None,
                        lambda: self._cache_writer.run(  # type: ignore[union-attr]
                            query=question,
                            query_embedding=query_embedding,
                            response=answer,
                            sources=sources,
                            tenant_id=tenant_id,
                            user_context=user_context,
                            documents=documents,
                        ),
                    )
                except Exception as e:
                    logger.warning("Cache write failed: %s", e)

            asyncio.create_task(_write_cache())

        # ── 15. Persist conversation (fire-and-forget) ────────────────────────
        if conversation_id:
            _cid = conversation_id
            _q = question
            _a = answer
            _s = sources
            _tid = tenant_id
            _uid = user_id or ""
            _summ = summarizer

            async def _persist() -> None:
                from ..db import add_message as _add

                try:
                    await _run_db(lambda: _add(_cid, "user", _q, tenant_id=_tid, user_id=_uid))
                    await _run_db(
                        lambda: _add(
                            _cid, "assistant", _a, tenant_id=_tid, user_id=_uid, sources=_s
                        )
                    )
                    if _summ:
                        await self._maybe_compress_history(
                            _cid, _tid, _uid, _summ, effective_model, llm_semaphore
                        )
                except Exception as e:
                    logger.warning("Failed to persist conversation: %s", e)

            asyncio.create_task(_persist())

        # ── 16. Sources ───────────────────────────────────────────────────────
        yield SourcesEvent(sources=sources, done=True)

    # ── Aggregating wrapper (non-streaming /query endpoint) ──────────────────

    async def query(
        self,
        *,
        question: str,
        tenant_id: str,
        user_context: UserContext,
        user_id: str | None = None,
        history: list[dict[str, Any]] | None = None,
        context_state: dict[str, Any] | None = None,
        document_type: str | None = None,
        top_k: int | None = None,
        min_score: float | None = None,
        use_cache: bool = True,
        use_reranking: bool = True,
        effective_model: str,
        effective_thinking: bool = False,
        settings: Settings,
        llm_semaphore: asyncio.Semaphore,
        request_id: str,
        model_profile_resolver: ModelProfileResolver | None = None,
        conversation_id: str | None = None,
        summarizer: AnchoredSummarizer | None = None,
        tracer: LangfuseTracer | None = None,
        retrieve_only: bool = False,
    ) -> dict[str, Any]:
        """
        Drain stream() into the legacy dict shape consumed by /query.
        """
        start_time = time.time()
        full_thinking: list[str] = []
        full_answer: list[str] = []
        sources: list[dict[str, Any]] = []
        cache_hit = False
        detected_domain: str | None = None
        retrieval_mode: str | None = None
        rerank_candidates_in: int | None = None
        rerank_candidates_out: int | None = None
        reranker_degraded: bool | None = None
        query_expanded: bool | None = None
        rerank_skipped: bool | None = None
        outcome = QueryOutcome()

        async for event in self.stream(
            question=question,
            tenant_id=tenant_id,
            user_context=user_context,
            user_id=user_id,
            history=history,
            context_state=context_state,
            document_type=document_type,
            top_k=top_k,
            min_score=min_score,
            use_cache=use_cache,
            use_reranking=use_reranking,
            effective_model=effective_model,
            effective_thinking=effective_thinking,
            settings=settings,
            llm_semaphore=llm_semaphore,
            request_id=request_id,
            model_profile_resolver=model_profile_resolver,
            conversation_id=conversation_id,
            summarizer=summarizer,
            tracer=tracer,
            retrieve_only=retrieve_only,
            outcome=outcome,
        ):
            match event:
                case MetadataEvent(
                    cache_hit=ch,
                    retrieval_mode=rm,
                    rerank_candidates_in=cin,
                    rerank_candidates_out=cout,
                    reranker_degraded=rd,
                    query_expanded=qe,
                    rerank_skipped=rs,
                ):
                    cache_hit = ch
                    if rm is not None:
                        retrieval_mode = rm
                    if cin is not None:
                        rerank_candidates_in = cin
                    if cout is not None:
                        rerank_candidates_out = cout
                    if rd is not None:
                        reranker_degraded = rd
                    if qe is not None:
                        query_expanded = qe
                    if rs is not None:
                        rerank_skipped = rs
                case RoutingEvent(domain=d):
                    detected_domain = d
                case ThinkingTokenEvent(text=t):
                    full_thinking.append(t)
                case TokenEvent(text=t):
                    full_answer.append(t)
                case SourcesEvent(sources=s):
                    sources = list(s)
                case ErrorEvent(code=c):
                    raise PipelineError(c)
                case QueuedEvent():
                    pass
                case StatusEvent():
                    pass  # UX-only signal — not relevant in non-streaming path

        return {
            "answer": "".join(full_answer).strip(),
            "thinking": "".join(full_thinking).strip(),
            "sources": sources,
            "cache_hit": cache_hit,
            "latency_ms": int((time.time() - start_time) * 1000),
            "model_used": effective_model,
            "detected_domain": detected_domain,
            "thinking_truncated": outcome.thinking_truncated,
            "tokens_used": outcome.tokens_used,
            "cost_usd": outcome.cost_usd,
            "retrieval_mode": retrieval_mode or "",
            "rerank_candidates_in": rerank_candidates_in or 0,
            "rerank_candidates_out": rerank_candidates_out or 0,
            "reranker_degraded": bool(reranker_degraded),
            "query_expanded": bool(query_expanded),
            "rerank_skipped": bool(rerank_skipped),
            "trace_id": outcome.trace_id,
        }
