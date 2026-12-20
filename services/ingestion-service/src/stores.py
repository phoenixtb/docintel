"""
Qdrant document store factory for the ingestion-service.

ingestion-service is the one service that creates a tenant's collection, with the schema of
docs/contracts/vector-store.md (``docintel_common.vector_store``). An existing collection
that does not have that schema is refused, never written to and never repaired here.
"""

import logging
from functools import lru_cache

from docintel_common.vector_store import connection_options, ensure_tenant_collection, tenant_collection_name
from haystack.utils import Secret
from haystack_integrations.document_stores.qdrant import QdrantDocumentStore
from qdrant_client import QdrantClient
from qdrant_client import models as qmodels

from .config import Settings, get_settings

logger = logging.getLogger(__name__)

_store_cache: dict[str, QdrantDocumentStore] = {}
_SCROLL_PAGE = 1000


@lru_cache(maxsize=4)
def _client_for(url: str, api_key: str | None) -> QdrantClient:
    return QdrantClient(url=url, api_key=api_key, **connection_options())


def qdrant_client(settings: Settings | None = None) -> QdrantClient:
    """The process's plain Qdrant client: schema checks and collection deletes."""
    cfg = settings or get_settings()
    return _client_for(cfg.qdrant_url, cfg.qdrant_api_key)


def get_document_store(tenant_id: str, settings: Settings | None = None) -> QdrantDocumentStore:
    """
    Return the Qdrant document store of a tenant, creating its collection on first use.

    The collection is created or checked before Haystack opens it: Haystack would create a
    missing one itself, and accepts an existing one without the IDF modifier.

    :raises VectorSchemaMismatchError: the collection exists with another schema. Nothing is
        cached, so the next document is checked again, after an operator has dealt with it.
    """
    if tenant_id in _store_cache:
        return _store_cache[tenant_id]

    cfg = settings or get_settings()
    collection_name = tenant_collection_name(tenant_id)
    ensure_tenant_collection(qdrant_client(cfg), tenant_id, cfg.llm_embed_dim)

    store = QdrantDocumentStore(
        url=cfg.qdrant_url,
        # The store takes a Secret, not a string: it calls resolve_value() on it.
        api_key=Secret.from_token(cfg.qdrant_api_key) if cfg.qdrant_api_key else None,
        index=collection_name,
        embedding_dim=cfg.llm_embed_dim,
        use_sparse_embeddings=True,
        sparse_idf=True,
        recreate_index=False,
        client_kwargs=connection_options(),
        # gRPC must stay disabled: chunks written before docling-haystack 3 hold docling's
        # binary_hash as a uint64, beyond protobuf's int64 ("Value out of range"). HTTP/REST
        # accepts arbitrary JSON ints.
        prefer_grpc=False,
    )

    # Open it now: Haystack creates a missing collection when its client is first used, and
    # that must not be minutes later, after embedding, when the collection may be gone.
    store._initialize_client()  # type: ignore[attr-defined]

    _store_cache[tenant_id] = store
    logger.info("Qdrant store ready: collection=%s", collection_name)
    return store


def delete_document_from_store(
    tenant_id: str,
    document_id: str,
    settings: Settings | None = None,
) -> int:
    """
    Delete a document's points; returns how many there were.

    Through the plain client, not the document store: a delete must not create a tenant's
    collection, and removing points from one with another schema is harmless and wanted
    (the document is being deleted either way).
    """
    client = qdrant_client(settings)
    name = tenant_collection_name(tenant_id)
    if not client.collection_exists(name):
        return 0
    of_document = qmodels.Filter(must=[_of_document(document_id)])
    found = client.count(name, count_filter=of_document, exact=True).count
    client.delete(name, points_selector=qmodels.FilterSelector(filter=of_document), wait=True)
    return found


def _of_document(document_id: str) -> qmodels.FieldCondition:
    return qmodels.FieldCondition(key="meta.document_id", match=qmodels.MatchValue(value=document_id))


