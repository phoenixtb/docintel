"""
Reranker component for Haystack pipelines.

LmforgeReranker
  Calls LMForge's POST /v1/rerank (contract: docs/contracts/reranker.md).
  Scores are relevance probabilities in [0, 1] (`score_type: "probability"`);
  documents are returned in descending score order.

  Any failure — transport error, an LMForge error code, or a response that does
  not declare probability scores — yields `reranker_degraded=True` with a
  `degraded_reason`, and the documents in their retrieval (fused) order. Callers
  must not apply a reranker-calibrated threshold to those fused scores.

  Bounded cost of a bad LMForge: one deadline (`timeout`) for the whole rerank,
  retries included; a retry, with backoff and jitter, only where a second
  attempt can help and nothing was computed yet (connection not established,
  429, 5xx); and a circuit breaker that skips the call (`circuit_open`) while
  LMForge keeps failing.
"""

import logging
import random
import time
from collections.abc import Callable
from typing import Any

import httpx
from haystack import Document, component

from .circuit_breaker import CircuitBreaker

logger = logging.getLogger(__name__)

# LMForge error codes (docs/contracts/reranker.md); anything else is reported as http_<status>.
_KNOWN_ERROR_CODES = {"query_too_long", "input_too_long", "reranker_unusable"}


def _error_code(response: httpx.Response) -> str:
    """LMForge errors look like {"error": {"message", "type", "param", "code"}}."""
    try:
        code = (response.json().get("error") or {}).get("code")
    except ValueError:
        code = None
    return code if code in _KNOWN_ERROR_CODES else f"http_{response.status_code}"


def _retryable_status(status_code: int) -> bool:
    return status_code == 429 or status_code >= 500


# Reasons that describe one request to a server that answered; they do not
# count towards opening the breaker. Everything else (unreachable, 5xx, 429,
# a broken reranker or contract, 401/404 from a wrong deployment) does.
_REQUEST_SPECIFIC = {"query_too_long", "input_too_long", "http_400", "http_413", "http_422"}


def _counts_as_failure(reason: str) -> bool:
    return reason not in _REQUEST_SPECIFIC


