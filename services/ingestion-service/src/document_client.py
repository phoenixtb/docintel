"""
HTTP client for document-service internal API.

Replaces the direct psycopg2/SQLAlchemy writes that ingestion-service
used to perform against the PostgreSQL chunks and documents tables.
All data mutations for document ownership (chunks, status) now go through
document-service, which is the single owner of the documents schema.
"""

import logging
from dataclasses import dataclass
from typing import Any

import httpx
from docintel_common.internal_auth import load_service_private_key, sign_service_token
from docintel_common.tracing import TraceContext

from .config import get_settings

logger = logging.getLogger(__name__)

_TIMEOUT = httpx.Timeout(60.0, connect=10.0)


@dataclass
class ChunkPayload:
    chunk_id: str
    chunk_index: int
    content: str
    start_char: int = 0
    end_char: int = 0
    token_count: int = 0
    metadata: dict[str, Any] | None = None

    def to_dict(self) -> dict:
        return {
            "chunkId":    self.chunk_id,
            "chunkIndex": self.chunk_index,
            "content":    self.content,
            "startChar":  self.start_char,
            "endChar":    self.end_char,
            "tokenCount": self.token_count,
            "metadata":   self.metadata or {},
        }


# document-service's error code for a chunk write or run check of a run the document no
# longer waits for.
_SUPERSEDED_CODE = "INGEST_RUN_SUPERSEDED"


class SupersededRunError(Exception):
    """
    The document no longer waits for this ingestion run: it was reprocessed, uploaded again,
    is being deleted or is gone. Not a failure. The run stops, removes its own vector points
    and reports nothing; a newer run, if there is one, owns the document.
    """

    def __init__(self, document_id: str, attempt_id: str) -> None:
        super().__init__(f"document {document_id} no longer waits for ingestion run {attempt_id}")
        self.document_id = document_id
        self.attempt_id = attempt_id

    def __reduce__(self):
        return (SupersededRunError, (self.document_id, self.attempt_id))


def _is_superseded(resp: httpx.Response) -> bool:
    """A 409 with document-service's code; any other 409 is an error like every other status."""
    if resp.status_code != 409:
        return False
    try:
        body = resp.json()
    except ValueError:
        return False
    error = body.get("error") if isinstance(body, dict) else None
    return isinstance(error, dict) and error.get("code") == _SUPERSEDED_CODE


# The names the service token carries: who signs it and the one service it is for.
SERVICE_NAME = "ingestion-service"
DOCUMENT_SERVICE = "document-service"


class DocumentServiceClient:
    """Thin HTTP client for document-service internal endpoints."""

    def __init__(self, base_url: str | None = None) -> None:
        cfg = get_settings()
        self._base = (base_url or cfg.document_service_url).rstrip("/")
        self._private_key_value = cfg.internal_service_private_key

    def _headers(self, tenant_id: str) -> dict[str, str]:
        """Headers of one call: a service token signed for this request (valid 60 s)."""
        token = sign_service_token(
            issuer=SERVICE_NAME,
            audience=DOCUMENT_SERVICE,
            tenant_id=tenant_id,
            private_key=load_service_private_key(self._private_key_value),
        )
        headers: dict[str, str] = {
            "Content-Type":             "application/json",
            "X-Internal-Service-Token": token,
        }
        request_id = TraceContext.get_request_id()
        if request_id and request_id != "-":
            headers["X-Request-Id"] = request_id
        return headers

    def run_is_current(self, document_id: str, tenant_id: str, attempt_id: str) -> bool:
        """
        Whether the document still waits for run [attempt_id] (or was finished by it). False
        once it was reprocessed, uploaded again, is being deleted or is gone.
        """
        resp = httpx.get(
            f"{self._base}/internal/documents/{document_id}/ingest-runs/{attempt_id}",
            headers=self._headers(tenant_id),
            timeout=_TIMEOUT,
        )
        if _is_superseded(resp):
            return False
        resp.raise_for_status()
        return True

    def persist_chunks(
        self,
        document_id: str,
        tenant_id: str,
        attempt_id: str,
        chunks: list[ChunkPayload],
    ) -> None:
        """
        POST /internal/documents/{id}/chunks/bulk: replaces the document's chunks by this
        run's, an empty list included. Raises SupersededRunError when the run is refused.
        """
        self._write_chunks(document_id, tenant_id, "bulk", {"attemptId": attempt_id}, chunks)

    def append_chunks(
        self,
        document_id: str,
        tenant_id: str,
        attempt_id: str,
        chunks: list[ChunkPayload],
    ) -> None:
        """
        POST /internal/documents/{id}/chunks/append: adds one shard's chunks (sharded PDF
        path). document-service first removes the rows other runs left, on every call, so an
        empty list is worth sending once. Raises SupersededRunError when the run is refused.
        """
        self._write_chunks(document_id, tenant_id, "append", {"attemptId": attempt_id}, chunks)

    def _write_chunks(
        self,
        document_id: str,
        tenant_id: str,
        endpoint: str,
        params: dict[str, str],
        chunks: list[ChunkPayload],
    ) -> None:
        resp = httpx.post(
            f"{self._base}/internal/documents/{document_id}/chunks/{endpoint}",
            json=[c.to_dict() for c in chunks],
            params=params,
            headers=self._headers(tenant_id),
            timeout=_TIMEOUT,
        )
        if _is_superseded(resp):
            raise SupersededRunError(document_id, params["attemptId"])
        if resp.is_error:
            logger.error(
                "document-service refused %d chunks (%s) of document %s: status=%s body=%s",
                len(chunks), endpoint, document_id, resp.status_code, resp.text[:500],
            )
        resp.raise_for_status()
        logger.debug("Saved %d chunks (%s) of document %s run %s", len(chunks), endpoint, document_id, params["attemptId"])
