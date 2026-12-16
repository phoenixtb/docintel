"""
The internal token on rag-service's /internal/* routes, through the real dependency
(no dependency_overrides): unsigned calls are refused, the gateway form and the
service form are accepted.
"""

import asyncio
import hashlib
import hmac
import time
from collections.abc import Generator
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from auth_headers import ADMIN_SERVICE, AUDIENCE, GATEWAY, gateway_headers, service_headers
from docintel_common.identity_testing import TestGateway, TestService
from fastapi.testclient import TestClient

from src.api.main import app
from src.components.model_resolver import TenantResolved
from src.config import Settings


@pytest.fixture
def client() -> Generator[TestClient, None, None]:
    settings = Settings(
        internal_identity_public_keys=GATEWAY.public_keys_value,
        internal_service_public_keys=ADMIN_SERVICE.public_keys_entry,
    )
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
    tenant: str = "acme", user: str = "u7", request_id: str = "req-1", role: str | None = None
) -> dict[str, str]:
    return gateway_headers(tenant, user, role=role, request_id=request_id)


def _admin_service_headers(tenant: str = "acme") -> dict[str, str]:
    """What admin-service's RagServiceClient sends: a service token plus the MDC request id."""
    return service_headers(tenant) | {"X-Request-Id": "admin-req-9"}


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
    def test_refuses_a_service_token_signed_for_another_backend(
        self, client: TestClient, method: str, path: str
    ) -> None:
        headers = ADMIN_SERVICE.headers(audience="document-service", tenant_id="acme")
        response = client.request(method, _concrete(path), headers=headers)
        assert response.status_code == 403

    @pytest.mark.parametrize(("method", "path"), _internal_operations())
    def test_refuses_a_service_this_backend_was_not_given_a_key_for(
        self, client: TestClient, method: str, path: str
    ) -> None:
        headers = TestService("data-loader").headers(audience=AUDIENCE, tenant_id="acme")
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

    def test_refuses_text_that_is_not_a_token(self, client: TestClient) -> None:
        session_factory = self._patched_session(rowcount=3)
        with patch("src.db.SessionLocal", session_factory):
            response = client.delete(
                "/internal/conversations/tenant",
                headers={"X-Tenant-Id": "acme", "X-Internal-Service-Token": "admin-service"},
            )

        assert response.status_code == 403
        session_factory.assert_not_called()

    def test_deletes_for_the_signed_tenant_whatever_the_tenant_header_says(
        self, client: TestClient
    ) -> None:
        headers = _admin_service_headers("acme") | {"X-Tenant-Id": "victim"}
        with patch("src.db.SessionLocal", self._patched_session(rowcount=1)):
            response = client.delete("/internal/conversations/tenant", headers=headers)

        assert response.status_code == 200
        assert response.json() == {"deleted": 1, "tenant_id": "acme"}

    def test_refuses_another_backend_even_when_its_key_is_trusted(
        self, client: TestClient
    ) -> None:
        # A later change that lets another service call rag-service must not open this route.
        loader = TestService("data-loader")
        app.state.settings = app.state.settings.model_copy(
            update={
                "internal_service_public_keys": (
                    f"{ADMIN_SERVICE.public_keys_entry};{loader.public_keys_entry}"
                )
            }
        )
        session_factory = self._patched_session(rowcount=3)
        with patch("src.db.SessionLocal", session_factory):
            response = client.delete(
                "/internal/conversations/tenant",
                headers=loader.headers(audience=AUDIENCE, tenant_id="acme"),
            )

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "SERVICE_CALLER_REQUIRED"
        session_factory.assert_not_called()

    @pytest.mark.parametrize("role", ["tenant_user", "tenant_admin", "platform_admin"])
    def test_refuses_a_gateway_forwarded_user_whatever_the_role(
        self, client: TestClient, role: str
    ) -> None:
        session_factory = self._patched_session(rowcount=3)
        with patch("src.db.SessionLocal", session_factory):
            response = client.delete(
                "/internal/conversations/tenant", headers=_gateway_headers(role=role)
            )

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "SERVICE_CALLER_REQUIRED"
        session_factory.assert_not_called()


class _NoProfile:
    """Resolved sampling params with nothing set, so every env fallback applies."""

    def __getattr__(self, name: str) -> None:
        return None


@pytest.fixture
def resolving_client(client: TestClient) -> TestClient:
    app.state.model_profile_resolver.resolve = AsyncMock(return_value=_NoProfile())
    return client


# (method, route template, status when allowed)
_PATH_TENANT_ROUTES = [
    ("DELETE", "/internal/settings-cache/{t}", 204),
    ("GET", "/internal/model-profiles/resolve/{t}?model=m", 200),
    ("DELETE", "/internal/model-profiles-cache/{t}", 204),
]


