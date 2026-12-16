"""
Internal request authentication (docs/contracts/internal-auth.md).

A backend accepts a request from exactly two kinds of caller:

  the gateway   X-Internal-Identity: a compact JWS (ES256) the gateway signs per
                forwarded request with a private key only it holds. It carries the
                whole identity (tenant, user, coarse role, permissions, clearance)
                for one audience (this service) and expires after a minute.
  a service     X-Internal-Service-Token: a compact JWS (ES256) the calling backend
                signs with its own private key, naming itself (iss), this service
                (aud) and the tenant it acts for. It is accepted only from the
                services whose public keys this backend was given. The caller has
                no user, the least privileged role and no permissions.

authenticate_request() returns the VerifiedCaller; everything a service decides on
comes from that object and never from an X-User-* or X-Tenant-* request header.
"""

import base64
import binascii
import json
import time
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from enum import StrEnum
from functools import lru_cache
from types import MappingProxyType

import jwt
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import (
    load_der_private_key,
    load_der_public_key,
)

IDENTITY_HEADER = "X-Internal-Identity"
SERVICE_TOKEN_HEADER = "X-Internal-Service-Token"

ISSUER = "docintel-gateway"
TOKEN_TYPE = "docintel-identity+jwt"
SERVICE_TOKEN_TYPE = "docintel-service+jwt"
ALGORITHM = "ES256"
# How long a service token is valid after it is signed; a caller signs one per request.
SERVICE_TOKEN_TTL_SECONDS = 60

# The role of a caller nothing vouches a higher one for: every SERVICE caller.
LEAST_PRIVILEGED_ROLE = "tenant_user"

