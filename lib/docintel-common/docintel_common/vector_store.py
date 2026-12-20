"""
The schema of a tenant's vector collection, in code once.

A tenant's chunks live in one Qdrant collection, ``documents_<tenant>``. ingestion-service
writes it and rag-service queries it, so both must agree on vector names, size, distance and
the sparse vector's IDF modifier. Qdrant accepts a query against a collection without the
modifier and answers with term frequency instead of BM25: nothing fails, results get worse.
So the schema is created in one place (:func:`ensure_tenant_collection`, called by
ingestion-service only) and checked wherever a collection is opened
(:func:`verify_tenant_collection`, which never creates).

What is checked is what a reader and a writer must share. Index and storage tuning (HNSW,
quantization, on-disk) is set at creation and may be changed on a live collection without
breaking either side, so it is not compared.

The vector names are the ones ``qdrant-haystack`` uses for a store with sparse embeddings;
both services read and write through it.

Needs the ``qdrant`` extra.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import httpx  # qdrant-client's own HTTP library: its `limits` argument is one of httpx's
from qdrant_client import QdrantClient
from qdrant_client import models as qm
from qdrant_client.http.exceptions import UnexpectedResponse

DENSE_VECTOR = "text-dense"
SPARSE_VECTOR = "text-sparse"
TENANT_COLLECTION_PREFIX = "documents_"

# Qdrant closes a connection that was idle for about 5 s, and httpx keeps one for 5 s: a call
# made at that moment is written to a connection the server is closing and fails with "Server
# disconnected without sending a response". The client has to give up the connection first.
_IDLE_SECONDS = 2.0


def connection_options() -> dict[str, Any]:
    """
    Arguments every ``QdrantClient`` is built with, also the one inside Haystack's store
    (``client_kwargs``). The pool sizes are httpx's defaults, which naming limits would drop.
    """
    return {
        "limits": httpx.Limits(
            max_connections=100, max_keepalive_connections=20, keepalive_expiry=_IDLE_SECONDS
        )
    }


# Payload fields a query filters on. Missing ones are created, never reported: adding an
# index to a live collection breaks neither a reader nor a writer.
PAYLOAD_INDEXES: tuple[tuple[str, qm.PayloadSchemaType], ...] = (
    ("meta.document_id", qm.PayloadSchemaType.KEYWORD),
    ("meta.document_type", qm.PayloadSchemaType.KEYWORD),
    ("meta.classification", qm.PayloadSchemaType.KEYWORD),
    ("meta.allowed_roles", qm.PayloadSchemaType.KEYWORD),
    ("meta.allowed_users", qm.PayloadSchemaType.KEYWORD),
)


class VectorSchemaMismatchError(Exception):
    """A collection exists and is not what readers and writers agree on. Not retryable."""

    def __init__(self, collection: str, problems: list[str]) -> None:
        self.collection = collection
        self.problems = problems
        super().__init__(
            f"vector collection {collection} does not match the schema: " + "; ".join(problems)
        )

    def __reduce__(self) -> tuple[Any, tuple[str, list[str]]]:
        # Exception pickles its message only; this one is built from two arguments.
        return (type(self), (self.collection, self.problems))


@dataclass(frozen=True)
class TenantCollection:
    """What :func:`verify_tenant_collection` found."""

    name: str
    exists: bool


def tenant_collection_name(tenant_id: str) -> str:
    return f"{TENANT_COLLECTION_PREFIX}{tenant_id}"


def schema_problems(info: Any, embedding_dim: int) -> list[str]:
    """
    How a collection (``QdrantClient.get_collection``) differs from the schema; empty if it
    conforms. Every difference is listed, so an operator sees all of them at once.
    """
    problems: list[str] = []
    params = info.config.params

    vectors = params.vectors
    if not isinstance(vectors, dict) or DENSE_VECTOR not in vectors:
        if isinstance(vectors, dict):
            found: Any = sorted(vectors)
        else:
            found = "an unnamed vector" if vectors is not None else "no dense vector"
        problems.append(f"dense vector {DENSE_VECTOR!r} missing (found {found})")
    else:
        dense = vectors[DENSE_VECTOR]
        if dense.size != embedding_dim:
            problems.append(f"dense vector size is {dense.size}, expected {embedding_dim}")
        if dense.distance != qm.Distance.COSINE:
            problems.append(f"dense vector distance is {dense.distance.value}, expected Cosine")

    sparse = params.sparse_vectors or {}
    if SPARSE_VECTOR not in sparse:
        problems.append(f"sparse vector {SPARSE_VECTOR!r} missing (found {sorted(sparse)})")
    elif sparse[SPARSE_VECTOR].modifier != qm.Modifier.IDF:
        problems.append(
            f"sparse vector {SPARSE_VECTOR!r} has no IDF modifier: "
            "BM25 would rank by term frequency"
        )

    return problems


def verify_tenant_collection(
    client: QdrantClient, tenant_id: str, embedding_dim: int
) -> TenantCollection:
    """
    Check a tenant's collection without changing anything. A collection that does not exist
    is reported, not created: the tenant has no documents yet.

    :raises VectorSchemaMismatchError: it exists and does not conform.
    """
    name = tenant_collection_name(tenant_id)
    if not client.collection_exists(name):
        return TenantCollection(name, exists=False)
    problems = schema_problems(client.get_collection(name), embedding_dim)
    if problems:
        raise VectorSchemaMismatchError(name, problems)
    return TenantCollection(name, exists=True)


def ensure_tenant_collection(
    client: QdrantClient, tenant_id: str, embedding_dim: int
) -> TenantCollection:
    """
    Create a tenant's collection if it does not exist, check it if it does, and add the
    payload indexes it lacks. The one place a tenant collection is created.

    :raises VectorSchemaMismatchError: it exists and does not conform. It is left as it is:
        re-creating it would drop the tenant's vectors, which is an operator's decision.
    """
    name = tenant_collection_name(tenant_id)
    if not client.collection_exists(name):
        try:
            client.create_collection(
                collection_name=name,
                vectors_config={
                    DENSE_VECTOR: qm.VectorParams(size=embedding_dim, distance=qm.Distance.COSINE)
                },
                sparse_vectors_config={
                    SPARSE_VECTOR: qm.SparseVectorParams(
                        index=qm.SparseIndexParams(), modifier=qm.Modifier.IDF
                    )
                },
                hnsw_config=qm.HnswConfigDiff(m=16, ef_construct=100),
                on_disk_payload=True,
                # int8 instead of float32: about a quarter of the memory.
                quantization_config=qm.ScalarQuantization(
                    scalar=qm.ScalarQuantizationConfig(
                        type=qm.ScalarType.INT8, quantile=0.99, always_ram=True
                    )
                ),
            )
        except UnexpectedResponse as e:
            # Another worker created it between the check and the call: verified below.
            if e.status_code != 409:
                raise
    info = client.get_collection(name)
    problems = schema_problems(info, embedding_dim)
    if problems:
        raise VectorSchemaMismatchError(name, problems)
    indexed = set((info.payload_schema or {}).keys())
    for field, schema in PAYLOAD_INDEXES:
        if field not in indexed:
            client.create_payload_index(collection_name=name, field_name=field, field_schema=schema)
    return TenantCollection(name, exists=True)


def tenant_collections(client: QdrantClient) -> list[str]:
    """Names of every tenant collection, sorted."""
    return sorted(
        c.name
        for c in client.get_collections().collections
        if c.name.startswith(TENANT_COLLECTION_PREFIX)
    )


def tenant_collection_problems(client: QdrantClient, embedding_dim: int) -> dict[str, list[str]]:
    """Every tenant collection → its differences from the schema (empty: it conforms)."""
    return {
        name: schema_problems(client.get_collection(name), embedding_dim)
        for name in tenant_collections(client)
    }


def recreate_tenant_collection(client: QdrantClient, tenant_id: str, embedding_dim: int) -> int:
    """
    Replace a tenant's non-conforming collection by an empty conforming one. An operator's
    action: the tenant's vectors are gone and its documents have to be reprocessed.

    :returns: the number of points that were dropped.
    :raises ValueError: the collection does not exist or already conforms; nothing is deleted.
    """
    name = tenant_collection_name(tenant_id)
    if not client.collection_exists(name):
        raise ValueError(f"{name} does not exist")
    if not schema_problems(client.get_collection(name), embedding_dim):
        raise ValueError(f"{name} conforms; nothing to re-create")
    dropped = client.count(name, exact=True).count
    client.delete_collection(name)
    ensure_tenant_collection(client, tenant_id, embedding_dim)
    return dropped
