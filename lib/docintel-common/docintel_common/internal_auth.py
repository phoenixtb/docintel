"""
Internal request authentication (docs/contracts/internal-auth.md).

A backend accepts a request from exactly two kinds of caller:

  the gateway   X-Internal-Identity: a compact JWS (ES256) the gateway signs per
                forwarded request with a private key only it holds. It carries the
                whole identity (tenant, user, coarse role, permissions, clearance)
                for one audience (this service) and expires after a minute.
  a service     X-Internal-Service-Token: HMAC(":{tenant_id}:", shared secret). It
                signs the tenant the calling backend acts for and nothing else, so
                the caller has no user, the least privileged role and no permissions.

authenticate_request() returns the VerifiedCaller; everything a service decides on
comes from that object and never from an X-User-* or X-Tenant-* request header.
"""

import base64
import binascii
import hashlib
import hmac as _hmac
import json
import os
import time
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from enum import StrEnum
from functools import lru_cache

import jwt
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import load_der_public_key

IDENTITY_HEADER = "X-Internal-Identity"
SERVICE_TOKEN_HEADER = "X-Internal-Service-Token"
TENANT_HEADER = "X-Tenant-Id"

ISSUER = "docintel-gateway"
TOKEN_TYPE = "docintel-identity+jwt"
ALGORITHM = "ES256"

# The role of a caller nothing vouches a higher one for: every SERVICE caller.
LEAST_PRIVILEGED_ROLE = "tenant_user"

# The gateway issues 60-second tokens; nothing longer than this is accepted from any key.
MAX_LIFETIME_SECONDS = 300
# Allowance for the clocks of two hosts; the containers of one host share a clock.
CLOCK_SKEW_SECONDS = 5
# A gateway token is under 1 KiB; the bound keeps a hostile header from being parsed.
MAX_TOKEN_LENGTH = 8192

_SEPARATOR = ":"


class CallerKind(StrEnum):
    """How a request was authenticated."""

    # The gateway's identity token: a user whose access token the gateway validated.
    GATEWAY = "gateway"
    # The service token: another backend acting for a tenant, with no user behind it.
    SERVICE = "service"


@dataclass(frozen=True)
class VerifiedCaller:
    """
    Who a request acts for, as far as a signature vouches for it.

    tenant_id is the empty string when the identity named no tenant; callers that
    need one refuse it, they never substitute another. For a SERVICE caller only the
    tenant is known: user_id is empty, role is the least privileged, roles is empty.
    """

    kind: CallerKind
    tenant_id: str
    user_id: str = ""
    role: str = LEAST_PRIVILEGED_ROLE
    roles: tuple[str, ...] = ()
    clearance: str | None = None
    email: str | None = None
    name: str | None = None
    request_id: str | None = None


class CallerRefused(Exception):  # noqa: N818 - a refusal, named for what happened
    """
    The request did not authenticate. `reason` is for the log: it never quotes a
    credential and is not sent to the caller.
    """

    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


# ---------------------------------------------------------------------------
# Gateway identity token
# ---------------------------------------------------------------------------


@lru_cache(maxsize=8)
def load_identity_public_keys(value: str) -> tuple[ec.EllipticCurvePublicKey, ...]:
    """
    Parse INTERNAL_IDENTITY_PUBLIC_KEYS: comma-separated base64 SPKI DER keys, EC P-256.
    More than one is configured only while the gateway's key is being rotated.

    Raises ValueError when the value holds no key or one that is not a P-256 public
    key, so a service fails at startup rather than refusing every gateway request.
    Cached per value: services call this on every request with their configured string.
    """
    keys: list[ec.EllipticCurvePublicKey] = []
    for index, encoded in enumerate(part.strip() for part in value.split(",")):
        if not encoded:
            continue
        try:
            key = load_der_public_key(base64.b64decode(encoded, validate=True))
        except (binascii.Error, ValueError, TypeError) as e:
            raise ValueError(
                f"INTERNAL_IDENTITY_PUBLIC_KEYS[{index}] is not a base64 SPKI DER public key"
            ) from e
        if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(
            key.curve, ec.SECP256R1
        ):
            raise ValueError(f"INTERNAL_IDENTITY_PUBLIC_KEYS[{index}] is not an EC P-256 key")
        keys.append(key)
    if not keys:
        raise ValueError("INTERNAL_IDENTITY_PUBLIC_KEYS is not set")
    return tuple(keys)


