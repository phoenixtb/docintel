"""
HMAC-based inter-service authentication (docs/contracts/internal-auth.md).

The API Gateway signs every forwarded request with an HMAC-SHA256 token using
INTERNAL_GATEWAY_SECRET; services calling each other sign the tenant alone.
Backend services verify the token before trusting any gateway-injected X-* header.

  gateway form:  HMAC("{request_id}:{tenant_id}:{user_id}", secret)
  service form:  HMAC(":{tenant_id}:",                     secret)

The fields are joined with ':' unescaped. If any field could contain ':', one
signed message would also verify as a different (request, tenant, user) triple:
the gateway's signature over request id "x:victim", tenant "acme", user "u7" is
a signature over "x:victim:acme:u7", which also reads as request id "x", tenant
"victim", user "acme:u7". Verification therefore refuses a ':' in any of the
three fields; a message with exactly two separators has one reading only. None
occurs legitimately: the gateway only forwards request ids of
[A-Za-z0-9._-]{1,64}, tenant ids are lower-cased organisation names, and user
ids are Zitadel's numeric ids.
"""

import hashlib
import hmac as _hmac
import os

_SEPARATOR = ":"


def compute_internal_token(request_id: str, tenant_id: str, user_id: str, secret: str) -> str:
    """Compute the expected HMAC-SHA256 token for a given request context."""
    message = f"{request_id}:{tenant_id}:{user_id}".encode()
    return _hmac.new(secret.encode(), message, hashlib.sha256).hexdigest()


def verify_internal_token(
    token: str,
    request_id: str,
    tenant_id: str,
    user_id: str,
    secret: str,
) -> bool:
    """
    Verify that the X-Internal-Service-Token matches the expected HMAC for exactly
    this (request_id, tenant_id, user_id).

    Constant-time comparison over bytes, so a malformed (e.g. non-ASCII) token is a
    refusal rather than an exception. Returns False rather than raising so callers
    choose the response.
    """
    if not token or not secret:
        return False
    if any(_SEPARATOR in field for field in (request_id, tenant_id, user_id)):
        return False
    expected = compute_internal_token(request_id, tenant_id, user_id, secret)
    return _hmac.compare_digest(token.encode("utf-8"), expected.encode("ascii"))


def verify_request_token(
    token: str,
    request_id: str,
    tenant_id: str,
    user_id: str,
    secret: str,
) -> bool:
    """
    Verify a token against the headers a request carries, in either form:
    the gateway form over (request_id, tenant_id, user_id), or the service form
    over the tenant alone. A service caller may send X-Request-Id for tracing
    (and X-User-Id), neither of which the service form covers.
    """
    return verify_internal_token(
        token, request_id, tenant_id, user_id, secret
    ) or verify_internal_token(token, "", tenant_id, "", secret)


def compute_service_token(tenant_id: str, secret: str) -> str:
    """
    Compute a token for direct service-to-service calls (no user/request context).

    Uses the same HMAC function as gateway tokens but with empty request_id and
    user_id, so the receiving service can validate both paths identically:
      - gateway token:  HMAC(requestId:tenantId:userId, secret)
      - service token:  HMAC("":tenantId:"",            secret)
    """
    return compute_internal_token("", tenant_id, "", secret)


def get_internal_secret() -> str:
    """Read INTERNAL_GATEWAY_SECRET from environment."""
    return os.environ.get("INTERNAL_GATEWAY_SECRET", "")
