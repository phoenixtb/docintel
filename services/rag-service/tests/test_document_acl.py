"""
The read rule of docs/contracts/document-acl.md on the three places a query applies it:
the retrieval filter (Qdrant), the chunk decision (OPA) and the response cache.

docintel_common.security.acl_permits is the rule in Python and the oracle here: the Qdrant
filter and the OPA policy must agree with it on every pairing of a reader and an ACL below.
"""

import itertools
import json
import uuid
from collections.abc import Generator
from pathlib import Path
from typing import Any

import httpx
import pytest
from docintel_common.security import Classification, UserContext, acl_permits
from haystack import Document
from haystack.dataclasses import SparseEmbedding

# Keep in sync with the opa service in docker-compose.yml (scripts/check-image-pins.sh).
OPA_IMAGE = "openpolicyagent/opa:0.70.0-static"
POLICY_DIR = Path(__file__).resolve().parents[3] / "config" / "opa" / "policies"

TENANT = "acme"


def reader(
    clearance: str | None,
    role: str = "tenant_user",
    user_id: str = "u1",
    permissions: tuple[str, ...] = ("query:execute",),
) -> UserContext:
    return UserContext(
        user_id=user_id,
        org_id=TENANT,
        tenant_id=TENANT,
        role=role,
        roles=list(permissions),
        clearance=Classification(clearance) if clearance else None,
    )


READERS: list[UserContext] = [
    reader(None),
    reader("public"),
    reader("internal", "tenant_user", "u1"),
    reader("internal", "tenant_user", "u7"),
    reader("confidential", "tenant_admin", "u2"),
    reader("restricted", "platform_admin", "u3"),
    reader("internal", "", ""),
    # Holds a permission spelt like a role: a list of roles must not admit it.
    reader("internal", "tenant_user", "u5", permissions=("tenant_admin", "query:execute")),
]

# Every classification with every shape of the two lists, then the chunks ingested
# before ACLs existed (no fields, null fields).
ACLS: list[dict[str, Any]] = [
    {"classification": c, "allowed_roles": roles, "allowed_users": users}
    for c, roles, users in itertools.product(
        ["public", "internal", "confidential", "restricted"],
        [[], ["tenant_admin"], ["tenant_user", "tenant_admin"]],
        [[], ["u7"], ["u1", "u2"]],
    )
] + [
    {},
    {"classification": None, "allowed_roles": None, "allowed_users": None},
    {"allowed_users": ["u7"]},
    # Lists a permission every reader holds: it is no role, so it admits nobody.
    {"classification": "internal", "allowed_roles": ["query:execute"], "allowed_users": []},
]

# Payloads ingestion never writes. Qdrant's matching is looser than the rule for some of
# them, so the retrieval filter is not held to them; the decision after it is.
MALFORMED: list[dict[str, Any]] = [
    {"classification": "secret"},
    {"classification": []},
    {"classification": ["public", "restricted"]},
    {"classification": "internal", "allowed_roles": "tenant_user"},
    {"classification": "internal", "allowed_roles": 0, "allowed_users": False},
    {"classification": "internal", "allowed_users": {"u1": True}},
    # One list well formed and naming the reader, the other not a list.
    {"classification": "internal", "allowed_roles": ["tenant_user"], "allowed_users": 0},
    {"classification": "internal", "allowed_roles": "x", "allowed_users": ["u1"]},
    {"classification": "internal", "allowed_roles": ["tenant_user"], "allowed_users": {}},
]


SPARSE = SparseEmbedding(indices=[7], values=[1.0])


def chunk(index: int, acl: dict[str, Any], dim: int = 4) -> Document:
    return Document(
        id=str(uuid.UUID(int=index + 1)),
        content=f"chunk {index}",
        embedding=[0.1] * dim,
        sparse_embedding=SPARSE,
        meta={"document_id": f"d{index}", "acl_index": index, **acl},
    )


def expected(user: UserContext) -> set[int]:
    return {i for i, acl in enumerate(ACLS) if acl_permits(user, acl)}


def label(user: UserContext) -> str:
    clearance = user.clearance.value if user.clearance else "none"
    return f"{clearance}/{user.role or '-'}/{user.user_id or '-'}/{len(user.roles)}"


