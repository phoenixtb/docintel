"""Authenticated request headers for tests: the gateway's and another backend's."""

from docintel_common.identity_testing import TestGateway, TestService

AUDIENCE = "rag-service"

# Stands in for the gateway; fixtures configure its public key in Settings.
GATEWAY = TestGateway()
# Stands in for the one backend that calls rag-service; fixtures configure its public key.
ADMIN_SERVICE = TestService("admin-service")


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


def service_headers(tenant: str) -> dict[str, str]:
    """Headers as admin-service sends them: the token it signs for rag-service and a tenant."""
    return ADMIN_SERVICE.headers(audience=AUDIENCE, tenant_id=tenant)