def verify_identity_token(
    token: str,
    *,
    audience: str,
    public_keys: Sequence[ec.EllipticCurvePublicKey],
    now: float | None = None,
) -> VerifiedCaller:
    """
    Verify the gateway's identity token for `audience` (this service and no other).

    The algorithm and token type are fixed before the signature is checked, so a token
    of another kind (a user's access token, an unsigned or HMAC-signed JWT) is refused
    whatever key material it names. Raises CallerRefused; `now` is epoch seconds.
    """
    if not public_keys:
        raise CallerRefused("no identity public key configured")
    if len(token) > MAX_TOKEN_LENGTH:
        raise CallerRefused("token too long")
    try:
        header = jwt.get_unverified_header(token)
    except jwt.InvalidTokenError as e:
        raise CallerRefused("not a signed JWT") from e
    if header.get("alg") != ALGORITHM:
        raise CallerRefused(f"algorithm is not {ALGORITHM}")
    if header.get("typ") != TOKEN_TYPE:
        raise CallerRefused(f"token type is not {TOKEN_TYPE}")
    if header.get("crit"):
        raise CallerRefused("critical header parameters")

    claims = _verified_claims(token, public_keys)
    return _caller_from_claims(claims, audience, time.time() if now is None else now)


def _verified_claims(token: str, public_keys: Sequence[ec.EllipticCurvePublicKey]) -> dict:
    """The payload of a token signed by one of the keys. Claims are checked by the caller."""
    signature_only = {
        "verify_signature": True,
        "verify_exp": False,
        "verify_nbf": False,
        "verify_iat": False,
        "verify_aud": False,
        "verify_iss": False,
        "verify_sub": False,
        "verify_jti": False,
    }
    for key in public_keys:
        try:
            jwt.decode(token, key, algorithms=[ALGORITHM], options=signature_only)
        except jwt.InvalidSignatureError:
            continue
        except jwt.InvalidTokenError as e:
            raise CallerRefused("claims are not a JSON object") from e
        return _strict_claims(token)
    raise CallerRefused("signature matches no configured key")


def _strict_claims(token: str) -> dict:
    """
    The signed payload, parsed without the leniency of json.loads: a repeated member
    name and the non-JSON literals NaN and Infinity refuse the token. The Kotlin
    verifiers' parser refuses both, and the two must refuse the same tokens; an `exp`
    of NaN would also compare false against every time and so never expire.
    """

    def unique(pairs: list[tuple[str, object]]) -> dict:
        members = dict(pairs)
        if len(members) != len(pairs):
            raise ValueError("repeated member name")
        return members

    def not_json(literal: str) -> float:
        raise ValueError(f"{literal} is not JSON")

    segment = token.split(".")[1]
    try:
        raw = base64.urlsafe_b64decode(segment + "=" * (-len(segment) % 4))
        claims = json.loads(raw, object_pairs_hook=unique, parse_constant=not_json)
    except (ValueError, RecursionError) as e:
        raise CallerRefused("claims are not a JSON object") from e
    if not isinstance(claims, dict):
        raise CallerRefused("claims are not a JSON object")
    return claims


def _caller_from_claims(claims: dict, audience: str, now: float) -> VerifiedCaller:
    if claims.get("iss") != ISSUER:
        raise CallerRefused(f"issuer is not {ISSUER}")
    # Exactly this service: a token for several audiences could be replayed at each of them.
    if claims.get("aud") not in (audience, [audience]):
        raise CallerRefused(f"audience is not {audience}")

    issued_at = _timestamp(claims, "iat")
    expires_at = _timestamp(claims, "exp")
    if expires_at <= now - CLOCK_SKEW_SECONDS:
        raise CallerRefused("expired")
    if issued_at > now + CLOCK_SKEW_SECONDS:
        raise CallerRefused("issued in the future")
    if expires_at - issued_at > MAX_LIFETIME_SECONDS:
        raise CallerRefused(f"lifetime longer than {MAX_LIFETIME_SECONDS}s")

    role = _optional_string(claims, "role")
    if not role:
        raise CallerRefused("no role")
    roles = claims.get("roles", [])
    if not isinstance(roles, list) or not all(isinstance(r, str) for r in roles):
        raise CallerRefused("a claim has the wrong type")

    return VerifiedCaller(
        kind=CallerKind.GATEWAY,
        # A token without a tenant is authentic but unusable; the service refuses it with
        # TENANT_IDENTITY_MISSING, which tells that failure from a bad credential.
        tenant_id=_optional_string(claims, "tenant") or "",
        user_id=_optional_string(claims, "sub") or "",
        role=role,
        roles=tuple(roles),
        clearance=_optional_string(claims, "clearance"),
        email=_optional_string(claims, "email"),
        name=_optional_string(claims, "name"),
        request_id=_optional_string(claims, "rid"),
    )