def test_the_matrix_is_not_vacuous():
    # Each reader is refused something, and all but the one without clearance read something.
    for user in READERS:
        allowed = expected(user)
        assert len(allowed) < len(ACLS)
        assert bool(allowed) is (user.clearance is not None)


# ---------------------------------------------------------------------------
# Retrieval filter (Qdrant)
# ---------------------------------------------------------------------------


@pytest.fixture
def acl_tenant(qdrant_settings) -> str:
    """A tenant collection holding one chunk per entry of ACLS."""
    from docintel_common.vector_store import ensure_tenant_collection

    from src.stores import create_qdrant_client, open_tenant_store

    tenant = f"t{uuid.uuid4().hex[:12]}"
    dim = qdrant_settings.qdrant_embedding_dim
    ensure_tenant_collection(create_qdrant_client(qdrant_settings), tenant, dim)
    open_tenant_store(tenant, qdrant_settings).write_documents(
        [chunk(i, acl, dim) for i, acl in enumerate(ACLS)]
    )
    return tenant


@pytest.mark.integration
@pytest.mark.parametrize("hybrid", [False, True], ids=["dense", "hybrid"])
@pytest.mark.parametrize("user", READERS, ids=label)
def test_retrieval_returns_exactly_the_chunks_the_rule_lets_the_reader_read(
    user, hybrid, acl_tenant, qdrant_settings
):
    from src.components.retrieval import SecureRetriever

    retriever = SecureRetriever(settings=qdrant_settings, top_k=len(ACLS), use_hybrid=hybrid)

    result = retriever.run(
        query_embedding=[0.1] * qdrant_settings.qdrant_embedding_dim,
        query_sparse_embedding=SPARSE if hybrid else None,
        tenant_id=acl_tenant,
        user_context=user,
    )

    found = {d.meta["acl_index"] for d in result["documents"]}
    readable = expected(user)
    assert result["retrieval_mode"] == ("hybrid" if hybrid else "dense")
    if hybrid:
        # Each branch of a hybrid query hands on rag_hybrid_prefetch_limit chunks whatever
        # top_k is: never an unreadable chunk, and every readable one only when there are no
        # more than that.
        assert found <= readable
        assert len(found) >= min(len(readable), qdrant_settings.rag_hybrid_prefetch_limit)
    else:
        assert found == readable


@pytest.mark.integration
def test_unreadable_chunks_do_not_use_up_the_candidates(qdrant_settings):
    """The rule is part of the search: the top k are the best the reader may read."""
    from docintel_common.vector_store import ensure_tenant_collection

    from src.components.retrieval import SecureRetriever
    from src.stores import create_qdrant_client, open_tenant_store

    tenant = f"t{uuid.uuid4().hex[:12]}"
    dim = qdrant_settings.qdrant_embedding_dim
    near, far = [1.0] + [0.0] * (dim - 1), [0.6, 0.8] + [0.0] * (dim - 2)
    ensure_tenant_collection(create_qdrant_client(qdrant_settings), tenant, dim)
    docs = [
        Document(content=f"secret {i}", embedding=near, meta={"classification": "confidential"})
        for i in range(5)
    ] + [
        Document(content=f"open {i}", embedding=far, meta={"classification": "internal"})
        for i in range(2)
    ]
    open_tenant_store(tenant, qdrant_settings).write_documents(docs)

    found = SecureRetriever(settings=qdrant_settings, top_k=2, use_hybrid=False).run(
        query_embedding=near, tenant_id=tenant, user_context=reader("internal")
    )["documents"]

    assert sorted(d.content for d in found) == ["open 0", "open 1"]


@pytest.mark.integration
def test_the_domain_filter_narrows_the_readable_chunks_and_never_widens_them(qdrant_settings):
    from docintel_common.vector_store import ensure_tenant_collection

    from src.components.retrieval import SecureRetriever
    from src.stores import create_qdrant_client, open_tenant_store

    tenant = f"t{uuid.uuid4().hex[:12]}"
    dim = qdrant_settings.qdrant_embedding_dim
    ensure_tenant_collection(create_qdrant_client(qdrant_settings), tenant, dim)
    open_tenant_store(tenant, qdrant_settings).write_documents(
        [
            Document(content="hr open", embedding=[0.1] * dim, meta={"document_type": "hr_policy"}),
            Document(
                content="hr secret",
                embedding=[0.1] * dim,
                meta={"document_type": "hr_policy", "classification": "confidential"},
            ),
            Document(content="tech open", embedding=[0.1] * dim, meta={"document_type": "technical"}),
        ]
    )

    found = SecureRetriever(settings=qdrant_settings, use_hybrid=False).run(
        query_embedding=[0.1] * dim,
        tenant_id=tenant,
        user_context=reader("internal"),
        domain_filter={"key": "document_type", "match": {"value": "hr_policy"}},
    )["documents"]

    assert [d.content for d in found] == ["hr open"]


