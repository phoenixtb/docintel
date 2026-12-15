"""
The internal token on rag-service's /internal/* routes, through the real dependency
(no dependency_overrides): unsigned calls are refused, the gateway form and the
service form are accepted.
"""

import asyncio
from collections.abc import Generator
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from docintel_common.internal_auth import compute_internal_token, compute_service_token
from fastapi.testclient import TestClient

from src.api.main import app
from src.components.model_resolver import TenantResolved
from src.config import Settings

SECRET = "rag-internal-auth-test-secret"


@pytest.fixture
def client() -> Generator[TestClient, None, None]:
    settings = Settings(internal_gateway_secret=SECRET)
    app.state.settings = settings
    app.state.llm_semaphore = asyncio.Semaphore(settings.llm_concurrency_limit)
    app.state.tracer = MagicMock()
    app.state.http = MagicMock()
    app.state.analytics_bus = MagicMock()
    app.state.rag_service = MagicMock()
    app.state.summarizer = MagicMock()
    resolver = MagicMock()
    resolver.resolve = AsyncMock(return_value=TenantResolved(model="m", thinking_mode=False))
    app.state.model_resolver = resolver
    profile_resolver = MagicMock()
    profile_resolver.resolve = AsyncMock(return_value=MagicMock())
    app.state.model_profile_resolver = profile_resolver
    app.dependency_overrides.clear()
    yield TestClient(app, raise_server_exceptions=False)


def _gateway_headers(
    tenant: str = "acme", user: str = "u7", request_id: str = "req-1"
) -> dict[str, str]:
    return {
        "X-Request-Id": request_id,
        "X-Tenant-Id": tenant,
        "X-User-Id": user,
        "X-Internal-Service-Token": compute_internal_token(request_id, tenant, user, SECRET),
    }


def _admin_service_headers(tenant: str = "acme") -> dict[str, str]:
    """What admin-service's RagServiceClient sends: a service token plus the MDC request id."""
    return {
        "X-Request-Id": "admin-req-9",
        "X-Tenant-Id": tenant,
        "X-Internal-Service-Token": compute_service_token(tenant, SECRET),
    }


def _internal_operations() -> list[tuple[str, str]]:
    paths: dict[str, dict[str, Any]] = app.openapi()["paths"]
    return [
        (method.upper(), path)
        for path, operations in paths.items()
        if path.startswith("/internal/")
        for method in operations
    ]


def _concrete(path: str) -> str:
    return path.replace("{tenant_id}", "acme") + ("?model=m" if "resolve" in path else "")


@pytest.mark.unit
class TestInternalRoutesRequireToken:
    def test_every_internal_route_is_listed(self) -> None:
        # Guards the enumeration below: if a route moves, the parametrised checks must follow.
        assert {path for _, path in _internal_operations()} == {
            "/internal/settings-cache/{tenant_id}",
            "/internal/user-settings-cache",
            "/internal/model-profiles/resolve/{tenant_id}",
            "/internal/model-profiles-cache",
            "/internal/model-profiles-cache/{tenant_id}",
            "/internal/conversations/tenant",
        }

    @pytest.mark.parametrize(("method", "path"), _internal_operations())
    def test_refuses_an_unsigned_call(self, client: TestClient, method: str, path: str) -> None:
        response = client.request(
            method, _concrete(path), headers={"X-Tenant-Id": "acme", "X-User-Id": "u7"}
        )
        assert response.status_code == 403

    @pytest.mark.parametrize(("method", "path"), _internal_operations())
    def test_refuses_a_token_signed_for_another_tenant(
        self, client: TestClient, method: str, path: str
    ) -> None:
        headers = _gateway_headers(tenant="victim") | {"X-Tenant-Id": "acme"}
        response = client.request(method, _concrete(path), headers=headers)
        assert response.status_code == 403

    def test_lets_a_gateway_signed_cache_invalidation_through(self, client: TestClient) -> None:
        response = client.delete("/internal/user-settings-cache", headers=_gateway_headers())

        assert response.status_code == 204
        app.state.model_resolver.invalidate.assert_called_once_with(tenant_id="acme", user_id="u7")


@pytest.mark.unit
class TestDeleteTenantConversations:
    def _patched_session(self, rowcount: int) -> MagicMock:
        session = MagicMock()
        session.__enter__.return_value.execute.return_value.rowcount = rowcount
        return MagicMock(return_value=session)

    def test_accepts_the_service_token_admin_service_sends(self, client: TestClient) -> None:
        with patch("src.db.SessionLocal", self._patched_session(rowcount=3)):
            response = client.delete(
                "/internal/conversations/tenant", headers=_admin_service_headers("acme")
            )

        assert response.status_code == 200
        assert response.json() == {"deleted": 3, "tenant_id": "acme"}

    def test_refuses_the_raw_secret_as_a_token(self, client: TestClient) -> None:
        session_factory = self._patched_session(rowcount=3)
        with patch("src.db.SessionLocal", session_factory):
            response = client.delete(
                "/internal/conversations/tenant",
                headers={"X-Tenant-Id": "acme", "X-Internal-Service-Token": SECRET},
            )

        assert response.status_code == 403
        session_factory.assert_not_called()

    def test_refuses_a_service_token_for_another_tenant(self, client: TestClient) -> None:
        session_factory = self._patched_session(rowcount=3)
        headers = _admin_service_headers("victim") | {"X-Tenant-Id": "acme"}
        with patch("src.db.SessionLocal", session_factory):
            response = client.delete("/internal/conversations/tenant", headers=headers)

        assert response.status_code == 403
        session_factory.assert_not_called()
