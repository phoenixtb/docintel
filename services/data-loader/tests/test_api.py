"""
FastAPI integration tests for the data-loader service.
"""

import hashlib
import hmac
import time
import uuid
from unittest.mock import AsyncMock, patch

import pytest
from docintel_common.identity_testing import TestGateway, TestService
from fastapi.testclient import TestClient

from tests.auth_headers import (
    AUDIENCE,
    DATA_LOADER,
    GATEWAY,
    OPERATOR,
    gateway_headers,
    service_headers,
)

# ---------------------------------------------------------------------------
# Open endpoints
# ---------------------------------------------------------------------------


def test_health_returns_ok(client: TestClient) -> None:
    response = client.get("/health")
    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "ok"
    assert body["service"] == "data-loader"


def test_metrics_stay_open_for_prometheus(client: TestClient) -> None:
    response = client.get("/metrics")
    assert response.status_code == 200


# ---------------------------------------------------------------------------
# Internal token
# ---------------------------------------------------------------------------


def test_rejects_a_request_without_a_token(client: TestClient) -> None:
    response = client.get("/datasets")
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "FORBIDDEN"


def test_rejects_a_forged_user_id_without_a_token(client: TestClient) -> None:
    response = client.get("/datasets", headers={"X-User-Id": "u1", "X-Tenant-Id": "tenant-1"})
    assert response.status_code == 403


def test_rejects_a_tampered_service_token(client: TestClient) -> None:
    headers = service_headers("tenant-1")
    token = headers["X-Internal-Service-Token"]
    headers["X-Internal-Service-Token"] = token[:-1] + ("0" if token[-1] != "0" else "1")
    response = client.get("/datasets", headers=headers)
    assert response.status_code == 403


def test_a_tenant_header_beside_a_service_token_does_not_move_the_load(client: TestClient) -> None:
    headers = service_headers("tenant-1") | {"X-Tenant-Id": "tenant-2"}
    with patch("src.api.main._run_bulk_load", new_callable=AsyncMock) as run:
        response = client.post("/datasets/load", json={"datasets": ["cuad"]}, headers=headers)
    assert response.status_code == 202
    assert run.await_args.args[1] == "tenant-1"


def test_rejects_a_service_token_signed_for_another_backend(client: TestClient) -> None:
    headers = OPERATOR.headers(audience="document-service", tenant_id="tenant-1")
    response = client.get("/datasets", headers=headers)
    assert response.status_code == 403


def test_rejects_a_service_this_backend_was_not_given_a_key_for(client: TestClient) -> None:
    # Its own key signs calls to document-service; it does not open data-loader itself.
    for stranger in (DATA_LOADER, TestService("admin-service")):
        headers = stranger.headers(audience=AUDIENCE, tenant_id="tenant-1")
        assert client.get("/datasets", headers=headers).status_code == 403


def test_signs_its_calls_to_document_service_as_data_loader_for_one_minute() -> None:
    import jwt
    from docintel_common.internal_auth import load_service_public_keys, verify_service_token

    from src.document_client import _headers

    headers = _headers("tenant-1")
    caller = verify_service_token(
        headers["X-Internal-Service-Token"],
        audience="document-service",
        service_keys=load_service_public_keys(DATA_LOADER.public_keys_entry),
    )

    assert (caller.service, caller.tenant_id) == ("data-loader", "tenant-1")
    assert "X-Tenant-Id" not in headers
    signed = jwt.decode(headers["X-Internal-Service-Token"], options={"verify_signature": False})
    assert signed["exp"] - signed["iat"] == 60


def test_rejects_an_identity_token_issued_for_another_service(client: TestClient) -> None:
    headers = GATEWAY.headers(audience="document-service", tenant_id="tenant-1")
    response = client.get("/datasets", headers=headers)
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "FORBIDDEN"


def test_rejects_an_expired_identity_token(client: TestClient) -> None:
    stale = GATEWAY.claims(audience=AUDIENCE, tenant_id="tenant-1", issued_at=time.time() - 600)
    response = client.get("/datasets", headers={"X-Internal-Identity": GATEWAY.sign(stale)})
    assert response.status_code == 403


def test_rejects_an_identity_token_signed_by_an_unknown_key(client: TestClient) -> None:
    headers = TestGateway().headers(audience=AUDIENCE, tenant_id="tenant-1")
    response = client.get("/datasets", headers=headers)
    assert response.status_code == 403


def test_rejects_the_retired_hmac_tokens(client: TestClient) -> None:
    token = hmac.new(b"the-retired-shared-secret", b":tenant-1:", hashlib.sha256).hexdigest()
    headers = {
        "X-Request-Id": "req-1",
        "X-Tenant-Id": "tenant-1",
        "X-User-Id": "u1",
        "X-Internal-Service-Token": token,
    }
    response = client.get("/datasets", headers=headers)
    assert response.status_code == 403


def test_a_gateway_request_whose_token_names_no_tenant_cannot_load_into_a_header_tenant(
    client: TestClient,
) -> None:
    headers = gateway_headers("") | {"X-Tenant-Id": "tenant-2"}
    response = client.post("/datasets/load", json={"datasets": ["cuad"]}, headers=headers)
    assert response.status_code == 403


def test_accepts_a_gateway_token(client: TestClient) -> None:
    response = client.get("/datasets", headers=gateway_headers("tenant-1"))
    assert response.status_code == 200


