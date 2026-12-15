"""Signed identity headers for tests, built with the shared token functions."""

from docintel_common.internal_auth import compute_internal_token, compute_service_token

TEST_SECRET = "test-internal-secret"


def gateway_headers(
    tenant_id: str,
    user_id: str = "u1",
    request_id: str = "req-1",
    role: str | None = None,
) -> dict:
    """Headers as the gateway forwards them, signed over request id, tenant and user."""
    headers = {
        "X-Request-Id": request_id,
        "X-Tenant-Id": tenant_id,
        "X-User-Id": user_id,
        "X-Internal-Service-Token": compute_internal_token(
            request_id, tenant_id, user_id, TEST_SECRET
        ),
    }
    if role is not None:
        headers["X-User-Role"] = role
    return headers


def service_headers(tenant_id: str) -> dict:
    """Headers as a service sends them, signed over the tenant alone."""
    headers = {
        "X-Internal-Service-Token": compute_service_token(tenant_id, TEST_SECRET)
    }
    if tenant_id:
        headers["X-Tenant-Id"] = tenant_id
    return headers
