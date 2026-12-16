"""
Shared fixtures for data-loader tests.

StreamPublisher is patched at module level so the FastAPI lifespan does not
try to connect to a real Redis instance during tests.
"""

import os
from unittest.mock import AsyncMock, patch

import pytest
from fastapi.testclient import TestClient

from tests.auth_headers import DATA_LOADER, GATEWAY, OPERATOR

# Prevent real Redis connections during import / lifespan
os.environ.setdefault("REDIS_HOST", "localhost")
os.environ.setdefault("REDIS_PORT", "6379")
# The lifespan builds an ObjectStore; constructing the client does not connect.
os.environ.setdefault("OBJECT_STORE_ENDPOINT", "http://localhost:7070")
os.environ.setdefault("OBJECT_STORE_ACCESS_KEY", "test-access")
os.environ.setdefault("OBJECT_STORE_SECRET_KEY", "test-secret")
# Overwritten, not defaulted: the token tests depend on exactly these keys.
os.environ["INTERNAL_IDENTITY_PUBLIC_KEYS"] = GATEWAY.public_keys_value
os.environ["INTERNAL_SERVICE_PUBLIC_KEYS"] = OPERATOR.public_keys_entry
os.environ["INTERNAL_SERVICE_PRIVATE_KEY"] = DATA_LOADER.private_key_value


@pytest.fixture(scope="module")
def client():
    """
    TestClient with StreamPublisher mocked out.
    The lifespan runs; all Redis calls are intercepted.
    """
    from src.api.main import app
    from src.config import get_settings

    get_settings.cache_clear()

    mock_publisher = AsyncMock()
    mock_publisher.ensure_consumer_group = AsyncMock()
    mock_publisher.publish_file_available = AsyncMock(return_value="1-1")
    mock_publisher.close = AsyncMock()

    with patch("src.api.main.StreamPublisher", return_value=mock_publisher):
        with TestClient(app, raise_server_exceptions=False) as c:
            c.app_mock_publisher = mock_publisher
            yield c