@pytest.mark.unit
def test_a_reader_without_clearance_is_answered_without_asking_qdrant(monkeypatch):
    from src.components import retrieval

    def no_store(*args, **kwargs):
        raise AssertionError("Qdrant must not be asked")

    monkeypatch.setattr(retrieval, "_get_tenant_retrievers", no_store)

    result = retrieval.SecureRetriever(top_k=5, use_hybrid=False).run(
        query_embedding=[0.1] * 4, tenant_id=TENANT, user_context=reader(None)
    )

    assert result["documents"] == []


# ---------------------------------------------------------------------------
# Chunk decision (OPA)
# ---------------------------------------------------------------------------


def validator_answering(handler):
    from src.components.opa import OpaChunkValidator

    validator = OpaChunkValidator(opa_url="http://opa.test:8181")
    validator._client = httpx.Client(transport=httpx.MockTransport(handler))
    return validator


@pytest.mark.unit
def test_all_chunks_of_a_query_are_decided_in_one_request():
    requests: list[httpx.Request] = []

    def opa(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(200, json={"result": [2, 0]})

    docs = [
        chunk(0, {"classification": "internal", "allowed_roles": [], "allowed_users": []}),
        chunk(1, {"classification": "confidential", "allowed_roles": ["tenant_admin"]}),
        chunk(2, {}),
    ]

    kept = validator_answering(opa).run(documents=docs, user_context=reader("internal"))

    assert [d.id for d in kept["documents"]] == [docs[0].id, docs[2].id]
    assert len(requests) == 1
    assert requests[0].url.path == "/v1/data/docintel/chunk/allowed"
    assert json.loads(requests[0].content) == {
        "input": {
            "user": {"user_id": "u1", "role": "tenant_user", "clearance": "internal"},
            "chunks": [
                {"classification": "internal", "allowed_roles": [], "allowed_users": []},
                {
                    "classification": "confidential",
                    "allowed_roles": ["tenant_admin"],
                    "allowed_users": None,
                },
                {"classification": None, "allowed_roles": None, "allowed_users": None},
            ],
        }
    }


@pytest.mark.unit
def test_the_decision_is_asked_with_the_coarse_role_and_never_the_permissions():
    seen: dict[str, Any] = {}

    def opa(request: httpx.Request) -> httpx.Response:
        seen.update(json.loads(request.content)["input"]["user"])
        return httpx.Response(200, json={"result": []})

    validator_answering(opa).run(documents=[chunk(0, {})], user_context=reader(None, "tenant_admin"))

    assert seen == {"user_id": "u1", "role": "tenant_admin", "clearance": None}


@pytest.mark.unit
def test_no_chunks_means_no_request():
    def opa(request: httpx.Request) -> httpx.Response:
        raise AssertionError("OPA must not be asked about nothing")

    assert validator_answering(opa).run(documents=[], user_context=reader("internal")) == {
        "documents": []
    }


@pytest.mark.unit
@pytest.mark.parametrize(
    "body",
    [
        {},  # the policy is not loaded
        {"result": True},
        {"result": {"0": True}},
        {"result": [0, 3]},  # an index that was not asked about
        {"result": [-1]},
        {"result": [True]},
        {"result": ["0"]},
        [0],
    ],
)
def test_an_answer_that_is_not_a_decision_fails_the_check(body):
    from src.components.opa import AccessDecisionError

    validator = validator_answering(lambda request: httpx.Response(200, json=body))

    with pytest.raises(AccessDecisionError):
        validator.run(documents=[chunk(i, {}) for i in range(3)], user_context=reader("internal"))


@pytest.mark.unit
def test_an_opa_that_fails_or_cannot_be_reached_fails_the_check():
    def refused(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("refused")

    with pytest.raises(httpx.HTTPStatusError):
        validator_answering(lambda request: httpx.Response(500)).run(
            documents=[chunk(0, {})], user_context=reader("internal")
        )
    with pytest.raises(httpx.ConnectError):
        validator_answering(refused).run(documents=[chunk(0, {})], user_context=reader("internal"))


@pytest.fixture(scope="module")
def opa_url() -> Generator[str, None, None]:
    """A real OPA serving the policies the compose stack mounts."""
    from testcontainers.core.container import DockerContainer
    from testcontainers.core.wait_strategies import HttpWaitStrategy

    container = (
        DockerContainer(OPA_IMAGE)
        .with_command("run --server --addr=0.0.0.0:8181 /policies")
        .with_volume_mapping(str(POLICY_DIR), "/policies", "ro")
        .with_exposed_ports(8181)
        .waiting_for(HttpWaitStrategy(8181, "/health").for_status_code(200))
    )
    with container:
        yield f"http://{container.get_container_host_ip()}:{container.get_exposed_port(8181)}"


@pytest.mark.integration
@pytest.mark.parametrize("user", READERS, ids=label)
def test_the_policy_opa_serves_keeps_exactly_the_chunks_the_rule_lets_the_reader_read(
    user, opa_url
):
    from src.components.opa import OpaChunkValidator

    docs = [chunk(i, acl) for i, acl in enumerate(ACLS)]

    kept = OpaChunkValidator(opa_url=opa_url, timeout_s=5.0).run(documents=docs, user_context=user)

    assert {d.meta["acl_index"] for d in kept["documents"]} == expected(user)


@pytest.mark.integration
@pytest.mark.parametrize("user", READERS, ids=label)
def test_a_chunk_with_an_acl_the_contract_does_not_write_is_denied_whoever_asks(user, opa_url):
    from src.components.opa import OpaChunkValidator

    docs = [chunk(i, acl) for i, acl in enumerate(MALFORMED)]

    kept = OpaChunkValidator(opa_url=opa_url, timeout_s=5.0).run(documents=docs, user_context=user)

    assert kept["documents"] == []
    assert not any(acl_permits(user, acl) for acl in MALFORMED)


# ---------------------------------------------------------------------------
# Response cache
# ---------------------------------------------------------------------------

DIM = 8
QUESTION = [0.5] * DIM


@pytest.fixture
def cache(qdrant_settings):
    from src.components.cache import SemanticCacheChecker, SemanticCacheWriter

    collection = f"cache_acl_{uuid.uuid4().hex[:8]}"
    args = {
        "qdrant_url": qdrant_settings.qdrant_url,
        "qdrant_api_key": qdrant_settings.qdrant_api_key,
        "collection": collection,
    }
    checker = SemanticCacheChecker(embedding_dim=DIM, threshold=0.9, **args)
    return checker, SemanticCacheWriter(**args)


def write(
    writer, asker: UserContext, acls: list[dict[str, Any]], answer: str = "42", document_type: str | None = None
) -> dict:
    return writer.run(
        query="what is the bonus pool?",
        query_embedding=QUESTION,
        response=answer,
        sources=[{"filename": "bonus.pdf"}],
        tenant_id=asker.tenant_id,
        user_context=asker,
        documents=[chunk(i, acl) for i, acl in enumerate(acls)],
        document_type=document_type,
    )


def hit(checker, user: UserContext, document_type: str | None = None) -> bool:
    result = checker.run(
        query_embedding=QUESTION, tenant_id=user.tenant_id, user_context=user, document_type=document_type
    )
    return result["cache_hit"]


@pytest.mark.integration
def test_an_answer_is_served_to_a_reader_of_the_same_role_and_clearance(cache):
    checker, writer = cache
    write(writer, reader("internal", "tenant_user", "u1"), [{"classification": "internal"}, {}])

    result = checker.run(
        query_embedding=QUESTION,
        tenant_id=TENANT,
        user_context=reader("internal", "tenant_user", "u7"),
        document_type=None,
    )

    assert result["cache_hit"] is True
    assert result["cached_response"] == "42"
    assert result["cached_sources"] == [{"filename": "bonus.pdf"}]


@pytest.mark.integration
def test_an_answer_built_from_a_confidential_document_is_not_served_below_that_clearance(cache):
    checker, writer = cache
    write(
        writer,
        reader("confidential", "tenant_admin", "u2"),
        [{"classification": "internal"}, {"classification": "confidential"}],
    )

    assert not hit(checker, reader("internal", "tenant_user", "u1"))
    assert hit(checker, reader("confidential", "tenant_admin", "u9"))


@pytest.mark.integration
def test_an_answer_for_a_higher_clearance_is_not_served_even_when_built_from_open_documents(cache):
    # The admin's answer says what the admin's documents say; a tenant user may be
    # entitled to fewer of them, so the admin's answer is not the user's answer.
    checker, writer = cache
    write(writer, reader("confidential", "tenant_admin", "u2"), [{"classification": "internal"}])

    assert not hit(checker, reader("internal", "tenant_user", "u1"))


@pytest.mark.integration
def test_an_answer_built_from_a_document_that_names_a_user_is_not_served_to_another(cache):
    checker, writer = cache
    write(
        writer,
        reader("internal", "tenant_user", "u7"),
        [{"classification": "internal", "allowed_roles": [], "allowed_users": ["u7"]}],
    )

    assert not hit(checker, reader("internal", "tenant_user", "u1"))
    assert hit(checker, reader("internal", "tenant_user", "u7"))


@pytest.mark.integration
def test_an_answer_is_not_served_to_another_tenant(cache):
    checker, writer = cache
    write(writer, reader("internal"), [{}])
    other = reader("internal").model_copy(update={"tenant_id": "globex", "org_id": "globex"})

    assert not hit(checker, other)


@pytest.mark.integration
@pytest.mark.parametrize("searched", ["contracts", None])
def test_an_answer_is_served_only_to_a_question_about_the_same_document_type(cache, searched):
    checker, writer = cache
    user = reader("internal")
    write(writer, user, [{}], document_type=searched)

    assert [t for t in ("contracts", "technical", None) if hit(checker, user, t)] == [searched]


@pytest.mark.integration
def test_an_entry_written_before_the_document_type_was_recorded_is_never_served(cache):
    checker, writer = cache
    user = reader("internal")
    write(writer, user, [{}])
    checker.client.delete_payload(checker.collection, keys=["searched_type"], points=_all_points(checker), wait=True)

    assert not hit(checker, user)
    assert not hit(checker, user, "contracts")


def _all_points(checker) -> list:
    return [point.id for point in checker.client.scroll(checker.collection)[0]]


@pytest.mark.integration
def test_an_entry_written_before_the_acl_fields_is_never_served(cache):
    from qdrant_client import models

    checker, _ = cache
    old = {
        "query": "q",
        "response": "old",
        "sources": [],
        "tenant_id": TENANT,
        "max_classification": "internal",
        "max_classification_level": 1,
        "required_roles": [],
    }
    # The second has the reader fields and no ACL list: also not servable.
    half = {**old, "reader_role": "tenant_user", "reader_clearance": "internal", "searched_type": "all"}
    checker.client.upsert(
        collection_name=checker.collection,
        points=[
            models.PointStruct(id=str(uuid.uuid4()), vector=QUESTION, payload=payload)
            for payload in (old, half)
        ],
    )

    for user in READERS:
        assert not hit(checker, user)


@pytest.mark.integration
def test_a_caller_without_clearance_neither_writes_nor_reads_the_cache(cache):
    checker, writer = cache

    assert write(writer, reader(None), []) == {"cached": False}
    assert checker.client.count(checker.collection).count == 0

    write(writer, reader("internal"), [])
    assert not hit(checker, reader(None))


@pytest.mark.unit
def test_the_acls_of_an_answer_are_those_of_its_chunks_once_each():
    from src.components.cache import answer_acls

    open_acl = {"classification": "internal", "allowed_roles": [], "allowed_users": []}
    named = {"classification": "internal", "allowed_roles": [], "allowed_users": ["u7"]}

    acls = answer_acls([chunk(0, open_acl), chunk(1, open_acl), chunk(2, named), chunk(3, {})])

    assert acls == [
        open_acl,
        named,
        {"classification": None, "allowed_roles": None, "allowed_users": None},
    ]