def _acted_on(route: str) -> Any:
    """The tenant the route passed to the cache or resolver."""
    if route.startswith("/internal/settings-cache"):
        return app.state.model_resolver.invalidate.call_args.kwargs["tenant_id"]
    if route.startswith("/internal/model-profiles/resolve"):
        return app.state.model_profile_resolver.resolve.call_args.args[1]
    return app.state.model_profile_resolver.invalidate.call_args.kwargs["tenant_id"]


@pytest.mark.unit
class TestPathTenantScope:
    @pytest.mark.parametrize(("method", "route", "ok"), _PATH_TENANT_ROUTES)
    def test_a_user_may_act_on_their_own_tenant(
        self, resolving_client: TestClient, method: str, route: str, ok: int
    ) -> None:
        response = resolving_client.request(
            method, route.format(t="acme"), headers=_gateway_headers(role="tenant_admin")
        )

        assert response.status_code == ok
        assert _acted_on(route) == "acme"

    @pytest.mark.parametrize("role", [None, "tenant_user", "tenant_admin"])
    @pytest.mark.parametrize(("method", "route", "ok"), _PATH_TENANT_ROUTES)
    def test_a_user_may_not_act_on_another_tenant(
        self, resolving_client: TestClient, method: str, route: str, ok: int, role: str | None
    ) -> None:
        response = resolving_client.request(
            method, route.format(t="victim"), headers=_gateway_headers(role=role)
        )

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "TENANT_SCOPE_VIOLATION"
        app.state.model_resolver.invalidate.assert_not_called()
        app.state.model_profile_resolver.invalidate.assert_not_called()
        app.state.model_profile_resolver.resolve.assert_not_called()

    @pytest.mark.parametrize(("method", "route", "ok"), _PATH_TENANT_ROUTES)
    def test_a_platform_admin_may_act_on_another_tenant(
        self, resolving_client: TestClient, method: str, route: str, ok: int
    ) -> None:
        response = resolving_client.request(
            method, route.format(t="victim"), headers=_gateway_headers(role="platform_admin")
        )

        assert response.status_code == ok
        assert _acted_on(route) == "victim"

    @pytest.mark.parametrize(("method", "route", "ok"), _PATH_TENANT_ROUTES)
    def test_another_service_may_act_on_another_tenant(
        self, resolving_client: TestClient, method: str, route: str, ok: int
    ) -> None:
        response = resolving_client.request(
            method, route.format(t="victim"), headers=_admin_service_headers("acme")
        )

        assert response.status_code == ok
        assert _acted_on(route) == "victim"


@pytest.mark.unit
class TestGlobalModelProfilesCache:
    @pytest.mark.parametrize("role", [None, "tenant_user", "tenant_admin"])
    def test_a_tenant_user_or_admin_is_refused(self, client: TestClient, role: str | None) -> None:
        response = client.delete(
            "/internal/model-profiles-cache", headers=_gateway_headers(role=role)
        )

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "PLATFORM_ADMIN_REQUIRED"
        app.state.model_profile_resolver.invalidate.assert_not_called()

    def test_a_platform_admin_flushes_every_tenant(self, client: TestClient) -> None:
        response = client.delete(
            "/internal/model-profiles-cache", headers=_gateway_headers(role="platform_admin")
        )

        assert response.status_code == 204
        app.state.model_profile_resolver.invalidate.assert_called_once_with()

    def test_another_service_flushes_every_tenant(self, client: TestClient) -> None:
        response = client.delete(
            "/internal/model-profiles-cache", headers=_admin_service_headers("acme")
        )

        assert response.status_code == 204
        app.state.model_profile_resolver.invalidate.assert_called_once_with()


def _no_tenant_service_headers() -> dict[str, str]:
    """A valid service token that names no tenant."""
    return service_headers("")


_TENANT_ROUTES = [
    ("GET", "/models"),
    ("GET", "/vector-stats"),
    ("POST", "/query"),
    ("POST", "/query/stream"),
    ("GET", "/conversations"),
    ("POST", "/conversations"),
]


