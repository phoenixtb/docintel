"""
Component Tests
===============

Unit tests for individual RAG components.
"""

import pytest
import sys
from pathlib import Path


# ---------------------------------------------------------------------------
# Load model defaults from config/defaults.env (single source of truth)
# ---------------------------------------------------------------------------
def _load_defaults_env() -> dict[str, str]:
    defaults_path = Path(__file__).parents[3] / "config" / "defaults.env"
    result: dict[str, str] = {}
    if defaults_path.exists():
        for line in defaults_path.read_text().splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, _, val = line.partition("=")
                result[key.strip()] = val.strip()
    return result

_DEFAULTS = _load_defaults_env()
DEFAULT_LITELLM_MODEL = f"ollama/{_DEFAULTS.get('DEFAULT_LLM_MODEL', 'qwen3.5:4b')}"
DEFAULT_LITELLM_FALLBACK = f"ollama/{_DEFAULTS.get('DEFAULT_FALLBACK_MODEL', 'phi3:mini')}"


def _reader():
    """A tenant user with the ordinary clearance: reads what is internal and open."""
    from docintel_common.security import Classification, UserContext

    return UserContext(
        user_id="u1",
        org_id="acme",
        tenant_id="acme",
        role="tenant_user",
        clearance=Classification.INTERNAL,
    )


# Avoid importing haystack at module level to prevent recursion issues
# Document class will be imported lazily when needed
def get_document_class():
    """Lazily import haystack Document to avoid import recursion."""
    from haystack import Document
    return Document


@pytest.mark.unit
class TestPromptBuilderUnit:
    """Unit tests for PromptBuilder that don't require haystack imports."""

    def test_prompt_builder_can_be_imported(self):
        """PromptBuilder can be imported."""
        from src.components.prompt import PromptBuilder
        builder = PromptBuilder()
        assert builder is not None

    def test_prompt_builder_returns_messages_key(self):
        """PromptBuilder.run() returns a 'messages' key (not 'prompt')."""
        from src.components.prompt import PromptBuilder
        builder = PromptBuilder()
        result = builder.run(documents=[], query="test")
        assert "messages" in result


@pytest.mark.unit
class TestRouterUnit:
    """Unit tests for router components."""

    def test_domain_filter_builder_can_be_imported(self):
        """DomainFilterBuilder can be imported."""
        from src.components.routing import DomainFilterBuilder
        builder = DomainFilterBuilder()
        assert builder is not None


@pytest.mark.unit
class TestPromptBuilder:
    """Tests for PromptBuilder component."""

    def test_prompt_builder_creates_messages(self):
        """PromptBuilder creates messages from documents and query."""
        from src.components.prompt import PromptBuilder
        Document = get_document_class()
        builder = PromptBuilder()

        documents = [
            Document(
                content="Annual leave entitlement is 25 days.",
                meta={"filename": "policy.txt", "chunk_index": 0},
            ),
        ]

        result = builder.run(documents=documents, query="How many leave days?")

        assert "messages" in result
        full_text = " ".join(m["content"] for m in result["messages"] if hasattr(m, "__getitem__") or hasattr(m, "content"))
        # Verify content appears somewhere in the rendered messages
        assert any("25 days" in str(m) for m in result["messages"])
        assert any("How many leave days?" in str(m) for m in result["messages"])

    def test_prompt_builder_includes_sources(self):
        """PromptBuilder includes source references in messages."""
        from src.components.prompt import PromptBuilder
        Document = get_document_class()
        builder = PromptBuilder()

        documents = [
            Document(
                content="Content from first document.",
                meta={"filename": "doc1.txt", "chunk_index": 0},
            ),
            Document(
                content="Content from second document.",
                meta={"filename": "doc2.txt", "chunk_index": 1},
            ),
        ]

        result = builder.run(documents=documents, query="What is the content?")

        assert "messages" in result
        messages_str = str(result["messages"])
        assert "doc1.txt" in messages_str
        assert "doc2.txt" in messages_str

    def test_prompt_builder_empty_documents(self):
        """PromptBuilder handles empty document list."""
        from src.components.prompt import PromptBuilder
        builder = PromptBuilder()

        result = builder.run(documents=[], query="What is this about?")

        assert "messages" in result
        assert len(result["messages"]) == 2


