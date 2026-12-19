"""
docintel_common.vector_store against a real Qdrant (the image the compose stack runs): the
conformance test of docs/contracts/vector-store.md. Requires Docker; Testcontainers starts
and removes the container, so no infrastructure has to be running beforehand.
"""

import uuid
from collections.abc import Iterator

import pytest
from qdrant_client import QdrantClient
from qdrant_client import models as qm
from testcontainers.core.container import DockerContainer
from testcontainers.core.wait_strategies import HttpWaitStrategy

from docintel_common.vector_store import (
    DENSE_VECTOR,
    PAYLOAD_INDEXES,
    SPARSE_VECTOR,
    VectorSchemaMismatchError,
    ensure_tenant_collection,
    recreate_tenant_collection,
    tenant_collection_name,
    tenant_collection_problems,
    tenant_collections,
    verify_tenant_collection,
)

# Keep in sync with the qdrant service in docker-compose.yml
# (enforced by scripts/check-image-pins.sh).
QDRANT_IMAGE = "qdrant/qdrant:v1.16.3"
DIM = 8


@pytest.fixture(scope="module")
def client() -> Iterator[QdrantClient]:
    container = (
        DockerContainer(QDRANT_IMAGE)
        .with_exposed_ports(6333)
        .waiting_for(HttpWaitStrategy(6333, "/readyz").for_status_code(200))
    )
    with container:
        yield QdrantClient(
            url=f"http://{container.get_container_host_ip()}:{container.get_exposed_port(6333)}"
        )


@pytest.fixture
def tenant() -> str:
    return f"t{uuid.uuid4().hex[:12]}"


def _create(client: QdrantClient, tenant: str, *, vectors, sparse) -> None:
    client.create_collection(
        collection_name=tenant_collection_name(tenant),
        vectors_config=vectors,
        sparse_vectors_config=sparse,
    )


def _dense(
    size: int = DIM, distance: qm.Distance = qm.Distance.COSINE
) -> dict[str, qm.VectorParams]:
    return {DENSE_VECTOR: qm.VectorParams(size=size, distance=distance)}


def _sparse(modifier: qm.Modifier | None = qm.Modifier.IDF) -> dict[str, qm.SparseVectorParams]:
    return {SPARSE_VECTOR: qm.SparseVectorParams(modifier=modifier)}


def test_a_created_collection_has_the_contract_schema(client: QdrantClient, tenant: str) -> None:
    created = ensure_tenant_collection(client, tenant, DIM)

    info = client.get_collection(created.name)
    dense = info.config.params.vectors[DENSE_VECTOR]
    assert created.name == f"documents_{tenant}"
    assert (dense.size, dense.distance) == (DIM, qm.Distance.COSINE)
    assert info.config.params.sparse_vectors[SPARSE_VECTOR].modifier == qm.Modifier.IDF
    assert set(info.payload_schema) == {field for field, _ in PAYLOAD_INDEXES}
    assert info.payload_schema["meta.classification"].data_type == qm.PayloadSchemaType.KEYWORD


def test_ensuring_twice_changes_nothing_and_keeps_the_points(
    client: QdrantClient, tenant: str
) -> None:
    name = ensure_tenant_collection(client, tenant, DIM).name
    client.upsert(
        name, [qm.PointStruct(id=1, vector={DENSE_VECTOR: [0.1] * DIM}, payload={})], wait=True
    )

    assert ensure_tenant_collection(client, tenant, DIM).exists

    assert client.count(name, exact=True).count == 1


def test_verifying_a_missing_collection_reports_it_and_creates_nothing(
    client: QdrantClient, tenant: str
) -> None:
    found = verify_tenant_collection(client, tenant, DIM)

    assert not found.exists
    assert not client.collection_exists(found.name)


def test_a_conforming_collection_verifies(client: QdrantClient, tenant: str) -> None:
    ensure_tenant_collection(client, tenant, DIM)

    assert verify_tenant_collection(client, tenant, DIM).exists


def test_a_collection_without_the_idf_modifier_is_refused_by_both_and_left_alone(
    client: QdrantClient, tenant: str
) -> None:
    _create(client, tenant, vectors=_dense(), sparse=_sparse(modifier=None))

    for check in (verify_tenant_collection, ensure_tenant_collection):
        with pytest.raises(VectorSchemaMismatchError) as refused:
            check(client, tenant, DIM)
        assert "IDF" in str(refused.value)
    info = client.get_collection(tenant_collection_name(tenant))
    assert info.config.params.sparse_vectors[SPARSE_VECTOR].modifier is None
    assert not info.payload_schema, "a refused collection gets no indexes either"


