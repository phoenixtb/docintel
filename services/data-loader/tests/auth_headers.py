"""Authenticated request headers for tests: the gateway's and another backend's."""

from docintel_common.identity_testing import TestGateway, TestService

AUDIENCE = "data-loader"

# Stands in for the gateway; conftest configures its public key as INTERNAL_IDENTITY_PUBLIC_KEYS.
GATEWAY = TestGateway()
# The one direct caller: the operator's seed script (INTERNAL_SERVICE_PUBLIC_KEYS).
OPERATOR = TestService("operator")
# This service's own key pair, for the calls it signs to document-service.
DATA_LOADER = TestService("data-loader")


def gateway_headers(tenant_id: str, user_id: str = "u1", request_id: str = "req-1") -> dict:
    """Headers as the gateway forwards them: the identity token it signed for this service."""
    return GATEWAY.headers(
        audience=AUDIENCE, tenant_id=tenant_id or None, user_id=user_id, request_id=request_id
    )


def service_headers(tenant_id: str) -> dict:
    """Headers as the operator's seed script sends them: its token for this service and tenant."""
    return OPERATOR.headers(audience=AUDIENCE, tenant_id=tenant_id)
