"""Authenticated request headers for tests: the gateway's and another backend's."""

from docintel_common.identity_testing import TestGateway
from docintel_common.internal_auth import compute_service_token

TEST_SECRET = "test-internal-secret"
AUDIENCE = "analytics-service"

# Stands in for the gateway; tests configure its public key as INTERNAL_IDENTITY_PUBLIC_KEYS.
GATEWAY = TestGateway()


def gateway_headers(
    tenant_id: str,
    user_id: str = "u1",
    request_id: str = "req-1",
    role: str | None = None,
) -> dict:
    """Headers as the gateway forwards them: the identity token it signed for this service."""
    return GATEWAY.headers(
        audience=AUDIENCE,
        tenant_id=tenant_id or None,
        user_id=user_id or None,
        role=role or "tenant_user",
        request_id=request_id,
    )


def service_headers(tenant_id: str) -> dict:
    """Headers as a service sends them, signed over the tenant alone."""
    headers = {"X-Internal-Service-Token": compute_service_token(tenant_id, TEST_SECRET)}
    if tenant_id:
        headers["X-Tenant-Id"] = tenant_id
    return headers