def test_every_difference_is_listed(client: QdrantClient, tenant: str) -> None:
    # What admin-service used to create: an unnamed dense vector and a sparse one called "sparse".
    _create(
        client,
        tenant,
        vectors=qm.VectorParams(size=DIM, distance=qm.Distance.COSINE),
        sparse={"sparse": qm.SparseVectorParams()},
    )

    with pytest.raises(VectorSchemaMismatchError) as refused:
        verify_tenant_collection(client, tenant, DIM)

    assert len(refused.value.problems) == 2
    assert "text-dense" in refused.value.problems[0]
    assert "text-sparse" in refused.value.problems[1]


def test_another_size_or_distance_is_refused(client: QdrantClient, tenant: str) -> None:
    _create(
        client, tenant, vectors=_dense(size=DIM + 1, distance=qm.Distance.DOT), sparse=_sparse()
    )

    with pytest.raises(VectorSchemaMismatchError) as refused:
        verify_tenant_collection(client, tenant, DIM)

    assert refused.value.problems == [
        f"dense vector size is {DIM + 1}, expected {DIM}",
        "dense vector distance is Dot, expected Cosine",
    ]


def test_missing_indexes_are_added_to_a_conforming_collection(
    client: QdrantClient, tenant: str
) -> None:
    _create(client, tenant, vectors=_dense(), sparse=_sparse())

    ensure_tenant_collection(client, tenant, DIM)

    assert set(client.get_collection(tenant_collection_name(tenant)).payload_schema) == {
        f for f, _ in PAYLOAD_INDEXES
    }


def test_tenant_collections_lists_only_tenant_collections(
    client: QdrantClient, tenant: str
) -> None:
    ensure_tenant_collection(client, tenant, DIM)
    client.create_collection(
        "response_cache", vectors_config=qm.VectorParams(size=DIM, distance=qm.Distance.COSINE)
    )

    names = tenant_collections(client)

    assert tenant_collection_name(tenant) in names
    assert "response_cache" not in names


def test_the_check_names_each_tenant_collection_and_its_differences(
    client: QdrantClient, tenant: str
) -> None:
    other = f"t{uuid.uuid4().hex[:12]}"
    ensure_tenant_collection(client, tenant, DIM)
    _create(client, other, vectors=_dense(), sparse=_sparse(modifier=None))

    found = tenant_collection_problems(client, DIM)

    assert found[tenant_collection_name(tenant)] == []
    assert len(found[tenant_collection_name(other)]) == 1


def test_recreating_replaces_a_non_conforming_collection_by_an_empty_conforming_one(
    client: QdrantClient, tenant: str
) -> None:
    name = tenant_collection_name(tenant)
    _create(client, tenant, vectors=_dense(), sparse=_sparse(modifier=None))
    client.upsert(
        name,
        [qm.PointStruct(id=i, vector={DENSE_VECTOR: [0.1] * DIM}, payload={}) for i in (1, 2)],
        wait=True,
    )

    assert recreate_tenant_collection(client, tenant, DIM) == 2

    assert verify_tenant_collection(client, tenant, DIM).exists
    assert client.count(name, exact=True).count == 0


def test_recreating_refuses_a_conforming_or_missing_collection_and_deletes_nothing(
    client: QdrantClient, tenant: str
) -> None:
    with pytest.raises(ValueError, match="does not exist"):
        recreate_tenant_collection(client, tenant, DIM)
    name = ensure_tenant_collection(client, tenant, DIM).name
    client.upsert(
        name, [qm.PointStruct(id=1, vector={DENSE_VECTOR: [0.1] * DIM}, payload={})], wait=True
    )

    with pytest.raises(ValueError, match="conforms"):
        recreate_tenant_collection(client, tenant, DIM)

    assert client.count(name, exact=True).count == 1


def test_losing_the_race_to_create_is_not_an_error(client: QdrantClient, tenant: str) -> None:
    # Another worker creates the collection between this one's check and its create call.
    exists = client.collection_exists

    def says_missing_once(name: str) -> bool:
        client.collection_exists = exists  # type: ignore[method-assign]
        ensure_tenant_collection(client, tenant, DIM)
        return False

    client.collection_exists = says_missing_once  # type: ignore[method-assign]
    try:
        assert ensure_tenant_collection(client, tenant, DIM).exists
    finally:
        client.collection_exists = exists  # type: ignore[method-assign]


def test_the_refusal_survives_pickling() -> None:
    import pickle

    refusal = VectorSchemaMismatchError("documents_t", ["one", "two"])

    copy = pickle.loads(pickle.dumps(refusal))

    assert (copy.collection, copy.problems, str(copy)) == (
        "documents_t",
        ["one", "two"],
        str(refusal),
    )


def test_a_collection_with_no_dense_vector_is_described_as_such(
    client: QdrantClient, tenant: str
) -> None:
    client.create_collection(
        tenant_collection_name(tenant), vectors_config={}, sparse_vectors_config=_sparse()
    )

    with pytest.raises(VectorSchemaMismatchError) as refused:
        verify_tenant_collection(client, tenant, DIM)

    assert "missing" in refused.value.problems[0]
    assert "unnamed" not in refused.value.problems[0] or "[]" in refused.value.problems[0]