@pytest.mark.unit
class TestPromptBuilderMessages:
    """Tests for PromptBuilder system/user message structure."""

    def test_prompt_builder_creates_two_messages(self):
        """PromptBuilder creates [system, user] message pair."""
        from src.components.prompt import PromptBuilder
        Document = get_document_class()
        builder = PromptBuilder()

        documents = [
            Document(
                content="Test content here.",
                meta={"filename": "test.txt", "chunk_index": 0},
            ),
        ]

        result = builder.run(documents=documents, query="What is the test about?")

        assert "messages" in result
        assert len(result["messages"]) == 2
        assert result["messages"][0].role.value == "system"
        assert result["messages"][1].role.value == "user"

    def test_prompt_builder_custom_org_name(self):
        """PromptBuilder accepts custom org_name."""
        from src.components.prompt import PromptBuilder
        Document = get_document_class()
        builder = PromptBuilder(org_name="Acme Corp")

        documents = [Document(content="Company policy.", meta={})]

        result = builder.run(documents=documents, query="What is the policy?")

        assert "messages" in result
        assert "Acme Corp" in result["messages"][0].text

    def test_system_prompt_asks_for_partial_answers_before_abstaining(self):
        """A related but incomplete context gets a partial answer, not a refusal.

        The all-or-nothing rule made small models refuse when the context held
        a related clause (Arca's blockchain-administrator fee for a question
        about crypto payment provisions). The refusal is framed as the whole
        reply so models do not append it to an answer they just gave.
        """
        from src.components.prompt import PromptBuilder
        Document = get_document_class()

        system = PromptBuilder().run(
            documents=[Document(content="Clause.", meta={})], query="q"
        )["messages"][0].text

        assert "answers only part of the question, answer that part" in system
        assert "If no retrieved chunk is relevant to the question, the whole reply is" in system


@pytest.mark.unit
class TestDomainFilterBuilder:
    """Tests for DomainFilterBuilder component."""

    def test_domain_filter_builder_detects_hr_policy(self):
        """Builder detects hr_policy domain."""
        from src.components.routing import DomainFilterBuilder
        builder = DomainFilterBuilder()

        result = builder.run(hr_policy="What is the leave policy?")

        assert result["detected_domain"] == "hr_policy"
        assert result["query"] == "What is the leave policy?"

    def test_domain_filter_builder_detects_technical(self):
        """Builder detects technical domain."""
        from src.components.routing import DomainFilterBuilder
        builder = DomainFilterBuilder()

        result = builder.run(technical="How does the API authentication work?")

        assert result["detected_domain"] == "technical"

    def test_domain_filter_builder_detects_contracts(self):
        """Builder detects contracts domain."""
        from src.components.routing import DomainFilterBuilder
        builder = DomainFilterBuilder()

        result = builder.run(contracts="What are the termination clauses?")

        assert result["detected_domain"] == "contracts"

    def test_domain_filter_builder_explicit_override(self):
        """Builder uses explicit domain when provided."""
        from src.components.routing import DomainFilterBuilder
        builder = DomainFilterBuilder()

        result = builder.run(
            general="Some question text",
            explicit_domain="contracts",
        )

        assert result["detected_domain"] == "contracts"




@pytest.mark.integration
class TestSecureRetriever:
    """Tests for SecureRetriever component."""

    def test_retriever_initialization(self):
        """Retriever initializes with top_k config (no Qdrant call at construction)."""
        from src.components.retrieval import SecureRetriever
        retriever = SecureRetriever(top_k=10)

        assert retriever is not None
        assert retriever._top_k == 10

    def test_retriever_requires_tenant_id(self, qdrant_settings):
        """Retriever requires tenant_id for isolation."""
        from src.components.retrieval import SecureRetriever
        retriever = SecureRetriever(settings=qdrant_settings)

        fake_embedding = [0.1] * qdrant_settings.qdrant_embedding_dim

        result = retriever.run(
            query_embedding=fake_embedding,
            tenant_id="test_tenant",
            user_context=_reader(),
        )

        assert "documents" in result

    def test_retriever_returns_documents(self, qdrant_settings):
        """Retriever returns list of documents."""
        from src.components.retrieval import SecureRetriever
        retriever = SecureRetriever(settings=qdrant_settings)

        fake_embedding = [0.1] * qdrant_settings.qdrant_embedding_dim

        result = retriever.run(
            query_embedding=fake_embedding,
            tenant_id="nonexistent_tenant",
            user_context=_reader(),
        )

        assert isinstance(result["documents"], list)




