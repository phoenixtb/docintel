"""Signed identity headers for tests, built with the shared token functions."""

from docintel_common.internal_auth import compute_internal_token, compute_service_token

TEST_SECRET = "test-internal-secret"


def gateway_headers(tenant_id: str, user_id: str = "u1", request_id: str = "req-1") -> dict:
    """Headers as the gateway forwards them, signed over request id, tenant and user."""
    return {
        "X-Request-Id": request_id,
        "X-Tenant-Id": tenant_id,
        "X-User-Id": user_id,
        "X-Internal-Service-Token": compute_internal_token(
            request_id, tenant_id, user_id, TEST_SECRET
        ),
    }


def service_headers(tenant_id: str) -> dict:
    """Headers as a service or operator script sends them, signed over the tenant alone."""
    return {
        "X-Tenant-Id": tenant_id,
        "X-Internal-Service-Token": compute_service_token(tenant_id, TEST_SECRET),
    }
