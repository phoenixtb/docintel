"""Unit tests for src/stores.py: how the clients for Qdrant are built."""

from unittest.mock import MagicMock, patch

import pytest
from docintel_common.vector_store import connection_options

from src import stores
from src.components.cache import SemanticCacheWriter

pytestmark = pytest.mark.unit

URL = "http://qdrant-of-test-stores:6333"


@pytest.fixture(autouse=True)
def client_class():
    stores.client_for.cache_clear()
    with patch("src.stores.QdrantClient") as client_class:
        yield client_class
    stores.client_for.cache_clear()


def test_search_and_answer_cache_share_one_client_that_gives_up_idle_connections(client_class):
    settings = MagicMock(qdrant_url=URL, qdrant_api_key="key")

    writer = SemanticCacheWriter(qdrant_url=URL, qdrant_api_key="key")

    assert writer.client is stores.create_qdrant_client(settings)
    client_class.assert_called_once_with(url=URL, api_key="key", **connection_options())


def test_the_document_store_gives_up_idle_connections_too():
    settings = MagicMock(qdrant_url=URL, qdrant_api_key=None, qdrant_embedding_dim=8)
    with (
        patch("src.stores.verify_tenant_collection", return_value=MagicMock(exists=True)),
        patch("src.stores.QdrantDocumentStore") as store_class,
    ):
        stores.open_tenant_store("acme", settings)

    assert store_class.call_args.kwargs["client_kwargs"] == connection_options()
