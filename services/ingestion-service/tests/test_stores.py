"""
Unit tests for src/stores.py: what the factory asks of the schema module and of Haystack.
The schema itself is tested against a real Qdrant in docintel-common
(tests/test_vector_store_integration.py).
"""

from unittest.mock import MagicMock, patch

import pytest
from docintel_common.vector_store import VectorSchemaMismatchError

from src import stores
from src.stores import get_document_store


def _settings(api_key: str | None = None) -> MagicMock:
    return MagicMock(qdrant_url="http://qdrant:6333", qdrant_api_key=api_key, llm_embed_dim=8)


@pytest.fixture(autouse=True)
def empty_caches():
    stores._client_for.cache_clear()
    with patch.dict(stores._store_cache, {}, clear=True), patch("src.stores.QdrantClient") as client_cls:
        yield client_cls
    stores._client_for.cache_clear()


def test_the_collection_is_ensured_before_haystack_opens_it() -> None:
    order: list[str] = []
    with patch("src.stores.ensure_tenant_collection", side_effect=lambda *a: order.append("ensure")) as ensure, \
         patch("src.stores.QdrantDocumentStore", side_effect=lambda **kw: order.append("store") or MagicMock()) as store:
        get_document_store("acme", _settings())

    assert order == ["ensure", "store"]
    assert ensure.call_args.args[1:] == ("acme", 8)
    kwargs = store.call_args.kwargs
    assert (kwargs["index"], kwargs["embedding_dim"]) == ("documents_acme", 8)
    assert (kwargs["use_sparse_embeddings"], kwargs["sparse_idf"], kwargs["recreate_index"]) == (True, True, False)


def test_a_collection_with_another_schema_is_refused_and_checked_again_next_time() -> None:
    refusal = VectorSchemaMismatchError("documents_acme", ["sparse vector 'text-sparse' has no IDF modifier"])
    with patch("src.stores.ensure_tenant_collection", side_effect=refusal) as ensure, \
         patch("src.stores.QdrantDocumentStore") as store:
        for _ in range(2):
            with pytest.raises(VectorSchemaMismatchError):
                get_document_store("acme", _settings())

    assert ensure.call_count == 2
    store.assert_not_called()


def test_a_store_is_built_once_per_tenant() -> None:
    with patch("src.stores.ensure_tenant_collection") as ensure, patch("src.stores.QdrantDocumentStore") as store:
        first = get_document_store("acme", _settings())
        second = get_document_store("acme", _settings())

    assert first is second
    assert (ensure.call_count, store.call_count) == (1, 1)


def test_one_plain_client_serves_every_tenant(empty_caches: MagicMock) -> None:
    with patch("src.stores.ensure_tenant_collection"), patch("src.stores.QdrantDocumentStore"):
        get_document_store("acme", _settings("key"))
        get_document_store("globex", _settings("key"))

    empty_caches.assert_called_once_with(url="http://qdrant:6333", api_key="key")


def _store_kwargs_for(api_key: str | None) -> dict:
    with patch("src.stores.ensure_tenant_collection"), patch("src.stores.QdrantDocumentStore") as store_cls:
        get_document_store("key-tenant", _settings(api_key))
    return store_cls.call_args.kwargs


def test_document_store_gets_the_api_key_as_a_secret() -> None:
    """QdrantDocumentStore calls api_key.resolve_value(); a plain string would crash it."""
    assert _store_kwargs_for("the-qdrant-key")["api_key"].resolve_value() == "the-qdrant-key"


def test_document_store_gets_no_api_key_when_none_is_configured() -> None:
    assert _store_kwargs_for(None)["api_key"] is None