@pytest.mark.integration
class TestSecureRetrieverFiltering:
    """Tests for retriever filtering capabilities."""

    def test_retriever_domain_filter(self, qdrant_settings):
        """Retriever applies domain filter."""
        from src.components.retrieval import SecureRetriever
        retriever = SecureRetriever(settings=qdrant_settings)

        fake_embedding = [0.1] * qdrant_settings.qdrant_embedding_dim
        domain_filter = {
            "key": "document_type",
            "match": {"value": "hr_policy"},
        }

        result = retriever.run(
            query_embedding=fake_embedding,
            tenant_id="test_tenant",
            user_context=_reader(),
            domain_filter=domain_filter,
        )

        assert "documents" in result


# ---------------------------------------------------------------------------
# TenantModelResolver unit tests (no real DB needed — psycopg2 is mocked)
# ---------------------------------------------------------------------------

@pytest.mark.integration
class TestTenantCollectionIsOnlyRead:
    """rag-service never creates a tenant collection and refuses one with another schema."""

    @staticmethod
    def _tenant() -> str:
        import uuid

        return f"t{uuid.uuid4().hex[:12]}"

    def test_a_tenant_without_a_collection_has_no_documents_and_gets_no_collection(self, qdrant_settings):
        from src.components.retrieval import SecureRetriever
        from src.stores import create_qdrant_client

        tenant = self._tenant()

        result = SecureRetriever(settings=qdrant_settings).run(
            query_embedding=[0.1] * qdrant_settings.qdrant_embedding_dim, tenant_id=tenant, user_context=_reader()
        )

        assert result["documents"] == []
        assert not create_qdrant_client(qdrant_settings).collection_exists(f"documents_{tenant}")

    def test_the_first_query_after_the_first_ingestion_finds_the_document(self, qdrant_settings):
        from docintel_common.vector_store import ensure_tenant_collection
        from haystack import Document

        from src.components.retrieval import SecureRetriever
        from src.stores import create_qdrant_client, open_tenant_store

        tenant = self._tenant()
        dim = qdrant_settings.qdrant_embedding_dim
        retriever = SecureRetriever(settings=qdrant_settings)
        assert retriever.run(query_embedding=[0.1] * dim, tenant_id=tenant, user_context=_reader())["documents"] == []

        # What ingestion-service does on a tenant's first document.
        ensure_tenant_collection(create_qdrant_client(qdrant_settings), tenant, dim)
        open_tenant_store(tenant, qdrant_settings).write_documents(
            [Document(content="leave policy", embedding=[0.1] * dim, meta={"document_id": "d1"})]
        )

        found = retriever.run(query_embedding=[0.1] * dim, tenant_id=tenant, user_context=_reader())["documents"]

        assert [d.content for d in found] == ["leave policy"]

    @pytest.mark.parametrize(("prefetch_limit", "found"), [(10, 10), (25, 25)])
    def test_a_hybrid_query_fuses_at_most_the_configured_candidates_of_each_branch(
        self, qdrant_settings, prefetch_limit, found
    ):
        """30 chunks that match both branches alike, top_k 50: each branch hands on the same
        `prefetch_limit` chunks, so the fusion has that many and not 30."""
        from docintel_common.vector_store import ensure_tenant_collection
        from haystack import Document
        from haystack.dataclasses import SparseEmbedding

        from src.components.retrieval import SecureRetriever
        from src.stores import create_qdrant_client, open_tenant_store

        settings = qdrant_settings.model_copy(update={"rag_hybrid_prefetch_limit": prefetch_limit})
        tenant = self._tenant()
        dim = settings.qdrant_embedding_dim
        ensure_tenant_collection(create_qdrant_client(settings), tenant, dim)
        open_tenant_store(tenant, settings).write_documents(
            [
                Document(
                    content=f"chunk {i}",
                    # Both scores fall with i, so both branches rank the chunks the same way.
                    embedding=[1.0] + [i / 10] * (dim - 1),
                    sparse_embedding=SparseEmbedding(indices=[1], values=[1.0 - i / 100]),
                    meta={"document_id": str(i)},
                )
                for i in range(30)
            ]
        )

        result = SecureRetriever(settings=settings, top_k=50, use_hybrid=True).run(
            query_embedding=[1.0] + [0.0] * (dim - 1),
            query_sparse_embedding=SparseEmbedding(indices=[1], values=[1.0]),
            tenant_id=tenant,
            user_context=_reader(),
        )

        assert result["retrieval_mode"] == "hybrid"
        assert {d.content for d in result["documents"]} == {f"chunk {i}" for i in range(found)}

    @pytest.mark.parametrize("hybrid", [False, True], ids=["dense", "hybrid"])
    def test_a_collection_deleted_after_a_query_means_no_documents_until_it_is_created_again(
        self, qdrant_settings, hybrid
    ):
        from docintel_common.vector_store import ensure_tenant_collection
        from haystack import Document
        from haystack.dataclasses import SparseEmbedding

        from src.components.retrieval import SecureRetriever
        from src.stores import create_qdrant_client, open_tenant_store

        tenant = self._tenant()
        dim = qdrant_settings.qdrant_embedding_dim
        client = create_qdrant_client(qdrant_settings)
        retriever = SecureRetriever(settings=qdrant_settings, use_hybrid=hybrid)

        sparse = SparseEmbedding(indices=[1], values=[1.0])

        def ingest(text: str) -> None:
            ensure_tenant_collection(client, tenant, dim)
            open_tenant_store(tenant, qdrant_settings).write_documents(
                [Document(content=text, embedding=[0.1] * dim, sparse_embedding=sparse, meta={"document_id": text})]
            )

        def query() -> list[str]:
            result = retriever.run(
                query_embedding=[0.1] * dim,
                query_sparse_embedding=sparse if hybrid else None,
                tenant_id=tenant,
                user_context=_reader(),
            )
            assert result["retrieval_mode"] == ("hybrid" if hybrid else "dense")
            return [d.content for d in result["documents"]]

        ingest("first")
        assert query() == ["first"]  # the store is cached from here on

        client.delete_collection(f"documents_{tenant}")  # "delete all documents"

        assert query() == []
        assert not client.collection_exists(f"documents_{tenant}")
        ingest("second")
        assert query() == ["second"]

    def test_a_collection_without_the_idf_modifier_is_refused(self, qdrant_settings):
        from docintel_common.vector_store import VectorSchemaMismatchError
        from qdrant_client import models

        from src.components.retrieval import SecureRetriever
        from src.stores import create_qdrant_client

        tenant = self._tenant()
        dim = qdrant_settings.qdrant_embedding_dim
        # What rag-service itself used to create on a tenant's first query.
        create_qdrant_client(qdrant_settings).create_collection(
            f"documents_{tenant}",
            vectors_config={"text-dense": models.VectorParams(size=dim, distance=models.Distance.COSINE)},
            sparse_vectors_config={"text-sparse": models.SparseVectorParams()},
        )

        with pytest.raises(VectorSchemaMismatchError, match="IDF"):
            SecureRetriever(settings=qdrant_settings).run(query_embedding=[0.1] * dim, tenant_id=tenant, user_context=_reader())


