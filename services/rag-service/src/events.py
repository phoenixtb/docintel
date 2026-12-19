"""
Typed Pipeline Events
=====================

Frozen dataclasses representing every event that RAGService.stream() can yield.
Serialisation is the caller's responsibility (see _serialize_sse in main.py).

Event order in a normal stream:
  MetadataEvent(cache_hit=False)
  RoutingEvent(domain=..., explicit=...)
  [QueuedEvent — only when semaphore is saturated]
  ThinkingTokenEvent* (only when effective_thinking=True)
  [StatusEvent(stage="generating_answer") — only when LMForge Call 2 prefill begins]
  TokenEvent+
  SourcesEvent(done=True)

Cache-hit short-circuit:
  MetadataEvent(cache_hit=False)
  MetadataEvent(cache_hit=True)
  TokenEvent+ (typewriter replay)
  SourcesEvent(done=True)

No-docs path:
  MetadataEvent(cache_hit=False)
  RoutingEvent(...)
  TokenEvent (single no-docs message)
  SourcesEvent(sources=[], done=True)

Error path:
  MetadataEvent(cache_hit=False)
  ErrorEvent(code=...)

Values that describe one request but are not part of the stream (token usage,
cost, trace id, …) are written to the QueryOutcome the caller passes in, never
to the shared RAGService instance.
"""

from dataclasses import dataclass, field
from enum import StrEnum
from typing import Any


@dataclass(frozen=True)
class MetadataEvent:
    query_id: str
    cache_hit: bool
    context_state: dict[str, Any] | None = None
    reranker_degraded: bool | None = None
    # B3 — per-answer transparency ("Why this answer" panel). Emitted
    # incrementally as each pipeline stage completes; the UI merges fields
    # from successive MetadataEvents onto the in-progress message.
    retrieval_mode: str | None = None
    rerank_candidates_in: int | None = None
    rerank_candidates_out: int | None = None
    # G2 — true when the expanded-query candidates were unioned in before rerank
    # (expansion succeeded and produced a distinct query); None/False otherwise.
    query_expanded: bool | None = None
    # G5 — true when the reranker round-trip was skipped because the top fused
    # (RRF) hybrid-retrieval score cleared rag_rerank_skip_min_score.
    rerank_skipped: bool | None = None


@dataclass(frozen=True)
class RoutingEvent:
    domain: str | None
    explicit: bool
    confidence: float | None = None


@dataclass(frozen=True)
class QueuedEvent:
    message: str = "Processing your request — a moment please..."


@dataclass(frozen=True)
class ThinkingTokenEvent:
    text: str


@dataclass(frozen=True)
class TokenEvent:
    text: str


@dataclass(frozen=True)
class SourcesEvent:
    sources: list[Any]
    done: bool = True


class ErrorCode(StrEnum):
    """Stable codes a client may branch on. The cause stays in the server log."""

    EMBEDDING_FAILED = "EMBEDDING_FAILED"
    RETRIEVAL_FAILED = "RETRIEVAL_FAILED"
    ACCESS_CHECK_FAILED = "ACCESS_CHECK_FAILED"
    PROMPT_BUILD_FAILED = "PROMPT_BUILD_FAILED"
    GENERATION_FAILED = "GENERATION_FAILED"
    INTERNAL_ERROR = "INTERNAL_ERROR"


# One fixed sentence per code: what the client is told is never derived from the
# exception, which can carry hostnames, collection names, prompts or SQL.
ERROR_MESSAGES: dict[ErrorCode, str] = {
    ErrorCode.EMBEDDING_FAILED: "The question could not be processed. Please try again.",
    ErrorCode.RETRIEVAL_FAILED: "The document search failed. Please try again.",
    ErrorCode.ACCESS_CHECK_FAILED: "Access to the matching documents could not be verified.",
    ErrorCode.PROMPT_BUILD_FAILED: "The answer could not be prepared. Please try again.",
    ErrorCode.GENERATION_FAILED: "The language model did not produce an answer. Please try again.",
    ErrorCode.INTERNAL_ERROR: "The request failed. Please try again.",
}


@dataclass(frozen=True)
class ErrorEvent:
    code: ErrorCode

    @property
    def message(self) -> str:
        return ERROR_MESSAGES[self.code]


class PipelineError(Exception):
    """Raised by RAGService.query() when the stream ended in an ErrorEvent."""

    def __init__(self, code: ErrorCode):
        super().__init__(code.value)
        self.code = code


@dataclass
class QueryOutcome:
    """What one request produced besides its events.

    The caller creates one per request and passes it to RAGService.stream(),
    which fills it in as the pipeline advances. RAGService is a process-wide
    singleton serving concurrent requests, so nothing request-scoped may live
    on it; the defaults here are what an early exit (cache hit, error) reports.
    """

    retrieval_mode: str = ""
    rerank_candidates_in: int = 0
    rerank_candidates_out: int = 0
    reranker_degraded: bool = False
    query_expanded: bool = False
    rerank_skipped: bool = False
    trace_id: str = ""
    thinking_truncated: bool = False
    tokens_used: dict[str, int] = field(default_factory=lambda: {"prompt": 0, "completion": 0})
    cost_usd: float = 0.0


@dataclass(frozen=True)
class StatusEvent:
    """UX-only lifecycle signal — not persisted to conversation history.

    stage values:
      "generating_answer" — LMForge began Call 2 prefill (thinking budget exhausted).
                            The engine is re-processing the reasoning block; no tokens
                            will arrive for several seconds. The UI should show an
                            indicator so users know the request is still active.
    """

    stage: str


# Union type alias used for type hints throughout the codebase.
PipelineEvent = (
    MetadataEvent
    | RoutingEvent
    | QueuedEvent
    | ThinkingTokenEvent
    | StatusEvent
    | TokenEvent
    | SourcesEvent
    | ErrorEvent
)

__all__ = [
    "MetadataEvent",
    "RoutingEvent",
    "QueuedEvent",
    "ThinkingTokenEvent",
    "StatusEvent",
    "TokenEvent",
    "SourcesEvent",
    "ErrorCode",
    "ERROR_MESSAGES",
    "ErrorEvent",
    "PipelineError",
    "QueryOutcome",
    "PipelineEvent",
]
