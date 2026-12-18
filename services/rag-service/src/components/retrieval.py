"""
Secure Retriever Component
==========================

Wraps QdrantHybridRetriever / QdrantEmbeddingRetriever with ACL filtering.
Builds tenant + role + domain Qdrant filters and delegates to the
Haystack-native retrievers for hybrid dense+sparse (RRF) or dense-only search.

Per-tenant isolation: each tenant's data lives in a separate Qdrant collection
named `documents_{tenant_id}`. Retrievers are cached per tenant so collection
initialisation only happens once per tenant per process lifetime.

Pipeline position:
  [BM25SparseTextEmbedder] → SecureRetriever → [SentenceTransformersSimilarityRanker]
"""

from threading import Lock
from typing import Any

from cachetools import LRUCache
from haystack import Document, component
from haystack.dataclasses import SparseEmbedding
from haystack_integrations.components.retrievers.qdrant import (
    QdrantEmbeddingRetriever,
    QdrantHybridRetriever,
)
from qdrant_client import models
from qdrant_client.http.exceptions import UnexpectedResponse

from ..config import Settings, get_settings
from ..stores import open_tenant_store

# LRU cache with a 100-tenant cap to prevent unbounded memory growth.
_retriever_cache: "LRUCache[str, tuple[QdrantHybridRetriever, QdrantEmbeddingRetriever]]" = (
    LRUCache(maxsize=100)
)
_cache_lock = Lock()


def _get_tenant_retrievers(
    tenant_id: str,
    settings: Settings,
    top_k: int,
) -> tuple[QdrantHybridRetriever, QdrantEmbeddingRetriever] | None:
    """
    Cached retrievers for a tenant's collection, built on first access. None while the tenant
    has no collection: that is not cached, so the first query after its first ingestion sees it.
    """
    cache_key = f"{tenant_id}:{top_k}"
    with _cache_lock:
        cached = _retriever_cache.get(cache_key)
    if cached is not None:
        return cached
    # Checked and opened outside the lock: both call Qdrant, and the lock is shared by every
    # tenant. Two requests may open the same store at once; the first one stored is kept.
    store = open_tenant_store(tenant_id, settings)
    if store is None:
        return None
    built = (
        QdrantHybridRetriever(document_store=store, top_k=top_k),
        QdrantEmbeddingRetriever(document_store=store, top_k=top_k),
    )
    with _cache_lock:
        return _retriever_cache.setdefault(cache_key, built)


def _forget_tenant(tenant_id: str) -> None:
    """Drop a tenant's cached retrievers: its collection is gone."""
    with _cache_lock:
        for key in [k for k in _retriever_cache if k.startswith(f"{tenant_id}:")]:
            del _retriever_cache[key]


@component
class SecureRetriever:
    """
    Tenant-isolated, ACL-aware retriever.

    Queries the per-tenant Qdrant collection `documents_{tenant_id}`.
    No cross-tenant data can be returned — the collection itself is the isolation boundary.
    Role-based and domain filters are applied on top for fine-grained access control.
    """

    def __init__(
        self,
        settings: Settings | None = None,
        top_k: int | None = None,
        use_hybrid: bool | None = None,
    ):
        self._settings = settings or get_settings()
        self._top_k = top_k if top_k is not None else self._settings.rag_retriever_top_k
        env_hybrid = self._settings.rag_use_hybrid_search
        self._use_hybrid = use_hybrid if use_hybrid is not None else env_hybrid

    def _build_acl_filter(
        self,
        user_roles: list[str] | None,
        user_id: str | None,
        domain_filter: dict[str, Any] | None,
    ) -> models.Filter:
        must: list[models.Condition] = []

        if domain_filter:
            must.append(
                models.FieldCondition(
                    key=f"meta.{domain_filter['key']}",
                    match=models.MatchValue(value=domain_filter["match"]["value"]),
                )
            )

        # should = OR logic: a document is accessible if ANY condition is true.
        # "No allowed_roles" means the document is open to all tenant members —
        # this covers sample datasets and documents indexed without explicit ACL.
        _acl_field = models.PayloadField(key="meta.allowed_roles")
        acl_should: list[models.Condition] = [
            models.IsNullCondition(is_null=_acl_field),
            models.IsEmptyCondition(is_empty=_acl_field),
        ]
        if user_roles:
            acl_should.append(
                models.FieldCondition(
                    key="meta.allowed_roles",
                    match=models.MatchAny(any=user_roles),
                )
            )
        if user_id:
            acl_should.append(
                models.FieldCondition(
                    key="meta.allowed_users",
                    match=models.MatchValue(value=user_id),
                )
            )

        # Nest ACL as a must condition so it is enforced even when a domain
        # must filter is also present (Qdrant's should is optional alongside must).
        must.append(models.Filter(should=acl_should))
        filt = models.Filter(must=must)
        return filt

    @component.output_types(documents=list[Document], retrieval_mode=str)
    def run(
        self,
        query_embedding: list[float],
        tenant_id: str,
        user_roles: list[str] | None = None,
        user_id: str | None = None,
        domain_filter: dict[str, Any] | None = None,
        query_sparse_embedding: SparseEmbedding | None = None,
    ) -> dict[str, Any]:
        sparse = query_sparse_embedding if self._use_hybrid else None
        use_hybrid = sparse is not None
        retrievers = _get_tenant_retrievers(tenant_id, self._settings, self._top_k)
        if retrievers is None:
            # No collection: nothing was ingested for this tenant yet.
            return {"documents": [], "retrieval_mode": "hybrid" if use_hybrid else "dense"}
        hybrid_retriever, dense_retriever = retrievers
        acl_filter = self._build_acl_filter(user_roles, user_id, domain_filter)
        try:
            if sparse is not None:
                result = hybrid_retriever.run(
                    query_embedding=query_embedding,
                    query_sparse_embedding=sparse,
                    filters=acl_filter,
                )
            else:
                result = dense_retriever.run(
                    query_embedding=query_embedding,
                    filters=acl_filter,
                )
        except UnexpectedResponse as e:
            if e.status_code != 404:
                raise
            # The collection was deleted since the store was opened (all documents or the
            # tenant deleted): no documents, and the next query checks again.
            _forget_tenant(tenant_id)
            return {"documents": [], "retrieval_mode": "hybrid" if use_hybrid else "dense"}

        return {
            "documents": result["documents"],
            "retrieval_mode": "hybrid" if use_hybrid else "dense",
        }


__all__ = ["SecureRetriever"]
