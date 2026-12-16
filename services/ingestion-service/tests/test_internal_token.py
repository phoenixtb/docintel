"""
require_internal_token through the real dependency (no dependency_overrides), on the
vector-deletion routes document-service calls.
"""

import hashlib
import hmac
import time
import uuid
from collections.abc import Iterator
from unittest.mock import patch

import pytest
from docintel_common.identity_testing import TestGateway
from docintel_common.internal_auth import compute_service_token
from fastapi.testclient import TestClient

from src.api.main import app
from src.config import get_settings

SECRET = "ingestion-internal-auth-test-secret"
AUDIENCE = "ingestion-service"
GATEWAY = TestGateway()


@pytest.fixture
def client(monkeypatch: pytest.MonkeyPatch) -> Iterator[TestClient]:
    monkeypatch.setenv("INTERNAL_GATEWAY_SECRET", SECRET)
    monkeypatch.setenv("INTERNAL_IDENTITY_PUBLIC_KEYS", GATEWAY.public_keys_value)
    get_settings.cache_clear()
    app.dependency_overrides.clear()
    # No context manager: the lifespan (object store, stream worker) is not needed here.
    yield TestClient(app, raise_server_exceptions=False)
    get_settings.cache_clear()


@pytest.fixture
def stores() -> Iterator[dict[str, object]]:
    with (
        patch("src.api.main.delete_tenant_from_store") as tenant_store,
        patch("src.api.main.delete_document_from_store") as document_store,
        patch("src.api.main.invalidate_cache_for_tenant"),
        patch("src.api.main.invalidate_pipeline_cache"),
    ):
        yield {"tenant": tenant_store, "document": document_store}


def document_service_headers(tenant: str) -> dict[str, str]:
    """What VectorStoreClient sends: a service token plus the request id from its MDC."""
    return {
        "X-Tenant-Id": tenant,
        "X-Internal-Service-Token": compute_service_token(tenant, SECRET),
        "X-Request-Id": "doc-req-42",
    }


def test_deletes_tenant_vectors_for_document_service(client: TestClient, stores) -> None:
    response = client.delete("/vectors/acme", headers=document_service_headers("acme"))

    assert response.status_code == 200
    stores["tenant"].assert_called_once_with("acme")


def test_deletes_document_vectors_for_document_service(client: TestClient, stores) -> None:
    document_id = str(uuid.uuid4())

    response = client.delete(
        f"/vectors/acme/{document_id}", headers=document_service_headers("acme")
    )

    assert response.status_code == 200
    stores["document"].assert_called_once_with("acme", document_id)


def gateway_headers(tenant: str, role: str | None = None) -> dict[str, str]:
    """What the gateway forwards: the identity token it signed for this service."""
    return GATEWAY.headers(
        audience=AUDIENCE, tenant_id=tenant, user_id="u7", role=role or "tenant_user"
    )


def test_accepts_a_gateway_signed_request(client: TestClient, stores) -> None:
    assert client.delete("/vectors/acme", headers=gateway_headers("acme")).status_code == 200


def test_refuses_an_identity_token_issued_for_another_service(client: TestClient, stores) -> None:
    headers = GATEWAY.headers(audience="rag-service", tenant_id="acme", role="platform_admin")

    assert client.delete("/vectors/acme", headers=headers).status_code == 403
    stores["tenant"].assert_not_called()


def test_refuses_an_expired_identity_token(client: TestClient, stores) -> None:
    stale = GATEWAY.claims(audience=AUDIENCE, tenant_id="acme", issued_at=time.time() - 600)

    response = client.delete("/vectors/acme", headers={"X-Internal-Identity": GATEWAY.sign(stale)})

    assert response.status_code == 403
    stores["tenant"].assert_not_called()


def test_refuses_an_identity_token_signed_by_an_unknown_key(client: TestClient, stores) -> None:
    headers = TestGateway().headers(audience=AUDIENCE, tenant_id="acme")

    assert client.delete("/vectors/acme", headers=headers).status_code == 403
    stores["tenant"].assert_not_called()


def test_refuses_the_retired_gateway_form_hmac(client: TestClient, stores) -> None:
    token = hmac.new(SECRET.encode(), b"req-1:acme:u7", hashlib.sha256).hexdigest()
    headers = {
        "X-Request-Id": "req-1",
        "X-Tenant-Id": "acme",
        "X-User-Id": "u7",
        "X-Internal-Service-Token": token,
    }

    assert client.delete("/vectors/acme", headers=headers).status_code == 403
    stores["tenant"].assert_not_called()


