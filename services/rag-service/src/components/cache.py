"""
Semantic Cache Components
=========================

Check and write to semantic response cache in Qdrant.

An answer is built from the chunks its asker could read, so it is only an answer for a
reader who could read the same ones. A cache entry therefore carries:

  - tenant_id
  - reader_role, reader_clearance   the asker's role and clearance
  - acls                            the ACL of every chunk the answer was built from
  - searched_type                   the document type the search was limited to, or "all"

and SemanticCacheChecker serves it only to a caller

  1. of the same tenant, role and clearance, asking about the same document type (in the
     Qdrant filter), and
  2. whom the read rule (docintel_common.security.acl_permits) lets read every one of
     `acls`. This is what covers `allowed_users`: two tenant users share role and
     clearance, and an answer built from a document that names one of them must not
     reach the other.

An entry without these fields (written before them) matches no filter and is never served.

The pipeline uses the cache only for a question without conversation history
(RAGService.stream): an answer to a follow-up is built from the asker's earlier turns too,
which no entry describes.

Not covered: a reader named individually on a document the asker could not read gets the
asker's answer, which lacks that document. It discloses nothing; it is as stale as any
cached answer and goes with the tenant's cache (invalidated when its documents change).
"""

import logging
import os
import uuid
from datetime import UTC, datetime
from typing import Any

from docintel_common.security import UserContext, acl_permits
from haystack import Document, component
from qdrant_client import QdrantClient, models
from qdrant_client.http.exceptions import UnexpectedResponse

from ..config import get_settings

logger = logging.getLogger(__name__)

# `searched_type` of an answer whose question named no document type.
ALL_TYPES = "all"

ACL_FIELDS = ("classification", "allowed_roles", "allowed_users")


def answer_acls(documents: list[Document]) -> list[dict[str, Any]]:
    """The distinct ACLs of the chunks an answer was built from, as stored on them."""
    acls: list[dict[str, Any]] = []
    for doc in documents:
        meta = doc.meta or {}
        acl = {field: meta.get(field) for field in ACL_FIELDS}
        if acl not in acls:
            acls.append(acl)
    return acls


def _served_to(user: UserContext, payload: dict[str, Any]) -> bool:
    acls = payload.get("acls")
    if not isinstance(acls, list):
        return False
    return all(isinstance(acl, dict) and acl_permits(user, acl) for acl in acls)


@component
class SemanticCacheChecker:
    """
    Check Qdrant for a cached answer to a semantically similar question that this
    caller may be given (module docstring). Uses query_points() (qdrant-client v1.16+).
    """

    def __init__(
        self,
        qdrant_url: str | None = None,
        collection: str = "response_cache",
        threshold: float = 0.92,
        qdrant_api_key: str | None = None,
        embedding_dim: int | None = None,
    ):
        self.qdrant_url = qdrant_url or os.getenv("QDRANT_URL", "http://localhost:6333")
        self.client = QdrantClient(
            url=self.qdrant_url, api_key=qdrant_api_key or os.getenv("QDRANT_API_KEY")
        )
        self.collection = collection
        self.threshold = threshold
        self.embedding_dim = embedding_dim or get_settings().qdrant_embedding_dim
        self._ensure_collection()

    def _ensure_collection(self) -> None:
        """
        rag-service owns this collection. One built for another embedding size cannot take
        or answer a query, and holds nothing but cached answers: it is replaced.
        """
        indexed: set[str] = set()
        if self.client.collection_exists(self.collection):
            info = self.client.get_collection(self.collection)
            size = getattr(info.config.params.vectors, "size", None)
            if size == self.embedding_dim:
                indexed = set((info.payload_schema or {}).keys())
            else:
                logger.warning(
                    "Response cache %s has vector size %s, expected %d: re-creating it",
                    self.collection,
                    size,
                    self.embedding_dim,
                )
                self.client.delete_collection(self.collection)
        if not self.client.collection_exists(self.collection):
            try:
                self.client.create_collection(
                    collection_name=self.collection,
                    vectors_config=models.VectorParams(
                        size=self.embedding_dim,
                        distance=models.Distance.COSINE,
                    ),
                )
            except UnexpectedResponse as e:
                # Another instance starting at the same time created it.
                if e.status_code != 409:
                    raise
        for field, schema in [
            ("tenant_id", models.PayloadSchemaType.KEYWORD),
            ("reader_role", models.PayloadSchemaType.KEYWORD),
            ("reader_clearance", models.PayloadSchemaType.KEYWORD),
            ("searched_type", models.PayloadSchemaType.KEYWORD),
        ]:
            if field not in indexed:
                self.client.create_payload_index(
                    collection_name=self.collection,
                    field_name=field,
                    field_schema=schema,
                )

    @component.output_types(
        cache_hit=bool,
        cached_response=str | None,
        cached_sources=list | None,
        query_embedding=list[float],
    )
    def run(
        self,
        query_embedding: list[float],
        tenant_id: str,
        user_context: UserContext,
        document_type: str | None,
    ) -> dict[str, Any]:
        miss = {
            "cache_hit": False,
            "cached_response": None,
            "cached_sources": None,
            "query_embedding": query_embedding,
        }
        if user_context.clearance is None:
            # Reads no document, so no answer built from documents is theirs.
            return miss

        results = self.client.query_points(
            collection_name=self.collection,
            query=query_embedding,
            query_filter=models.Filter(
                must=[
                    models.FieldCondition(
                        key="tenant_id",
                        match=models.MatchValue(value=tenant_id),
                    ),
                    models.FieldCondition(
                        key="reader_role",
                        match=models.MatchValue(value=user_context.role),
                    ),
                    models.FieldCondition(
                        key="reader_clearance",
                        match=models.MatchValue(value=user_context.clearance.value),
                    ),
                    models.FieldCondition(
                        key="searched_type",
                        match=models.MatchValue(value=document_type or ALL_TYPES),
                    ),
                ]
            ),
            limit=5,
            score_threshold=self.threshold,
        )

        for point in results.points:
            payload = point.payload or {}
            if _served_to(user_context, payload):
                return {
                    "cache_hit": True,
                    "cached_response": payload.get("response"),
                    "cached_sources": payload.get("sources", []),
                    "query_embedding": query_embedding,
                }
        return miss


