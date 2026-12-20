"""
Secure Retriever Component
==========================

Wraps QdrantHybridRetriever / QdrantEmbeddingRetriever with ACL filtering: the read
rule of docs/contracts/document-acl.md is part of the Qdrant query (acl_filter), so the
top-k candidates are the best the caller may read, not the best of the tenant with the
unreadable ones removed afterwards.

Per-tenant isolation: each tenant's data lives in a separate Qdrant collection
named `documents_{tenant_id}`. Retrievers are cached per tenant so collection
initialisation only happens once per tenant per process lifetime.

Pipeline position:
  [BM25SparseTextEmbedder] → SecureRetriever → [SentenceTransformersSimilarityRanker]
"""

from threading import Lock
from typing import Any

from cachetools import LRUCache
from docintel_common.security import Classification, UserContext
from haystack import Document, component
from haystack.dataclasses import SparseEmbedding
from haystack_integrations.components.retrievers.qdrant import (
    QdrantEmbeddingRetriever,
    QdrantHybridRetriever,
)
from haystack_integrations.document_stores.qdrant.document_store import QdrantStoreError
from qdrant_client import models
from qdrant_client.http.exceptions import UnexpectedResponse

from ..config import Settings, get_settings
from ..stores import open_tenant_store

# LRU cache with a 100-tenant cap to prevent unbounded memory growth.
_retriever_cache: LRUCache[str, tuple[QdrantHybridRetriever, QdrantEmbeddingRetriever]] = LRUCache(
    maxsize=100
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
        QdrantHybridRetriever(
            document_store=store, top_k=top_k, prefetch_limit=settings.rag_hybrid_prefetch_limit
        ),
        QdrantEmbeddingRetriever(document_store=store, top_k=top_k),
    )
    with _cache_lock:
        return _retriever_cache.setdefault(cache_key, built)


def _forget_tenant(tenant_id: str) -> None:
    """Drop a tenant's cached retrievers: its collection is gone."""
    with _cache_lock:
        for key in [k for k in _retriever_cache if k.startswith(f"{tenant_id}:")]:
            del _retriever_cache[key]


def _collection_is_gone(error: Exception) -> bool:
    """Qdrant's 404. The dense retriever lets it through, the hybrid one wraps it."""
    response = error.__cause__ if isinstance(error, QdrantStoreError) else error
    return isinstance(response, UnexpectedResponse) and response.status_code == 404


def acl_filter(user: UserContext) -> models.Filter | None:
    """
    The read rule as a Qdrant filter over a chunk's `meta`: the same decision as
    docintel_common.security.acl_permits for every ACL ingestion writes. None when the
    caller has no clearance.

    For a payload the contract does not write (a classification that is a list, a role
    list that is a string) Qdrant's matching is looser than the rule and the filter can
    let the chunk through; OpaChunkValidator, which every retrieved chunk passes next,
    denies it.

    is_empty matches an absent key, null and []: a chunk written before ACLs existed has
    no classification (read as internal) and no lists (open).
    """
    readable = user.readable_classifications()
    if not readable:
        return None
    classified: list[models.Condition] = [
        models.FieldCondition(key="meta.classification", match=models.MatchAny(any=readable))
    ]
    if Classification.INTERNAL.value in readable:
        classified.append(
            models.IsEmptyCondition(is_empty=models.PayloadField(key="meta.classification"))
        )
    listed: list[models.Condition] = [
        models.Filter(
            must=[
                models.IsEmptyCondition(is_empty=models.PayloadField(key="meta.allowed_roles")),
                models.IsEmptyCondition(is_empty=models.PayloadField(key="meta.allowed_users")),
            ]
        )
    ]
    if user.role:
        listed.append(
            models.FieldCondition(
                key="meta.allowed_roles", match=models.MatchValue(value=user.role)
            )
        )
    if user.user_id:
        listed.append(
            models.FieldCondition(
                key="meta.allowed_users", match=models.MatchValue(value=user.user_id)
            )
        )
    return models.Filter(must=[models.Filter(should=classified), models.Filter(should=listed)])


@component
class SecureRetriever:
    """
    Tenant-isolated, ACL-aware retriever.

    Queries the per-tenant Qdrant collection `documents_{tenant_id}`.
    No cross-tenant data can be returned — the collection itself is the isolation boundary.
    Within it, only chunks the caller may read are candidates (acl_filter).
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

    def _build_filter(
        self,
        user_context: UserContext,
        domain_filter: dict[str, Any] | None,
    ) -> models.Filter | None:
        """The Qdrant filter of a query, or None when the caller may read nothing."""
        acl = acl_filter(user_context)
        if acl is None:
            return None
        must: list[models.Condition] = []
        if domain_filter:
            must.append(
                models.FieldCondition(
                    key=f"meta.{domain_filter['key']}",
                    match=models.MatchValue(value=domain_filter["match"]["value"]),
                )
            )
        must.append(acl)
        return models.Filter(must=must)

    @component.output_types(documents=list[Document], retrieval_mode=str)
    def run(
        self,
        query_embedding: list[float],
        tenant_id: str,
        user_context: UserContext,
        domain_filter: dict[str, Any] | None = None,
        query_sparse_embedding: SparseEmbedding | None = None,
    ) -> dict[str, Any]:
        sparse = query_sparse_embedding if self._use_hybrid else None
        use_hybrid = sparse is not None
        acl_filter = self._build_filter(user_context, domain_filter)
        if acl_filter is None:
            # No clearance: nothing is readable, and nothing is asked of Qdrant.
            return {"documents": [], "retrieval_mode": "hybrid" if use_hybrid else "dense"}
        retrievers = _get_tenant_retrievers(tenant_id, self._settings, self._top_k)
        if retrievers is None:
            # No collection: nothing was ingested for this tenant yet.
            return {"documents": [], "retrieval_mode": "hybrid" if use_hybrid else "dense"}
        hybrid_retriever, dense_retriever = retrievers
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
        except (UnexpectedResponse, QdrantStoreError) as e:
            if not _collection_is_gone(e):
                raise
            # The collection was deleted since the store was opened (all documents or the
            # tenant deleted): no documents, and the next query checks again.
            _forget_tenant(tenant_id)
            return {"documents": [], "retrieval_mode": "hybrid" if use_hybrid else "dense"}

        return {
            "documents": result["documents"],
            "retrieval_mode": "hybrid" if use_hybrid else "dense",
        }


__all__ = ["SecureRetriever", "acl_filter"]