def _timestamp(claims: dict, name: str) -> int:
    """
    Whole epoch seconds, as the gateway writes them. A fraction is refused instead of
    rounded: the Kotlin verifiers would truncate it, and the two must agree at the
    boundaries. An int has no upper bound here and compares exactly.
    """
    value = claims.get(name)
    if value is None:
        raise CallerRefused(f"no {name}")
    if isinstance(value, bool) or not isinstance(value, int):
        raise CallerRefused("a claim has the wrong type")
    return value


def _optional_string(claims: dict, name: str) -> str | None:
    """A string claim; None when absent or blank. Any other type refuses the token."""
    value = claims.get(name)
    if value is None:
        return None
    if not isinstance(value, str):
        raise CallerRefused("a claim has the wrong type")
    return value if value.strip() else None


# ---------------------------------------------------------------------------
# Service token
# ---------------------------------------------------------------------------


def compute_service_token(tenant_id: str, secret: str) -> str:
    """The token a backend sends when it calls another: HMAC-SHA256(":{tenant_id}:")."""
    message = f"{_SEPARATOR}{tenant_id}{_SEPARATOR}".encode()
    return _hmac.new(secret.encode(), message, hashlib.sha256).hexdigest()


def verify_service_token(token: str, tenant_id: str, secret: str) -> bool:
    """
    Verify a service token for exactly this tenant.

    A tenant id containing ':' is refused: the message is the tenant between two
    separators, and a separator inside it would make the signed bytes ambiguous.
    Constant-time comparison over bytes, so a malformed (non-ASCII) token is a
    refusal rather than an exception.
    """
    if not token or not secret or _SEPARATOR in tenant_id:
        return False
    expected = compute_service_token(tenant_id, secret)
    return _hmac.compare_digest(token.encode("utf-8"), expected.encode("ascii"))


# ---------------------------------------------------------------------------
# A request
# ---------------------------------------------------------------------------


def authenticate_request(
    headers: Mapping[str, str],
    *,
    audience: str,
    public_keys: Sequence[ec.EllipticCurvePublicKey],
    secret: str,
    now: float | None = None,
) -> VerifiedCaller:
    """
    Authenticate a request by its headers; raises CallerRefused.

    A request carrying an identity token is judged by it alone: an invalid one is
    refused even beside a valid service token. `headers` is looked up without regard
    to case (a Starlette Headers object, or a plain dict).
    """
    identity_token = _header(headers, IDENTITY_HEADER)
    if identity_token:
        return verify_identity_token(
            identity_token, audience=audience, public_keys=public_keys, now=now
        )

    service_token = _header(headers, SERVICE_TOKEN_HEADER)
    if not service_token:
        raise CallerRefused(f"neither {IDENTITY_HEADER} nor {SERVICE_TOKEN_HEADER}")
    if not secret:
        raise CallerRefused("INTERNAL_GATEWAY_SECRET is not set; no service token is accepted")
    tenant_id = _header(headers, TENANT_HEADER)
    if not verify_service_token(service_token, tenant_id, secret):
        raise CallerRefused(f"invalid {SERVICE_TOKEN_HEADER}")
    return VerifiedCaller(kind=CallerKind.SERVICE, tenant_id=tenant_id)


def _header(headers: Mapping[str, str], name: str) -> str:
    value = headers.get(name)
    if value is None:
        value = headers.get(name.lower())
    if value is None:
        wanted = name.lower()
        value = next((v for k, v in headers.items() if k.lower() == wanted), "")
    return value.strip()


def get_internal_secret() -> str:
    """Read INTERNAL_GATEWAY_SECRET from environment."""
    return os.environ.get("INTERNAL_GATEWAY_SECRET", "")
