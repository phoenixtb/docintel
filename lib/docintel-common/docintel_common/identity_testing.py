"""
Test support: stands in for the API gateway and for a calling backend
(docs/contracts/internal-auth.md).

A backend never signs an identity token; only the gateway holds the private key.
The tests of every Python service need requests that look as the gateway's and as
another service's do, so the signers live here once instead of in each service's
test folder. Nothing under src/ imports this module.
"""

import base64
import time
from dataclasses import dataclass, field

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from .internal_auth import (
    ALGORITHM,
    IDENTITY_HEADER,
    ISSUER,
    SERVICE_TOKEN_HEADER,
    SERVICE_TOKEN_TYPE,
    TOKEN_TYPE,
    sign_service_token,
)


def _public_key_value(private_key: ec.EllipticCurvePrivateKey) -> str:
    der = private_key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return base64.b64encode(der).decode("ascii")


@dataclass(frozen=True)
class TestGateway:
    """A gateway key pair generated for a test run, and tokens signed with it."""

    __test__ = False  # not a pytest test class

    private_key: ec.EllipticCurvePrivateKey = field(
        default_factory=lambda: ec.generate_private_key(ec.SECP256R1())
    )

    @property
    def public_keys_value(self) -> str:
        """The value of INTERNAL_IDENTITY_PUBLIC_KEYS that trusts this gateway."""
        return _public_key_value(self.private_key)

    def claims(
        self,
        *,
        audience: str | list[str],
        tenant_id: str | None = "tenant-a",
        user_id: str | None = "user-1",
        role: str | None = "tenant_user",
        roles: list[str] | None = None,
        clearance: str | None = "internal",
        request_id: str | None = "req-1",
        issuer: str = ISSUER,
        issued_at: float | None = None,
        ttl: float = 60,
    ) -> dict:
        """The claims the gateway signs; tests change entries to build refused tokens."""
        issued_at = time.time() if issued_at is None else issued_at
        claims: dict = {
            "iss": issuer,
            "aud": audience,
            "iat": int(issued_at),
            "exp": int(issued_at + ttl),
            "roles": roles or [],
        }
        optional = {
            "tenant": tenant_id,
            "sub": user_id,
            "role": role,
            "clearance": clearance,
            "rid": request_id,
        }
        claims.update({k: v for k, v in optional.items() if v is not None})
        return claims

    def sign(self, claims: dict, *, token_type: str | None = TOKEN_TYPE) -> str:
        headers = {"typ": token_type} if token_type is not None else {"typ": None}
        return jwt.encode(claims, self.private_key, algorithm=ALGORITHM, headers=headers)

    def token(self, *, audience: str, **identity) -> str:
        return self.sign(self.claims(audience=audience, **identity))

    def headers(self, *, audience: str, **identity) -> dict[str, str]:
        """The headers of a request the gateway forwards for this identity."""
        return {IDENTITY_HEADER: self.token(audience=audience, **identity)}


@dataclass(frozen=True)
class TestService:
    """A calling backend (`name`) with a key pair generated for a test run."""

    __test__ = False  # not a pytest test class

    name: str = "admin-service"
    private_key: ec.EllipticCurvePrivateKey = field(
        default_factory=lambda: ec.generate_private_key(ec.SECP256R1())
    )

    @property
    def public_keys_entry(self) -> str:
        """This service's entry in INTERNAL_SERVICE_PUBLIC_KEYS: `name=key`."""
        return f"{self.name}={_public_key_value(self.private_key)}"

    @property
    def private_key_value(self) -> str:
        """The value of INTERNAL_SERVICE_PRIVATE_KEY for this service."""
        der = self.private_key.private_bytes(
            serialization.Encoding.DER,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        return base64.b64encode(der).decode("ascii")

    def token(self, *, audience: str, tenant_id: str = "tenant-a", now: float | None = None) -> str:
        return sign_service_token(
            issuer=self.name,
            audience=audience,
            tenant_id=tenant_id,
            private_key=self.private_key,
            now=now,
        )

    def sign(self, claims: dict, *, token_type: str | None = SERVICE_TOKEN_TYPE) -> str:
        """A token over exactly these claims, for building ones a backend must refuse."""
        return jwt.encode(
            claims, self.private_key, algorithm=ALGORITHM, headers={"typ": token_type}
        )

    def headers(self, *, audience: str, tenant_id: str = "tenant-a") -> dict[str, str]:
        """The headers of a request this service sends to `audience` for a tenant."""
        return {SERVICE_TOKEN_HEADER: self.token(audience=audience, tenant_id=tenant_id)}