# The gateway issues 60-second tokens; nothing longer than this is accepted from any key.
MAX_LIFETIME_SECONDS = 300
# Allowance for the clocks of two hosts; the containers of one host share a clock.
CLOCK_SKEW_SECONDS = 5
# A gateway token is under 1 KiB; the bound keeps a hostile header from being parsed.
MAX_TOKEN_LENGTH = 8192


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
    tenant and the calling service are known: user_id is empty, role is the least
    privileged, roles is empty. `service` is the verified issuer of a service token
    (for example "admin-service") and empty for a GATEWAY caller.
    """

    kind: CallerKind
    tenant_id: str
    service: str = ""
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
    keys = _public_keys(value, "INTERNAL_IDENTITY_PUBLIC_KEYS")
    if not keys:
        raise ValueError("INTERNAL_IDENTITY_PUBLIC_KEYS is not set")
    return keys


def _public_keys(value: str, name: str) -> tuple[ec.EllipticCurvePublicKey, ...]:
    """The P-256 keys of a comma-separated base64 SPKI DER list; empty entries are skipped."""
    keys: list[ec.EllipticCurvePublicKey] = []
    for index, encoded in enumerate(part.strip() for part in value.split(",")):
        if not encoded:
            continue
        try:
            key = load_der_public_key(base64.b64decode(encoded, validate=True))
        except (binascii.Error, ValueError, TypeError) as e:
            raise ValueError(f"{name}[{index}] is not a base64 SPKI DER public key") from e
        if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(
            key.curve, ec.SECP256R1
        ):
            raise ValueError(f"{name}[{index}] is not an EC P-256 key")
        keys.append(key)
    return tuple(keys)


@lru_cache(maxsize=8)
def load_service_public_keys(value: str) -> Mapping[str, tuple[ec.EllipticCurvePublicKey, ...]]:
    """
    Parse INTERNAL_SERVICE_PUBLIC_KEYS: the services this backend accepts calls from and
    their keys, as `issuer=key[,key];issuer=key` (base64 SPKI DER, EC P-256; more than
    one key per issuer only while that service's key is being rotated).

    An empty value is valid and means no service may call this backend. Raises
    ValueError on a malformed entry, an issuer without a key or one named twice, and
    on a key listed under two issuers: the verifier names the caller by whose key
    verified, so a shared key would make one of the two unreachable.
    """
    services: dict[str, tuple[ec.EllipticCurvePublicKey, ...]] = {}
    owners: dict[ec.EllipticCurvePublicNumbers, str] = {}
    for entry in (part.strip() for part in value.split(";")):
        if not entry:
            continue
        issuer, separator, encoded = entry.partition("=")
        issuer = issuer.strip()
        if not separator or not issuer:
            raise ValueError("INTERNAL_SERVICE_PUBLIC_KEYS entries have the form issuer=key")
        if issuer in services:
            raise ValueError(f"INTERNAL_SERVICE_PUBLIC_KEYS names {issuer} twice")
        keys = _public_keys(encoded, f"INTERNAL_SERVICE_PUBLIC_KEYS {issuer}")
        if not keys:
            raise ValueError(f"INTERNAL_SERVICE_PUBLIC_KEYS has no key for {issuer}")
        for key in keys:
            owner = owners.setdefault(key.public_numbers(), issuer)
            if owner != issuer:
                raise ValueError(
                    f"INTERNAL_SERVICE_PUBLIC_KEYS lists one key for {owner} and {issuer}"
                )
        services[issuer] = keys
    return MappingProxyType(services)


@lru_cache(maxsize=2)
def load_service_private_key(value: str) -> ec.EllipticCurvePrivateKey:
    """
    Parse INTERNAL_SERVICE_PRIVATE_KEY: base64 of this service's PKCS#8 DER private key,
    EC P-256. Raises ValueError without quoting the value.
    """
    try:
        key = load_der_private_key(base64.b64decode(value.strip(), validate=True), password=None)
    except (binascii.Error, ValueError, TypeError):
        # The cause is dropped on purpose: its message can quote key material.
        raise ValueError(
            "INTERNAL_SERVICE_PRIVATE_KEY is not a base64 PKCS#8 DER private key"
        ) from None
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("INTERNAL_SERVICE_PRIVATE_KEY is not an EC P-256 key")
    return key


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
    _check_header(token, TOKEN_TYPE)
    claims = _verified_claims(token, public_keys)
    if claims is None:
        raise CallerRefused("signature matches no configured key")
    return _caller_from_claims(claims, audience, time.time() if now is None else now)


def _check_header(token: str, token_type: str) -> None:
    """Fix the size, algorithm and token type before any key touches the token."""
    if len(token) > MAX_TOKEN_LENGTH:
        raise CallerRefused("token too long")
    try:
        # Parsed without json.loads' leniency: of two `typ` members PyJWT would read the
        # last, and the Kotlin verifiers refuse the token.
        header = _strict_json(token.split(".")[0])
    except (ValueError, RecursionError) as e:
        raise CallerRefused("not a signed JWT") from e
    if not isinstance(header, dict):
        raise CallerRefused("not a signed JWT")
    if header.get("alg") != ALGORITHM:
        raise CallerRefused(f"algorithm is not {ALGORITHM}")
    if header.get("typ") != token_type:
        raise CallerRefused(f"token type is not {token_type}")
    # Present at all, whatever its value: no token of ours carries one.
    if "crit" in header:
        raise CallerRefused("critical header parameters")
    try:
        jwt.get_unverified_header(token)
    except jwt.InvalidTokenError as e:
        raise CallerRefused("not a signed JWT") from e


def _verified_claims(token: str, public_keys: Sequence[ec.EllipticCurvePublicKey]) -> dict | None:
    """
    The payload of a token signed by one of the keys, None when none of them signed it.
    Claims are checked by the caller.
    """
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
    return None


def _strict_json(segment: str) -> object:
    """
    A base64url JSON segment of a token, parsed without the leniency of json.loads: a
    repeated member name and the non-JSON literals NaN and Infinity raise ValueError.
    The Kotlin verifiers' parser refuses both, and the two must refuse the same tokens.
    """

    def unique(pairs: list[tuple[str, object]]) -> dict:
        members = dict(pairs)
        if len(members) != len(pairs):
            raise ValueError("repeated member name")
        return members

    def not_json(literal: str) -> float:
        raise ValueError(f"{literal} is not JSON")

    raw = base64.urlsafe_b64decode(segment + "=" * (-len(segment) % 4))
    return json.loads(raw, object_pairs_hook=unique, parse_constant=not_json)


def _strict_claims(token: str) -> dict:
    """
    The signed payload under the strict parser; an `exp` of NaN would compare false
    against every time and so never expire.
    """
    try:
        claims = _strict_json(token.split(".")[1])
    except (ValueError, RecursionError) as e:
        raise CallerRefused("claims are not a JSON object") from e
    if not isinstance(claims, dict):
        raise CallerRefused("claims are not a JSON object")
    return claims


def _check_registered_claims(claims: dict, issuer: str, audience: str, now: float) -> None:
    """iss, aud and the validity window, the same for both kinds of token."""
    if claims.get("iss") != issuer:
        raise CallerRefused(f"issuer is not {issuer}")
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


def _caller_from_claims(claims: dict, audience: str, now: float) -> VerifiedCaller:
    _check_registered_claims(claims, ISSUER, audience, now)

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


def sign_service_token(
    *,
    issuer: str,
    audience: str,
    tenant_id: str,
    private_key: ec.EllipticCurvePrivateKey,
    now: float | None = None,
) -> str:
    """
    The token this service (`issuer`) sends when it calls `audience` for `tenant_id`.
    Signed per request: it is valid for SERVICE_TOKEN_TTL_SECONDS at that one service.
    """
    issued_at = int(time.time() if now is None else now)
    claims: dict = {
        "iss": issuer,
        "aud": audience,
        "iat": issued_at,
        "exp": issued_at + SERVICE_TOKEN_TTL_SECONDS,
    }
    if tenant_id.strip():
        claims["tenant"] = tenant_id
    return jwt.encode(claims, private_key, algorithm=ALGORITHM, headers={"typ": SERVICE_TOKEN_TYPE})


def verify_service_token(
    token: str,
    *,
    audience: str,
    service_keys: Mapping[str, Sequence[ec.EllipticCurvePublicKey]],
    now: float | None = None,
) -> VerifiedCaller:
    """
    Verify another backend's service token for `audience` (this service and no other).

    `service_keys` is the whole trust decision: the token must be signed by a key of
    one of those services, and name that same service as its issuer, so a service
    cannot sign as another. Raises CallerRefused; `now` is epoch seconds.
    """
    if not service_keys:
        raise CallerRefused("this service accepts no service callers")
    _check_header(token, SERVICE_TOKEN_TYPE)
    for service, keys in service_keys.items():
        claims = _verified_claims(token, keys)
        if claims is None:
            continue
        _check_registered_claims(claims, service, audience, time.time() if now is None else now)
        return VerifiedCaller(
            kind=CallerKind.SERVICE,
            tenant_id=_optional_string(claims, "tenant") or "",
            service=service,
        )
    raise CallerRefused("signature matches no configured key")


# ---------------------------------------------------------------------------
# A request
# ---------------------------------------------------------------------------


def authenticate_request(
    headers: Mapping[str, str],
    *,
    audience: str,
    public_keys: Sequence[ec.EllipticCurvePublicKey],
    service_keys: Mapping[str, Sequence[ec.EllipticCurvePublicKey]],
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
    return verify_service_token(
        service_token, audience=audience, service_keys=service_keys, now=now
    )


def _header(headers: Mapping[str, str], name: str) -> str:
    value = headers.get(name)
    if value is None:
        value = headers.get(name.lower())
    if value is None:
        wanted = name.lower()
        value = next((v for k, v in headers.items() if k.lower() == wanted), "")
    return value.strip()