@pytest.mark.integration
class TestResponseCacheCollection:
    """The response cache has the configured vector size; one of another size is replaced."""

    def test_the_cache_is_created_with_the_configured_size(self, qdrant_settings):
        from src.components.cache import SemanticCacheChecker

        checker = SemanticCacheChecker(
            qdrant_url=qdrant_settings.qdrant_url, collection="cache_size_new",
            qdrant_api_key=qdrant_settings.qdrant_api_key, embedding_dim=16,
        )

        assert checker.client.get_collection("cache_size_new").config.params.vectors.size == 16

    def test_a_cache_of_another_size_is_replaced_and_one_of_the_right_size_is_kept(self, qdrant_settings):
        from qdrant_client import models

        from src.components.cache import SemanticCacheChecker
        from src.stores import create_qdrant_client

        client = create_qdrant_client(qdrant_settings)
        client.create_collection(
            "cache_size_old", vectors_config=models.VectorParams(size=8, distance=models.Distance.COSINE)
        )
        client.upsert("cache_size_old", [models.PointStruct(id=1, vector=[0.1] * 8, payload={})], wait=True)
        url, key = qdrant_settings.qdrant_url, qdrant_settings.qdrant_api_key

        SemanticCacheChecker(qdrant_url=url, collection="cache_size_old", qdrant_api_key=key, embedding_dim=16)

        assert client.get_collection("cache_size_old").config.params.vectors.size == 16
        assert client.count("cache_size_old", exact=True).count == 0

        client.upsert("cache_size_old", [models.PointStruct(id=1, vector=[0.1] * 16, payload={})], wait=True)
        SemanticCacheChecker(qdrant_url=url, collection="cache_size_old", qdrant_api_key=key, embedding_dim=16)

        assert client.count("cache_size_old", exact=True).count == 1

    def test_a_cache_of_the_right_size_gets_the_indexes_it_lacks(self, qdrant_settings):
        from qdrant_client import models

        from src.components.cache import SemanticCacheChecker
        from src.stores import create_qdrant_client

        client = create_qdrant_client(qdrant_settings)
        # What the OpenTofu infra stack creates: the right size, one index.
        client.create_collection(
            "cache_one_index", vectors_config=models.VectorParams(size=16, distance=models.Distance.COSINE)
        )
        client.create_payload_index("cache_one_index", "tenant_id", models.PayloadSchemaType.KEYWORD)

        SemanticCacheChecker(
            qdrant_url=qdrant_settings.qdrant_url, collection="cache_one_index",
            qdrant_api_key=qdrant_settings.qdrant_api_key, embedding_dim=16,
        )

        assert set(client.get_collection("cache_one_index").payload_schema) == {
            "tenant_id", "reader_role", "reader_clearance",
        }