def test_a_gateway_user_cannot_become_platform_admin_with_a_header(
    client: TestClient, stores
) -> None:
    headers = gateway_headers("acme", role="tenant_admin") | {"X-User-Role": "platform_admin"}

    response = client.delete("/vectors/victim", headers=headers)

    assert response.status_code == 403
    assert response.json()["error"]["code"] == "TENANT_SCOPE_VIOLATION"
    stores["tenant"].assert_not_called()


def test_a_gateway_user_cannot_move_to_another_tenant_with_a_header(
    client: TestClient, stores
) -> None:
    headers = gateway_headers("acme") | {"X-Tenant-Id": "victim"}

    assert client.delete("/vectors/victim", headers=headers).status_code == 403
    stores["tenant"].assert_not_called()


def test_refuses_an_unsigned_request(client: TestClient, stores) -> None:
    response = client.delete("/vectors/acme", headers={"X-Tenant-Id": "acme"})

    assert response.status_code == 403
    stores["tenant"].assert_not_called()


def test_refuses_a_service_token_for_another_tenant(client: TestClient, stores) -> None:
    headers = document_service_headers("victim") | {"X-Tenant-Id": "acme"}

    assert client.delete("/vectors/acme", headers=headers).status_code == 403
    stores["tenant"].assert_not_called()


def test_refuses_a_non_ascii_token_with_403_not_500(client: TestClient, stores) -> None:
    headers = {"X-Tenant-Id": "acme", "X-Internal-Service-Token": "töken".encode("latin-1")}

    assert client.delete("/vectors/acme", headers=headers).status_code == 403
    stores["tenant"].assert_not_called()


@pytest.mark.parametrize(
    "path", ["/vectors/acme", f"/vectors/acme/{uuid.uuid4()}"]
)
def test_a_verified_request_without_a_tenant_is_refused(
    client: TestClient, stores, path: str
) -> None:
    headers = {"X-Internal-Service-Token": compute_service_token("", SECRET)}

    response = client.delete(path, headers=headers)

    assert response.status_code == 403
    assert response.json()["error"]["code"] == "TENANT_IDENTITY_MISSING"
    stores["tenant"].assert_not_called()
    stores["document"].assert_not_called()


# Credentials are built inside the test: a token signed at collection time would have
# expired by the time a slow run reaches it.
@pytest.mark.parametrize(
    "credential",
    [lambda: document_service_headers("default"), lambda: gateway_headers("default")],
    ids=["service", "gateway"],
)
@pytest.mark.parametrize(
    "path", ["/vectors/acme", f"/vectors/acme/{uuid.uuid4()}"]
)
def test_a_caller_of_tenant_default_cannot_delete_another_tenants_vectors(
    client: TestClient, stores, path: str, credential
) -> None:
    response = client.delete(path, headers=credential())

    assert response.status_code == 403
    assert response.json()["error"]["code"] == "TENANT_SCOPE_VIOLATION"
    stores["tenant"].assert_not_called()
    stores["document"].assert_not_called()


def test_a_tenant_admin_cannot_delete_another_tenants_vectors(client: TestClient, stores) -> None:
    response = client.delete("/vectors/victim", headers=gateway_headers("acme", "tenant_admin"))

    assert response.status_code == 403
    stores["tenant"].assert_not_called()


def test_a_platform_admin_may_delete_another_tenants_vectors(client: TestClient, stores) -> None:
    response = client.delete("/vectors/victim", headers=gateway_headers("acme", "platform_admin"))

    assert response.status_code == 200
    stores["tenant"].assert_called_once_with("victim")


def test_a_service_caller_must_delete_for_the_tenant_it_signed_for(
    client: TestClient, stores
) -> None:
    # X-User-Role is not signed; a service caller's copy confers nothing.
    headers = document_service_headers("acme") | {"X-User-Role": "platform_admin"}

    response = client.delete("/vectors/victim", headers=headers)

    assert response.status_code == 403
    stores["tenant"].assert_not_called()


def test_default_is_an_ordinary_tenant_when_it_is_signed(client: TestClient, stores) -> None:
    response = client.delete("/vectors/default", headers=document_service_headers("default"))

    assert response.status_code == 200
    stores["tenant"].assert_called_once_with("default")
