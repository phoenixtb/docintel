"""
Shared pytest fixtures for ingestion-service tests.
"""

import os

import pytest

# Disable Redis stream consumer in tests — avoids needing a live Redis instance.
os.environ.setdefault("STREAM_CONSUMER_ENABLED", "false")

# macOS ships two OpenMP runtimes (Apple Accelerate + conda/PyTorch) that clash.
# This env var is harmless on Linux containers and essential on macOS dev machines.
os.environ.setdefault("KMP_DUPLICATE_LIB_OK", "TRUE")

# The lifespan refuses to start without the gateway's public key and this service's own
# private key (it signs its calls to document-service); any P-256 keys will do here.
from docintel_common.identity_testing import TestGateway, TestService  # noqa: E402

os.environ.setdefault("INTERNAL_IDENTITY_PUBLIC_KEYS", TestGateway().public_keys_value)
os.environ.setdefault(
    "INTERNAL_SERVICE_PRIVATE_KEY", TestService("ingestion-service").private_key_value
)

# The lifespan builds the object store; constructing the client does not connect.
os.environ.setdefault("OBJECT_STORE_ENDPOINT", "http://localhost:7070")
os.environ.setdefault("OBJECT_STORE_ACCESS_KEY", "test-access")
os.environ.setdefault("OBJECT_STORE_SECRET_KEY", "test-secret")

from src.job_registry import JobRegistry


@pytest.fixture
def registry() -> JobRegistry:
    """Fresh JobRegistry for each test."""
    return JobRegistry()