@pytest.mark.integration
class TestQdrantApiKey:
    """Every Qdrant client rag-service builds sends the API key (the test Qdrant requires one)."""

    def test_qdrant_refuses_a_client_without_the_key(self, qdrant_settings):
        from qdrant_client import QdrantClient
        from qdrant_client.http.exceptions import UnexpectedResponse

        with pytest.raises(UnexpectedResponse) as refused:
            QdrantClient(url=qdrant_settings.qdrant_url).get_collections()

        assert refused.value.status_code == 401

    def test_client_factory_sends_the_key(self, qdrant_settings):
        from src.stores import create_qdrant_client

        assert create_qdrant_client(qdrant_settings).get_collections() is not None

    def test_document_store_sends_the_key(self, qdrant_settings):
        from docintel_common.vector_store import ensure_tenant_collection

        from src.stores import create_qdrant_client, open_tenant_store

        ensure_tenant_collection(
            create_qdrant_client(qdrant_settings), "api_key_check", qdrant_settings.qdrant_embedding_dim
        )

        store = open_tenant_store("api_key_check", qdrant_settings)

        assert store.count_documents() == 0

    def test_cache_components_send_the_key(self, qdrant_settings):
        from src.components.cache import (
            SemanticCacheChecker,
            SemanticCacheWriter,
            invalidate_cache_for_tenant,
        )

        url, key = qdrant_settings.qdrant_url, qdrant_settings.qdrant_api_key
        checker = SemanticCacheChecker(
            qdrant_url=url, collection="cache_api_key_check", qdrant_api_key=key
        )
        writer = SemanticCacheWriter(
            qdrant_url=url, collection="cache_api_key_check", qdrant_api_key=key
        )

        assert checker.client.collection_exists("cache_api_key_check")
        assert writer.client.collection_exists("cache_api_key_check")
        result = invalidate_cache_for_tenant(
            "tenant-a", qdrant_url=url, collection="cache_api_key_check", qdrant_api_key=key
        )
        assert result.get("reason") != "collection_not_exists"