@component
class LmforgeReranker:
    """
    Haystack component that calls LMForge /v1/rerank to rerank documents.

    Args:
        url:     Base URL of LMForge (e.g. "http://host.docker.internal:11430/v1").
        model:   Reranker model ID registered in LMForge catalog.
        top_k:   Maximum number of documents to return after reranking.
        timeout: Seconds one rerank may take in total, retries included.
        connect_timeout: Seconds to wait for a connection, within that total.
        max_retries: Extra attempts after a retryable failure.
        retry_backoff_s: Base of the backoff; attempt n waits a random time up
            to `retry_backoff_s * 2**n`.
        breaker_failures / breaker_open_s: consecutive failed calls that open
            the circuit breaker, and how long it stays open before a probe.
    """

    def __init__(
        self,
        url: str = "http://host.docker.internal:11430/v1",
        model: str = "qwen3-reranker:0.6b:8bit",
        top_k: int = 10,
        timeout: float = 15.0,
        connect_timeout: float = 2.0,
        max_retries: int = 1,
        retry_backoff_s: float = 0.2,
        breaker_failures: int = 5,
        breaker_open_s: float = 30.0,
        monotonic: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] | None = None,
        jitter: Callable[[], float] = random.random,
    ):
        self.url = url.rstrip("/")
        self.model = model
        self.top_k = top_k
        self.max_retries = max_retries
        self.retry_backoff_s = retry_backoff_s
        self.timeout = timeout
        self.connect_timeout = connect_timeout
        self._monotonic = monotonic
        self._sleep = sleep
        self._jitter = jitter
        # One client for the life of the component: connections are reused and
        # httpx.Client is safe to share between the executor's threads. Each
        # request passes its own timeout (what is left of the deadline).
        self._client = httpx.Client(timeout=httpx.Timeout(timeout, connect=connect_timeout))
        self._breaker = CircuitBreaker(
            "reranker",
            failure_threshold=breaker_failures,
            open_seconds=breaker_open_s,
            monotonic=monotonic,
        )

    @component.output_types(
        documents=list[Document], reranker_degraded=bool, degraded_reason=str | None
    )
    def run(
        self,
        query: str,
        documents: list[Document],
        top_k: int | None = None,
    ) -> dict[str, Any]:
        if not documents:
            return {"documents": [], "reranker_degraded": False, "degraded_reason": None}

        effective_top_k = top_k or self.top_k

        permit = self._breaker.allow()
        if permit is None:
            return self._degraded(
                documents, effective_top_k, "circuit_open", "skipped: LMForge keeps failing"
            )

        failed = True  # until shown otherwise, so the permit is always handed back
        try:
            try:
                result = self._call(query, documents, effective_top_k)
            except Exception as e:  # a 200 whose body is not the contract's
                result = self._degraded(documents, effective_top_k, "invalid_response", repr(e))
            failed = result["reranker_degraded"] and _counts_as_failure(result["degraded_reason"])
            return result
        finally:
            if failed:
                self._breaker.record_failure(permit)
            else:
                self._breaker.record_success(permit)

    def _post_with_retry(self, payload: dict[str, Any]) -> httpx.Response:
        """POST within one deadline. Repeated only when the connection was not
        established or LMForge answered 429/5xx, and only while time is left."""
        deadline = self._monotonic() + self.timeout
        attempt = 0
        while True:
            remaining = deadline - self._monotonic()
            if remaining <= 0:
                raise httpx.ReadTimeout("rerank deadline exceeded")
            request_timeout = httpx.Timeout(remaining, connect=min(self.connect_timeout, remaining))
            try:
                response = self._client.post(
                    f"{self.url}/rerank", json=payload, timeout=request_timeout
                )
                if not _retryable_status(response.status_code) or attempt >= self.max_retries:
                    return response
                cause = f"HTTP {response.status_code}"
            except (httpx.ConnectError, httpx.ConnectTimeout) as e:
                if attempt >= self.max_retries:
                    raise
                cause = type(e).__name__
            delay = self.retry_backoff_s * (2**attempt) * self._jitter()
            if self._monotonic() + delay >= deadline:
                raise httpx.ReadTimeout("rerank deadline exceeded before a retry")
            logger.warning("Reranker call failed (%s); retrying in %.2f s", cause, delay)
            (self._sleep or time.sleep)(delay)
            attempt += 1

    def _call(self, query: str, documents: list[Document], effective_top_k: int) -> dict[str, Any]:
        try:
            response = self._post_with_retry(
                {
                    "model": self.model,
                    "query": query,
                    "documents": [doc.content or "" for doc in documents],
                    "top_n": effective_top_k,
                }
            )
        except httpx.HTTPError as e:
            return self._degraded(documents, effective_top_k, "unavailable", repr(e))

        if response.status_code != 200:
            return self._degraded(
                documents, effective_top_k, _error_code(response), response.text[:300]
            )

        body = response.json()
        # Older LMForge passed probabilities through a second sigmoid into
        # [0.5, 0.73] and did not declare a scale. Reading those as probabilities
        # would make every threshold wrong, so an undeclared scale is degraded.
        if body.get("score_type") != "probability":
            return self._degraded(
                documents,
                effective_top_k,
                "unsupported_score_contract",
                f"score_type={body.get('score_type')!r}; LMForge with probability scores required",
            )

        truncated = (body.get("meta") or {}).get("truncated_documents") or []
        if truncated:
            logger.info("Reranker truncated %d long document(s): %s", len(truncated), truncated)

        scored: list[Document] = []
        for r in body.get("results", []):
            doc = documents[r["index"]]
            scored.append(
                Document(
                    id=doc.id,
                    content=doc.content,
                    meta=doc.meta,
                    score=r["relevance_score"],
                    embedding=doc.embedding,
                    sparse_embedding=doc.sparse_embedding,
                )
            )
        scored.sort(key=lambda d: d.score or 0.0, reverse=True)
        return {"documents": scored, "reranker_degraded": False, "degraded_reason": None}

    @staticmethod
    def _degraded(
        documents: list[Document], top_k: int, reason: str, detail: str
    ) -> dict[str, Any]:
        logger.error("Reranker degraded (%s): %s — continuing in retrieval order", reason, detail)
        return {
            "documents": list(documents[:top_k]),
            "reranker_degraded": True,
            "degraded_reason": reason,
        }


# Alias kept for backward compatibility during transition
InfinityReranker = LmforgeReranker