@pytest.mark.unit
class TestNoTenantNoDefault:
    @pytest.mark.parametrize(("method", "path"), _internal_operations() + _TENANT_ROUTES)
    def test_a_verified_request_without_a_tenant_is_refused(
        self, client: TestClient, method: str, path: str
    ) -> None:
        session_factory = MagicMock()
        with patch("src.db.SessionLocal", session_factory):
            response = client.request(
                method,
                _concrete(path),
                json={"question": "q", "title": "t"},
                headers=_no_tenant_service_headers(),
            )

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "TENANT_IDENTITY_MISSING"
        session_factory.assert_not_called()

    def test_a_gateway_request_signed_without_a_tenant_is_refused(
        self, client: TestClient
    ) -> None:
        response = client.get("/conversations", headers=_gateway_headers(tenant=""))

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "TENANT_IDENTITY_MISSING"

    @pytest.mark.parametrize("tenant", ["acme", "default"])
    def test_database_code_runs_under_exactly_the_signed_tenant(
        self, client: TestClient, tenant: str
    ) -> None:
        from src.context import _role_ctx, _tenant_ctx

        seen: dict[str, Any] = {}

        def fake_list(**kwargs: Any) -> list[Any]:
            seen.update(kwargs, rls_tenant=_tenant_ctx.get(), rls_role=_role_ctx.get())
            return []

        with patch("src.db.list_conversations", fake_list):
            response = client.get(
                "/conversations", headers=_gateway_headers(tenant=tenant, role="tenant_admin")
            )

        assert response.status_code == 200
        assert seen["rls_tenant"] == tenant
        assert seen["rls_role"] == "tenant_admin"
        assert (seen["tenant_id"], seen["user_id"]) == (tenant, "u7")

    def test_an_unsigned_tenant_header_never_reaches_database_code(
        self, client: TestClient
    ) -> None:
        fake_list = MagicMock(return_value=[])
        with patch("src.db.list_conversations", fake_list):
            response = client.get(
                "/conversations", headers={"X-Tenant-Id": "victim", "X-User-Id": "u7"}
            )

        assert response.status_code == 403
        fake_list.assert_not_called()

    def test_identity_headers_nobody_signed_do_not_reach_database_code(
        self, client: TestClient
    ) -> None:
        from src.context import _role_ctx, _tenant_ctx

        seen: dict[str, Any] = {}

        def fake_list(**kwargs: Any) -> list[Any]:
            seen.update(kwargs, rls_tenant=_tenant_ctx.get(), rls_role=_role_ctx.get())
            return []

        forged = {"X-Tenant-Id": "victim", "X-User-Id": "u8", "X-User-Role": "platform_admin"}
        with patch("src.db.list_conversations", fake_list):
            response = client.get(
                "/conversations", headers=_gateway_headers("acme", role="tenant_user") | forged
            )

        assert response.status_code == 200
        assert (seen["rls_tenant"], seen["rls_role"]) == ("acme", "tenant_user")
        assert (seen["tenant_id"], seen["user_id"]) == ("acme", "u7")

    def test_refuses_an_identity_token_issued_for_another_service(
        self, client: TestClient
    ) -> None:
        headers = GATEWAY.headers(audience="document-service", tenant_id="acme")

        response = client.get("/conversations", headers=headers)

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "FORBIDDEN"

    def test_refuses_an_expired_identity_token(self, client: TestClient) -> None:
        stale = GATEWAY.claims(audience=AUDIENCE, tenant_id="acme", issued_at=time.time() - 600)

        response = client.get(
            "/conversations", headers={"X-Internal-Identity": GATEWAY.sign(stale)}
        )

        assert response.status_code == 403

    def test_refuses_an_identity_token_signed_by_an_unknown_key(
        self, client: TestClient
    ) -> None:
        headers = TestGateway().headers(audience=AUDIENCE, tenant_id="acme")

        assert client.get("/conversations", headers=headers).status_code == 403

    def test_refuses_the_retired_hmac_tokens(self, client: TestClient) -> None:
        token = hmac.new(b"the-retired-shared-secret", b":acme:", hashlib.sha256).hexdigest()
        headers = {
            "X-Request-Id": "req-1",
            "X-Tenant-Id": "acme",
            "X-User-Id": "u7",
            "X-Internal-Service-Token": token,
        }

        assert client.get("/conversations", headers=headers).status_code == 403


@pytest.mark.unit
class TestModelList:
    def test_refuses_a_call_without_a_token(self, client: TestClient) -> None:
        response = client.get("/models", headers={"X-Tenant-Id": "acme"})

        assert response.status_code == 403
        app.state.model_resolver.resolve.assert_not_called()

    def test_reads_the_thinking_mode_of_the_signed_tenant(self, client: TestClient) -> None:
        response = client.get("/models", headers=_gateway_headers(tenant="acme"))

        assert response.status_code == 200
        app.state.model_resolver.resolve.assert_awaited_once_with("acme", "")


@pytest.mark.unit
class TestUserSettingsCache:
    def test_a_service_caller_has_no_user_and_is_refused(self, client: TestClient) -> None:
        headers = _admin_service_headers("acme") | {"X-User-Id": "u7"}

        response = client.delete("/internal/user-settings-cache", headers=headers)

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "USER_IDENTITY_MISSING"
        app.state.model_resolver.invalidate.assert_not_called()