def _of_run(attempt_id: str) -> qmodels.FieldCondition:
    return qmodels.FieldCondition(key="meta.attempt_id", match=qmodels.MatchValue(value=attempt_id))


def points_not_of_run(
    tenant_id: str,
    document_id: str,
    attempt_id: str,
    settings: Settings | None = None,
) -> list:
    """
    The ids of the document's points that run [attempt_id] did not write: those of other
    runs, and those from before runs were recorded.

    A list of ids, not a filter to delete by: the caller deletes them only after it has
    confirmed that the run is still the document's, and a filter evaluated then would also
    match the points of a run started in between.
    """
    client = qdrant_client(settings)
    name = tenant_collection_name(tenant_id)
    if not client.collection_exists(name):
        return []
    of_other_runs = qmodels.Filter(must=[_of_document(document_id)], must_not=[_of_run(attempt_id)])
    ids: list = []
    offset = None
    while True:
        points, offset = client.scroll(
            name, scroll_filter=of_other_runs, limit=_SCROLL_PAGE, offset=offset,
            with_payload=False, with_vectors=False,
        )
        ids.extend(p.id for p in points)
        if offset is None:
            return ids


def delete_points(tenant_id: str, ids: list, settings: Settings | None = None) -> None:
    """Delete points by id, in pages; ids already gone are ignored by Qdrant."""
    client = qdrant_client(settings)
    name = tenant_collection_name(tenant_id)
    for start in range(0, len(ids), _SCROLL_PAGE):
        client.delete(name, points_selector=qmodels.PointIdsList(points=ids[start:start + _SCROLL_PAGE]), wait=True)


def delete_run_points(
    tenant_id: str,
    document_id: str,
    attempt_id: str,
    settings: Settings | None = None,
) -> None:
    """
    Delete what run [attempt_id] wrote for the document. Safe at any time: no other run
    writes points with this attempt id.
    """
    client = qdrant_client(settings)
    name = tenant_collection_name(tenant_id)
    if not client.collection_exists(name):
        return
    of_this_run = qmodels.Filter(must=[_of_document(document_id), _of_run(attempt_id)])
    client.delete(name, points_selector=qmodels.FilterSelector(filter=of_this_run), wait=True)


def delete_tenant_from_store(
    tenant_id: str,
    settings: Settings | None = None,
) -> None:
    """Drop the entire Qdrant collection for a tenant."""
    collection_name = tenant_collection_name(tenant_id)
    try:
        qdrant_client(settings).delete_collection(collection_name)
        _store_cache.pop(tenant_id, None)
        logger.info("Deleted Qdrant collection: %s", collection_name)
    except Exception as e:
        logger.warning("Could not delete Qdrant collection %s: %s", collection_name, e)


def evict_store_cache(tenant_id: str) -> None:
    """Remove a tenant's store from the cache so the next call creates a fresh connection."""
    _store_cache.pop(tenant_id, None)


def invalidate_cache_for_tenant(
    tenant_id: str,
    settings: Settings | None = None,
    collection: str = "response_cache",
) -> dict:
    """
    Invalidate (delete) all cached responses for a tenant.

    Called after document deletion to prevent stale cache hits referencing
    deleted content. Thin wrapper around a direct Qdrant delete — no
    cross-service import required since qdrant-client is already a dependency.
    """
    client = qdrant_client(settings)

    collections = client.get_collections().collections
    if not any(c.name == collection for c in collections):
        return {"invalidated": False, "reason": "collection_not_exists"}

    client.delete(
        collection_name=collection,
        points_selector=qmodels.FilterSelector(
            filter=qmodels.Filter(
                must=[
                    qmodels.FieldCondition(
                        key="tenant_id",
                        match=qmodels.MatchValue(value=tenant_id),
                    )
                ]
            )
        ),
    )
    logger.info("Cache invalidated for tenant: %s", tenant_id)
    return {"invalidated": True, "tenant_id": tenant_id}
