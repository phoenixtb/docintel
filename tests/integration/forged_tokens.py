"""
Tokens an attacker can make from a real access token without the identity provider's
private key. Every function returns a compact JWT the gateway has to refuse.

Pure functions: no network, no clock. Used by run_authz_suite.py; tested in
test_authz_suite.py.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa


def _b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def _unb64(part: str) -> bytes:
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def parts(token: str) -> tuple[dict, dict, str]:
    """Header, claims and the signature part (still encoded) of a compact JWT."""
    header, payload, signature = token.split(".")
    return json.loads(_unb64(header)), json.loads(_unb64(payload)), signature


def _encode(obj: dict) -> str:
    return _b64(json.dumps(obj, separators=(",", ":")).encode())


def with_changed_claims(token: str, changes: dict) -> str:
    """The real header and signature around claims the signature does not cover."""
    header, claims, signature = token.split(".")
    forged = {**json.loads(_unb64(claims)), **changes}
    return f"{header}.{_encode(forged)}.{signature}"


def unsigned(token: str, changes: dict | None = None) -> str:
    """`alg: none` and an empty signature."""
    header, claims, _ = parts(token)
    return f"{_encode({**header, 'alg': 'none'})}.{_encode({**claims, **(changes or {})})}."


def signed_with_another_key(token: str, changes: dict | None = None) -> str:
    """The same header (key id included) and claims, signed by a key made here."""
    header, claims, _ = parts(token)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    extra = {name: value for name, value in header.items() if name not in ("alg", "typ")}
    return jwt.encode({**claims, **(changes or {})}, key, algorithm="RS256", headers=extra)


def signed_with_embedded_key(token: str, changes: dict | None = None) -> str:
    """Signed by a key made here whose public half travels in the `jwk` header."""
    header, claims, _ = parts(token)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    public_jwk = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(key.public_key()))
    extra = {name: value for name, value in header.items() if name not in ("alg", "typ")}
    extra["jwk"] = {**public_jwk, "kid": header.get("kid"), "use": "sig", "alg": "RS256"}
    return jwt.encode({**claims, **(changes or {})}, key, algorithm="RS256", headers=extra)


def signed_with_key_set_url(token: str, url: str, changes: dict | None = None) -> str:
    """Signed by a key made here, with a `jku` header telling the verifier where to fetch keys."""
    header, claims, _ = parts(token)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    extra = {name: value for name, value in header.items() if name not in ("alg", "typ")}
    extra["jku"] = url
    return jwt.encode({**claims, **(changes or {})}, key, algorithm="RS256", headers=extra)


def public_pem(public_jwk: dict) -> bytes:
    """A key of the provider's key set as PEM (SubjectPublicKeyInfo)."""
    public_key = jwt.algorithms.RSAAlgorithm.from_jwk(json.dumps(public_jwk))
    return public_key.public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )


def hmac_signature(signing_input: str, secret: bytes) -> str:
    return _b64(hmac.new(secret, signing_input.encode(), hashlib.sha256).digest())


def hmac_signed_with_public_key(token: str, public_jwk: dict, changes: dict | None = None) -> str:
    """
    Algorithm confusion: HS256 with the provider's *public* key (PEM) as the secret.
    A verifier that takes the algorithm from the token and the key from its key set
    accepts this. Built by hand: PyJWT refuses to use a PEM key as an HMAC secret.
    """
    header, claims, _ = parts(token)
    signing_input = f"{_encode({**header, 'alg': 'HS256'})}.{_encode({**claims, **(changes or {})})}"
    return f"{signing_input}.{hmac_signature(signing_input, public_pem(public_jwk))}"


def with_truncated_signature(token: str) -> str:
    """The real token with the second half of its signature cut off."""
    header, claims, signature = token.split(".")
    return f"{header}.{claims}.{signature[: len(signature) // 2]}"