@pytest.mark.unit
class TestTenantModelResolver:
    """Unit tests for TenantModelResolver with mocked psycopg2."""

    def _make_resolver(self) -> "TenantModelResolver":
        from src.components.model_resolver import TenantModelResolver
        # Reset class-level cache between tests
        TenantModelResolver._cache = {}
        TenantModelResolver._platform_cache = (object(), 0.0)  # expired
        return TenantModelResolver(postgres_url="postgresql://test", default_model="default-model")

    def test_resolve_returns_default_model_and_no_thinking_on_empty_db(self, monkeypatch):
        """When DB returns no rows, model falls back to default and thinking_mode=False."""
        import psycopg2
        from src.components.model_resolver import TenantModelResolver

        def fake_connect(url):
            class FakeCursor:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def execute(self, *a): pass
                def fetchone(self): return None
                def __iter__(self): return iter([])

            class FakeConn:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def cursor(self, **kw): return FakeCursor()

            return FakeConn()

        monkeypatch.setattr(psycopg2, "connect", fake_connect)
        resolver = self._make_resolver()

        import asyncio
        result = asyncio.run(resolver.resolve("tenant-1", "user-1"))
        assert result.model == "default-model"
        assert result.thinking_mode is False

    def test_resolve_returns_thinking_true_when_user_preference_set(self, monkeypatch):
        """When user_preferences has thinking_mode=true, resolved thinking_mode is True."""
        import psycopg2
        from src.components.model_resolver import TenantModelResolver

        call_count = [0]

        def fake_connect(url):
            class FakeCursor:
                def __enter__(self): return self
                def __exit__(self, *a): pass

                def execute(self, sql, params=None):
                    pass

                def fetchone(self_inner):
                    call_count[0] += 1
                    # Call 1: _fetch_platform_model_sync → returns None (no platform override)
                    if call_count[0] == 1:
                        return None
                    # Call 2: _fetch_tenant_model_sync → returns row with llm_model
                    if call_count[0] == 2:
                        return {"llm_model": "my-model"}
                    # Call 3: _fetch_user_preferences_sync → returns thinking_mode=True
                    if call_count[0] == 3:
                        return {"value": True}
                    return None

                def __iter__(self): return iter([])

            class FakeConn:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def cursor(self, **kw): return FakeCursor()

            return FakeConn()

        monkeypatch.setattr(psycopg2, "connect", fake_connect)
        resolver = self._make_resolver()

        import asyncio
        result = asyncio.run(resolver.resolve("tenant-1", "user-1"))
        assert result.model == "my-model"
        assert result.thinking_mode is True

    def test_invalidate_clears_user_entry(self, monkeypatch):
        """invalidate(tenant_id, user_id) removes only the specific user's cache entry."""
        import psycopg2
        from src.components.model_resolver import TenantModelResolver

        def fake_connect(url):
            class FakeCursor:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def execute(self, *a): pass
                def fetchone(self): return None

            class FakeConn:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def cursor(self, **kw): return FakeCursor()

            return FakeConn()

        monkeypatch.setattr(psycopg2, "connect", fake_connect)

        import asyncio
        resolver = self._make_resolver()
        asyncio.run(resolver.resolve("tenant-1", "user-a"))
        asyncio.run(resolver.resolve("tenant-1", "user-b"))

        assert ("tenant-1", "user-a") in TenantModelResolver._cache
        assert ("tenant-1", "user-b") in TenantModelResolver._cache

        resolver.invalidate(tenant_id="tenant-1", user_id="user-a")

        assert ("tenant-1", "user-a") not in TenantModelResolver._cache
        assert ("tenant-1", "user-b") in TenantModelResolver._cache

    def test_invalidate_tenant_clears_all_users(self, monkeypatch):
        """invalidate(tenant_id) removes all user entries for that tenant."""
        import psycopg2
        from src.components.model_resolver import TenantModelResolver

        def fake_connect(url):
            class FakeCursor:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def execute(self, *a): pass
                def fetchone(self): return None

            class FakeConn:
                def __enter__(self): return self
                def __exit__(self, *a): pass
                def cursor(self, **kw): return FakeCursor()

            return FakeConn()

        monkeypatch.setattr(psycopg2, "connect", fake_connect)

        import asyncio
        resolver = self._make_resolver()
        asyncio.run(resolver.resolve("tenant-1", "user-a"))
        asyncio.run(resolver.resolve("tenant-1", "user-b"))
        asyncio.run(resolver.resolve("tenant-2", "user-c"))

        resolver.invalidate(tenant_id="tenant-1")

        assert ("tenant-1", "user-a") not in TenantModelResolver._cache
        assert ("tenant-1", "user-b") not in TenantModelResolver._cache
        # Different tenant unaffected
        assert ("tenant-2", "user-c") in TenantModelResolver._cache


# ---------------------------------------------------------------------------
# T2 verification: LocalCrossEncoderRanker must be removed
# ---------------------------------------------------------------------------

