"""
OPA Chunk Validator Component
==============================

Second decision on what a query may read, by Open Policy Agent.

SecureRetriever already asked Qdrant only for chunks the caller may read. This component
puts the chunks it returned to OPA's docintel.chunk policy in one call, so the decision
that guards an answer is taken by the policy engine and logged, and does not rest on a
query filter alone. It fails closed: when OPA cannot be asked or does not answer with
what the policy returns, the query fails with ACCESS_CHECK_FAILED.

One RetrievalAuditEvent is logged per decision.

Pipeline position:
  SecureRetriever → OpaChunkValidator → InfinityReranker → PromptBuilder
"""

import logging
import time
import uuid
from datetime import UTC, datetime
from typing import Any

import httpx
from docintel_common.security import RetrievalAuditEvent, UserContext
from haystack import Document, component

logger = logging.getLogger(__name__)

ACL_FIELDS = ("classification", "allowed_roles", "allowed_users")


class AccessDecisionError(Exception):
    """OPA answered, but not with a decision for the chunks it was asked about."""


def chunk_acl(document: Document) -> dict[str, Any]:
    """The ACL fields of a chunk as stored: an absent one stays None for the rule to read."""
    meta = document.meta or {}
    return {field: meta.get(field) for field in ACL_FIELDS}


@component
class OpaChunkValidator:
    """
    Keeps the chunks OPA's docintel.chunk policy lets the caller read.

    One request per query, whatever the number of chunks. Any failure raises: the
    caller treats it as "access could not be checked", never as "allowed".
    """

    def __init__(self, opa_url: str = "http://opa:8181", timeout_s: float = 1.0):
        self._opa_url = opa_url.rstrip("/")
        self._endpoint = f"{self._opa_url}/v1/data/docintel/chunk/allowed"
        self._client = httpx.Client(timeout=timeout_s)

    @component.output_types(documents=list[Document])
    def run(
        self,
        documents: list[Document],
        user_context: UserContext,
        request_id: str | None = None,
    ) -> dict[str, Any]:
        """
        Parameters:
            documents:    retrieved chunks from SecureRetriever
            user_context: the verified caller
            request_id:   correlation id for the audit log

        Returns:
            {"documents": <the chunks the caller may read, in the order given>}

        Raises:
            httpx.HTTPError, AccessDecisionError: no decision was obtained.
        """
        start_ns = time.perf_counter_ns()
        req_id = request_id or str(uuid.uuid4())

        allowed_indexes = self._decide(documents, user_context) if documents else set()
        allowed = [doc for i, doc in enumerate(documents) if i in allowed_indexes]
        denied_ids = [doc.id or "" for i, doc in enumerate(documents) if i not in allowed_indexes]
        if denied_ids:
            # The Qdrant filter applies the same rule, so this is a disagreement between
            # the two (or a chunk whose ACL changed in between), worth a line of its own.
            logger.warning(
                "OPA denied %d of %d chunks that passed the retrieval filter: query_id=%s",
                len(denied_ids),
                len(documents),
                req_id,
            )

        doc_ids: list[str] = []
        for doc in documents:
            doc_id = (doc.meta or {}).get("document_id", "")
            if doc_id and doc_id not in doc_ids:
                doc_ids.append(doc_id)

        audit = RetrievalAuditEvent(
            request_id=req_id,
            user_id=user_context.user_id,
            org_id=user_context.org_id,
            tenant_id=user_context.tenant_id,
            query="",  # not available at this stage
            retrieved_chunk_ids=[d.id or "" for d in documents],
            denied_chunk_ids=denied_ids,
            document_ids=doc_ids,
            timestamp=datetime.now(UTC),
            latency_ms=(time.perf_counter_ns() - start_ns) // 1_000_000,
        )
        logger.info("audit %s", audit.model_dump_json())

        return {"documents": allowed}

    def _decide(self, documents: list[Document], user_context: UserContext) -> set[int]:
        payload = {
            "input": {
                "user": {
                    "user_id": user_context.user_id,
                    "role": user_context.role,
                    "clearance": user_context.clearance.value if user_context.clearance else None,
                },
                "chunks": [chunk_acl(doc) for doc in documents],
            }
        }
        resp = self._client.post(self._endpoint, json=payload)
        resp.raise_for_status()
        body = resp.json()
        # OPA answers 200 without "result" when the policy is not loaded: that is no decision.
        result = body.get("result") if isinstance(body, dict) else None
        if not isinstance(result, list):
            raise AccessDecisionError("OPA returned no decision for docintel.chunk.allowed")
        indexes: set[int] = set()
        for index in result:
            if isinstance(index, bool) or not isinstance(index, int):
                raise AccessDecisionError("OPA returned a decision that is not a chunk index")
            if not 0 <= index < len(documents):
                raise AccessDecisionError("OPA returned a chunk index that was not asked about")
            indexes.add(index)
        return indexes

    def close(self) -> None:
        self._client.close()


__all__ = ["AccessDecisionError", "OpaChunkValidator", "chunk_acl"]