def test_accepts_a_service_token_with_a_request_id_for_tracing(client: TestClient) -> None:
    headers = service_headers("tenant-1") | {"X-Request-Id": "req-9"}
    response = client.get("/datasets", headers=headers)
    assert response.status_code == 200


@pytest.fixture
def no_trusted_service(monkeypatch: pytest.MonkeyPatch):
    from src.config import get_settings

    monkeypatch.setenv("INTERNAL_SERVICE_PUBLIC_KEYS", "")
    get_settings.cache_clear()
    yield
    monkeypatch.setenv("INTERNAL_SERVICE_PUBLIC_KEYS", OPERATOR.public_keys_entry)
    get_settings.cache_clear()


def test_rejects_every_service_token_when_no_service_is_trusted(
    client: TestClient, no_trusted_service: None
) -> None:
    response = client.get("/datasets", headers=service_headers("tenant-1"))
    assert response.status_code == 403


# ---------------------------------------------------------------------------
# GET /datasets
# ---------------------------------------------------------------------------


def test_list_datasets_returns_available_datasets(client: TestClient) -> None:
    response = client.get("/datasets", headers=gateway_headers("tenant-1"))
    assert response.status_code == 200
    body = response.json()
    keys = {d["key"] for d in body["available_datasets"]}
    assert {"techqa", "hr_policies", "cuad"} == keys


# ---------------------------------------------------------------------------
# POST /datasets/load
# ---------------------------------------------------------------------------


def test_start_load_without_a_token_returns_403(client: TestClient) -> None:
    response = client.post(
        "/datasets/load", json={"datasets": ["cuad"]}, headers={"X-User-Id": "u1"}
    )
    assert response.status_code == 403


def test_start_load_empty_datasets_returns_400(client: TestClient) -> None:
    response = client.post(
        "/datasets/load", json={"datasets": []}, headers=gateway_headers("tenant-1")
    )
    assert response.status_code == 400


def test_start_load_unknown_dataset_returns_400(client: TestClient) -> None:
    response = client.post(
        "/datasets/load",
        json={"datasets": ["nonexistent_dataset"]},
        headers=gateway_headers("tenant-1"),
    )
    assert response.status_code == 400
    assert "nonexistent_dataset" in response.json()["error"]["message"]


def test_start_load_returns_202_with_job_id(client: TestClient) -> None:
    with patch("src.api.main._run_bulk_load", new_callable=AsyncMock):
        response = client.post(
            "/datasets/load",
            json={"datasets": ["techqa"], "samples_per_dataset": 5},
            headers=gateway_headers("tenant-1"),
        )
    assert response.status_code == 202
    body = response.json()
    assert body["status"] == "started"
    assert body["datasets"] == ["techqa"]
    # message carries the job_id (UUID4)
    job_id = body["message"]
    parsed = uuid.UUID(job_id, version=4)
    assert str(parsed) == job_id


def test_start_load_uses_the_verified_tenant_and_ignores_a_body_tenant_id(
    client: TestClient,
) -> None:
    with patch("src.api.main._run_bulk_load", new_callable=AsyncMock) as run:
        response = client.post(
            "/datasets/load",
            json={"datasets": ["techqa"], "samples_per_dataset": 5, "tenant_id": "victim"},
            headers=gateway_headers("tenant-1"),
        )
    assert response.status_code == 202
    run.assert_awaited_once()
    assert run.await_args.args[1] == "tenant-1"


def test_start_load_without_a_tenant_header_is_refused_even_with_a_body_tenant_id(
    client: TestClient,
) -> None:
    # A token over an empty tenant is valid; the missing tenant must still be refused,
    # and the body value must not stand in for it.
    with patch("src.api.main._run_bulk_load", new_callable=AsyncMock) as run:
        response = client.post(
            "/datasets/load",
            json={"datasets": ["techqa"], "tenant_id": "victim"},
            headers=service_headers(""),
        )
    assert response.status_code == 403
    run.assert_not_called()


def test_start_load_accepts_a_service_token(client: TestClient) -> None:
    with patch("src.api.main._run_bulk_load", new_callable=AsyncMock) as run:
        response = client.post(
            "/datasets/load",
            json={"datasets": ["cuad"], "samples_per_dataset": 1},
            headers=service_headers("tenant-1"),
        )
    assert response.status_code == 202
    assert run.await_args.args[1] == "tenant-1"


# ---------------------------------------------------------------------------
# GET /datasets/load/{job_id}/progress
# ---------------------------------------------------------------------------


def test_progress_unknown_job_returns_404(client: TestClient) -> None:
    response = client.get(
        f"/datasets/load/{uuid.uuid4()}/progress", headers=gateway_headers("tenant-1")
    )
    assert response.status_code == 404


def test_progress_without_a_token_returns_403(client: TestClient) -> None:
    response = client.get(
        f"/datasets/load/{uuid.uuid4()}/progress",
        headers={"X-User-Id": "u1", "X-Tenant-Id": "tenant-1"},
    )
    assert response.status_code == 403


def test_progress_of_another_tenants_job_returns_404(client: TestClient) -> None:
    with patch("src.api.main._run_bulk_load", new_callable=AsyncMock):
        started = client.post(
            "/datasets/load",
            json={"datasets": ["techqa"], "samples_per_dataset": 1},
            headers=gateway_headers("tenant-1"),
        )
    job_id = started.json()["message"]

    response = client.get(f"/datasets/load/{job_id}/progress", headers=gateway_headers("tenant-2"))
    assert response.status_code == 404
