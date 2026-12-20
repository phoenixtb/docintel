"""
rag-service's access to Qdrant.

rag-service reads a tenant's collection and never creates one: ingestion-service does, with
the schema of docs/contracts/vector-store.md. A collection that does not exist means the
tenant has no documents; one with another schema is an error, because Qdrant would answer a
query against it with worse results instead of failing.
"""

from functools import lru_cache

from docintel_common.vector_store import connection_options, verify_tenant_collection
from haystack.utils import Secret
from haystack_integrations.document_stores.qdrant import QdrantDocumentStore
from qdrant_client import QdrantClient

from .config import Settings, get_settings


def create_qdrant_client(settings: Settings | None = None) -> QdrantClient:
    cfg = settings or get_settings()
    return client_for(cfg.qdrant_url, cfg.qdrant_api_key)


@lru_cache(maxsize=4)
def client_for(url: str, api_key: str | None) -> QdrantClient:
    """
    The one place a plain QdrantClient is built, so every call carries the API key and no
    call is made on a connection Qdrant is about to close.
    """
    return QdrantClient(url=url, api_key=api_key, **connection_options())


def open_tenant_store(
    tenant_id: str, settings: Settings | None = None
) -> QdrantDocumentStore | None:
    """
    The document store of a tenant's collection, or None if the tenant has no collection yet.

    The collection is checked before Haystack opens it: Haystack would create a missing one
    itself, and accepts an existing one without the IDF modifier.

    :raises VectorSchemaMismatchError: the collection exists with another schema.
    """
    cfg = settings or get_settings()
    found = verify_tenant_collection(create_qdrant_client(cfg), tenant_id, cfg.qdrant_embedding_dim)
    if not found.exists:
        return None
    store = QdrantDocumentStore(
        url=cfg.qdrant_url,
        # The store takes a Secret, not a string: it calls resolve_value() on it.
        api_key=Secret.from_token(cfg.qdrant_api_key) if cfg.qdrant_api_key else None,
        index=found.name,
        embedding_dim=cfg.qdrant_embedding_dim,
        similarity="cosine",
        use_sparse_embeddings=True,
        sparse_idf=True,
        recreate_index=False,
        client_kwargs=connection_options(),
    )
    # Open it now, while the check above still holds: Haystack creates a missing collection
    # when its client is first used.
    store._initialize_client()
    return store