@pytest.mark.unit
class TestRerankerImports:
    """Verify dead code removal: LocalCrossEncoderRanker no longer exists."""

    def test_local_cross_encoder_removed(self):
        """Importing LocalCrossEncoderRanker raises ImportError — it was deleted."""
        with pytest.raises((ImportError, AttributeError)):
            from src.components.reranker import LocalCrossEncoderRanker  # noqa: F401

    def test_infinity_reranker_importable(self):
        """InfinityReranker is still present and importable."""
        from src.components.reranker import InfinityReranker
        r = InfinityReranker(url="http://localhost:7997", model="cross-encoder/ms-marco-MiniLM-L-6-v2")
        assert r is not None
        assert r.top_k == 10


# ---------------------------------------------------------------------------
# T12 verification: split_thinking handles unclosed <think> blocks
# ---------------------------------------------------------------------------

@pytest.mark.unit
class TestExtractThink:
    """Tests for split_thinking in components/llm_adapter.py."""

    def _call(self, raw: str):
        from src.components.llm_adapter import split_thinking
        return split_thinking(raw)

    def test_complete_block(self):
        thinking, answer = self._call("<think>I am reasoning</think>The final answer")
        assert thinking == "I am reasoning"
        assert answer == "The final answer"

    def test_complete_block_with_whitespace(self):
        thinking, answer = self._call("<think>\n  reasoning here\n</think>\n\nAnswer text")
        assert "reasoning here" in thinking
        assert "Answer text" in answer

    def test_unclosed_block_returns_thinking_empty_answer(self):
        """Generation truncated mid-think: tail is thinking, answer is empty."""
        thinking, answer = self._call("<think>partial thought that never ends")
        assert "partial thought" in thinking
        assert answer == ""

    def test_no_think_block_passthrough(self):
        thinking, answer = self._call("This is a plain answer with no think block.")
        assert thinking == ""
        assert answer == "This is a plain answer with no think block."

    def test_empty_think_block(self):
        thinking, answer = self._call("<think></think>The answer")
        assert thinking == ""
        assert answer == "The answer"

    def test_nested_angle_brackets_in_answer(self):
        """Angle brackets in the answer after </think> don't confuse the parser."""
        thinking, answer = self._call("<think>reason</think>Answer with <b>html</b>")
        assert thinking == "reason"
        assert "html" in answer


# ---------------------------------------------------------------------------
# T11 verification: min_score branch behaviour
# ---------------------------------------------------------------------------

@pytest.mark.unit
class TestMinScoreBranch:
    """Tests for rag_min_score_fallback_topk config in query pipeline."""

    def _make_doc(self, score: float):
        from haystack import Document
        return Document(content=f"doc score={score}", score=score)

    def _apply_filter(self, docs, min_score: float, fallback_topk: int):
        """Mirror the logic in RAGService.query step 6."""
        reranked = docs
        if min_score > 0.0:
            above = [d for d in reranked if (d.score or 0.0) >= min_score]
            if not above and fallback_topk > 0:
                above = reranked[:fallback_topk]
            reranked = above
        return reranked

    def test_strict_mode_returns_empty_when_all_below_threshold(self):
        """fallback_topk=0: no docs pass threshold → empty list."""
        docs = [self._make_doc(0.1), self._make_doc(0.2)]
        result = self._apply_filter(docs, min_score=0.5, fallback_topk=0)
        assert result == []

    def test_fallback_topk_returns_n_docs_when_none_pass(self):
        """fallback_topk=2: no docs pass threshold → top-2 returned."""
        docs = [self._make_doc(0.1), self._make_doc(0.2), self._make_doc(0.3)]
        result = self._apply_filter(docs, min_score=0.9, fallback_topk=2)
        assert len(result) == 2

    def test_above_threshold_docs_returned_normally(self):
        """Docs above threshold are returned; fallback is not triggered."""
        docs = [self._make_doc(0.9), self._make_doc(0.1)]
        result = self._apply_filter(docs, min_score=0.5, fallback_topk=0)
        assert len(result) == 1
        assert result[0].score == pytest.approx(0.9)

    def test_min_score_zero_disables_filter(self):
        """min_score=0.0 returns all docs unfiltered."""
        docs = [self._make_doc(0.05), self._make_doc(0.1)]
        result = self._apply_filter(docs, min_score=0.0, fallback_topk=0)
        assert len(result) == 2
