"""Authenticated request headers for tests: the gateway's and another backend's."""

from docintel_common.identity_testing import TestGateway, TestService

AUDIENCE = "analytics-service"

# Stands in for the gateway; tests configure its public key as INTERNAL_IDENTITY_PUBLIC_KEYS.
GATEWAY = TestGateway()
# Stands in for the one backend that calls this service; tests configure its public key
# as INTERNAL_SERVICE_PUBLIC_KEYS.
ADMIN_SERVICE = TestService("admin-service")
OTHER_SERVICE = TestService("rag-service")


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
    """Headers as admin-service sends them: the token it signs for this service and tenant."""
    return ADMIN_SERVICE.headers(audience=AUDIENCE, tenant_id=tenant_id)
