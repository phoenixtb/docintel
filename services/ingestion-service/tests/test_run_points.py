"""
What a run writes to the vector store and what it removes, against a real Qdrant (the image
the compose stack runs) through the store the pipeline writes with. Requires Docker;
Testcontainers starts and removes the container.
"""

import uuid
from collections.abc import Iterator
from types import SimpleNamespace

import pytest
from haystack.dataclasses import Document, SparseEmbedding
from haystack.document_stores.types import DuplicatePolicy
from qdrant_client import QdrantClient
from testcontainers.core.container import DockerContainer
from testcontainers.core.wait_strategies import HttpWaitStrategy

from src import stores
from src.pipeline import ChunkIdentity
from src.stores import delete_points, delete_run_points, get_document_store, points_not_of_run

# Keep in sync with the qdrant service in docker-compose.yml (scripts/check-image-pins.sh).
QDRANT_IMAGE = "qdrant/qdrant:v1.16.3"
DIM = 8


@pytest.fixture(scope="module")
def settings() -> Iterator[SimpleNamespace]:
    container = (
        DockerContainer(QDRANT_IMAGE)
        .with_exposed_ports(6333)
        .waiting_for(HttpWaitStrategy(6333, "/readyz").for_status_code(200))
    )
    with container:
        yield SimpleNamespace(
            qdrant_url=f"http://{container.get_container_host_ip()}:{container.get_exposed_port(6333)}",
            qdrant_api_key=None,
            llm_embed_dim=DIM,
        )
    stores._client_for.cache_clear()
    stores._store_cache.clear()


@pytest.fixture
def tenant() -> str:
    return f"t{uuid.uuid4().hex[:12]}"


def _write(settings, tenant: str, document_id: str, attempt_id: str | None, count: int, text: str = "page") -> None:
    """[count] chunks as the pipeline writes them: enriched meta, ChunkIdentity, OVERWRITE."""
    meta = {"tenant_id": tenant, "document_id": document_id}
    if attempt_id is not None:
        meta["attempt_id"] = attempt_id
    chunks = [
        Document(
            content=f"{text} {i}", meta=dict(meta), embedding=[0.1] * DIM,
            sparse_embedding=SparseEmbedding(indices=[i + 1], values=[1.0]),
        )
        for i in range(count)
    ]
    if attempt_id is not None:
        chunks = ChunkIdentity().run(chunks, document_id=document_id, attempt_id=attempt_id)["documents"]
    get_document_store(tenant, settings).write_documents(chunks, policy=DuplicatePolicy.OVERWRITE)


def _points(settings, tenant: str) -> dict:
    """point id → (document_id, attempt_id, chunk_index) of every point of the tenant."""
    client: QdrantClient = stores.qdrant_client(settings)
    points, _ = client.scroll(stores.tenant_collection_name(tenant), limit=1000, with_payload=True)
    return {
        p.id: (p.payload["meta"]["document_id"], p.payload["meta"].get("attempt_id"), p.payload["meta"].get("chunk_index"))
        for p in points
    }


def test_a_run_delivered_twice_overwrites_its_own_points(settings, tenant) -> None:
    for _ in range(2):
        _write(settings, tenant, "doc-1", "run-1", 3)

    assert sorted(_points(settings, tenant).values()) == [("doc-1", "run-1", i) for i in range(3)]


def test_two_runs_of_a_document_and_two_documents_with_the_same_text_never_share_a_point(settings, tenant) -> None:
    _write(settings, tenant, "doc-1", "run-1", 2)
    _write(settings, tenant, "doc-1", "run-2", 2)
    _write(settings, tenant, "doc-2", "run-1", 2)

    assert len(_points(settings, tenant)) == 6


def test_the_points_a_run_did_not_write_are_those_of_other_runs_of_its_document_and_of_before_runs(
    settings, tenant,
) -> None:
    _write(settings, tenant, "doc-1", None, 2, text="written before runs were recorded")
    _write(settings, tenant, "doc-1", "run-1", 2, text="an earlier run")
    _write(settings, tenant, "doc-1", "run-2", 3)
    _write(settings, tenant, "doc-2", "run-1", 2, text="another document")

    stale = points_not_of_run(tenant, "doc-1", "run-2", settings)

    before = _points(settings, tenant)
    assert sorted((before[i] for i in stale), key=str) == sorted(
        [("doc-1", None, None)] * 2 + [("doc-1", "run-1", 0), ("doc-1", "run-1", 1)], key=str,
    )

    delete_points(tenant, stale, settings)

    assert sorted(_points(settings, tenant).values()) == (
        [("doc-1", "run-2", i) for i in range(3)] + [("doc-2", "run-1", i) for i in range(2)]
    )


def test_ids_listed_before_a_newer_run_wrote_do_not_touch_that_runs_points(settings, tenant) -> None:
    _write(settings, tenant, "doc-1", "run-1", 2)
    _write(settings, tenant, "doc-1", "run-2", 2)
    listed_by_run_2 = points_not_of_run(tenant, "doc-1", "run-2", settings)

    _write(settings, tenant, "doc-1", "run-3", 2)  # a reprocess, between the listing and the delete
    delete_points(tenant, listed_by_run_2, settings)

    assert sorted(_points(settings, tenant).values()) == (
        [("doc-1", "run-2", 0), ("doc-1", "run-2", 1), ("doc-1", "run-3", 0), ("doc-1", "run-3", 1)]
    )


def test_a_superseded_run_removes_its_own_points_and_no_others(settings, tenant) -> None:
    _write(settings, tenant, "doc-1", "run-1", 2)
    _write(settings, tenant, "doc-1", "run-2", 2)
    _write(settings, tenant, "doc-2", "run-1", 1)

    delete_run_points(tenant, "doc-1", "run-1", settings)

    assert sorted(_points(settings, tenant).values()) == [
        ("doc-1", "run-2", 0), ("doc-1", "run-2", 1), ("doc-2", "run-1", 0),
    ]


def test_a_tenant_without_a_collection_has_no_points_to_list_or_remove_and_gets_no_collection(settings, tenant) -> None:
    assert points_not_of_run(tenant, "doc-1", "run-1", settings) == []
    delete_run_points(tenant, "doc-1", "run-1", settings)

    assert not stores.qdrant_client(settings).collection_exists(stores.tenant_collection_name(tenant))