@component
class SemanticCacheWriter:
    """
    Write an answer to the semantic cache with what decides who may be given it:
    the asker's role and clearance, and the ACLs of the chunks it was built from.
    """

    def __init__(
        self,
        qdrant_url: str | None = None,
        collection: str = "response_cache",
        qdrant_api_key: str | None = None,
    ):
        self.qdrant_url = qdrant_url or os.getenv("QDRANT_URL", "http://localhost:6333")
        self.client = QdrantClient(
            url=self.qdrant_url, api_key=qdrant_api_key or os.getenv("QDRANT_API_KEY")
        )
        self.collection = collection

    @component.output_types(cached=bool)
    def run(
        self,
        query: str,
        query_embedding: list[float],
        response: str,
        sources: list[dict[str, Any]],
        tenant_id: str,
        user_context: UserContext,
        documents: list[Document],
        document_type: str | None,
    ) -> dict[str, Any]:
        if user_context.clearance is None:
            # No entry could be served back (SemanticCacheChecker), so none is written.
            return {"cached": False}

        self.client.upsert(
            collection_name=self.collection,
            points=[
                models.PointStruct(
                    id=str(uuid.uuid4()),
                    vector=query_embedding,
                    payload={
                        "query": query,
                        "response": response,
                        "sources": sources,
                        "tenant_id": tenant_id,
                        "reader_role": user_context.role,
                        "reader_clearance": user_context.clearance.value,
                        "acls": answer_acls(documents),
                        "searched_type": document_type or ALL_TYPES,
                        "created_at": datetime.now(UTC).isoformat(),
                    },
                )
            ],
        )
        return {"cached": True}


def invalidate_cache_for_tenant(
    tenant_id: str,
    qdrant_url: str | None = None,
    collection: str = "response_cache",
    qdrant_api_key: str | None = None,
) -> dict[str, Any]:
    """
    Invalidate (delete) all cached responses for a tenant.

    Called when documents are added/removed to prevent stale cache hits
    that reference deleted content.
    """
    url = qdrant_url or os.getenv("QDRANT_URL", "http://localhost:6333")
    client = QdrantClient(url=url, api_key=qdrant_api_key or os.getenv("QDRANT_API_KEY"))

    collections = client.get_collections().collections
    if not any(c.name == collection for c in collections):
        return {"invalidated": False, "reason": "collection_not_exists"}

    client.delete(
        collection_name=collection,
        points_selector=models.FilterSelector(
            filter=models.Filter(
                must=[
                    models.FieldCondition(
                        key="tenant_id",
                        match=models.MatchValue(value=tenant_id),
                    )
                ]
            )
        ),
    )

    return {"invalidated": True, "tenant_id": tenant_id}
