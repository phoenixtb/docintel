"""Authenticated request headers for tests: the gateway's and another backend's."""

from docintel_common.identity_testing import TestGateway
from docintel_common.internal_auth import compute_service_token

AUDIENCE = "rag-service"

# Stands in for the gateway; fixtures configure its public key in Settings.
GATEWAY = TestGateway()


def gateway_headers(
    tenant: str | None,
    user: str | None = "u7",
    *,
    role: str | None = None,
    roles: list[str] | None = None,
    clearance: str | None = "internal",
    request_id: str = "req-1",
) -> dict[str, str]:
    """Headers as the gateway forwards them: the identity token it signed for rag-service."""
    return GATEWAY.headers(
        audience=AUDIENCE,
        tenant_id=tenant or None,
        user_id=user or None,
        role=role or "tenant_user",
        roles=roles,
        clearance=clearance,
        request_id=request_id,
    )


def service_headers(tenant: str, secret: str) -> dict[str, str]:
    """Headers as another backend sends them: the service token over the tenant alone."""
    headers = {"X-Internal-Service-Token": compute_service_token(tenant, secret)}
    if tenant:
        headers["X-Tenant-Id"] = tenant
    return headers
