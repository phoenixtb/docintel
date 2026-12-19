"""
Unit tests for the authorisation suite's own logic: the forged-token builders and the
rule that turns a status code into a verdict. No network; the "identity provider" is
an RSA key made in the test.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa

import forged_tokens
from run_authz_suite import ALLOWED, OTHER_TENANT, UNREACHABLE, matrix, verdict

CLAIMS = {"sub": "user-1", "aud": ["project-1"], "tenant_id": "acme", "role": "tenant_user"}


@pytest.fixture(scope="module")
def provider_key() -> rsa.RSAPrivateKey:
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


@pytest.fixture(scope="module")
def token(provider_key) -> str:
    return jwt.encode(CLAIMS, provider_key, algorithm="RS256", headers={"kid": "key-1"})


def verify(token: str, provider_key, algorithms=("RS256",)) -> dict:
    """What a correct verifier does: the provider's public key, RS256 only."""
    return jwt.decode(token, provider_key.public_key(), algorithms=list(algorithms), audience="project-1")


def test_the_untouched_token_verifies(token, provider_key):
    assert verify(token, provider_key)["tenant_id"] == "acme"


def test_parts_returns_header_claims_and_signature(token):
    header, claims, signature = forged_tokens.parts(token)
    assert header["kid"] == "key-1" and header["alg"] == "RS256"
    assert claims == CLAIMS
    assert signature == token.split(".")[2]


def test_changed_claims_keep_header_and_signature_and_no_longer_verify(token, provider_key):
    forged = forged_tokens.with_changed_claims(token, {"role": "platform_admin"})
    assert forged.split(".")[0] == token.split(".")[0]
    assert forged.split(".")[2] == token.split(".")[2]
    assert forged_tokens.parts(forged)[1] == {**CLAIMS, "role": "platform_admin"}
    with pytest.raises(jwt.InvalidSignatureError):
        verify(forged, provider_key)


def test_unsigned_token_declares_alg_none_and_has_no_signature(token, provider_key):
    forged = forged_tokens.unsigned(token, {"tenant_id": "other"})
    header, claims, signature = forged_tokens.parts(forged)
    assert header == {"alg": "none", "typ": "JWT", "kid": "key-1"}
    assert claims["tenant_id"] == "other" and signature == ""
    with pytest.raises(jwt.InvalidTokenError):
        verify(forged, provider_key)


def test_token_signed_with_another_key_keeps_key_id_and_claims(token, provider_key):
    forged = forged_tokens.signed_with_another_key(token)
    header, claims, signature = forged_tokens.parts(forged)
    assert header["kid"] == "key-1" and header["alg"] == "RS256"
    assert claims == CLAIMS
    assert signature != token.split(".")[2]
    with pytest.raises(jwt.InvalidSignatureError):
        verify(forged, provider_key)


def test_token_with_embedded_key_verifies_only_against_the_key_it_carries(token, provider_key):
    forged = forged_tokens.signed_with_embedded_key(token, {"role": "platform_admin"})
    header, claims, _ = forged_tokens.parts(forged)
    assert header["kid"] == "key-1" and header["jwk"]["kty"] == "RSA"
    assert claims["role"] == "platform_admin"
    carried = jwt.algorithms.RSAAlgorithm.from_jwk(json.dumps(header["jwk"]))
    assert jwt.decode(forged, carried, algorithms=["RS256"], audience="project-1")["role"] == "platform_admin"
    with pytest.raises(jwt.InvalidSignatureError):
        verify(forged, provider_key)


def test_token_with_key_set_url_names_the_url_and_does_not_verify(token, provider_key):
    forged = forged_tokens.signed_with_key_set_url(token, "https://keys.invalid/jwks.json")
    header, claims, _ = forged_tokens.parts(forged)
    assert header["jku"] == "https://keys.invalid/jwks.json" and header["kid"] == "key-1"
    assert claims == CLAIMS
    with pytest.raises(jwt.InvalidSignatureError):
        verify(forged, provider_key)


def test_hmac_token_is_valid_for_a_verifier_that_uses_the_public_key_as_a_secret(token, provider_key):
    public_jwk = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(provider_key.public_key()))
    forged = forged_tokens.hmac_signed_with_public_key(token, public_jwk, {"role": "platform_admin"})
    header, claims, _ = forged_tokens.parts(forged)
    assert header["alg"] == "HS256" and header["kid"] == "key-1"
    assert claims["role"] == "platform_admin"
    # The forgery is a real one: a verifier that uses the public key's PEM as an HMAC secret,
    # computed here without the builder's helpers, arrives at the same signature.
    signing_input, signature = forged.rsplit(".", 1)
    pem = provider_key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    confused = hmac.new(pem, signing_input.encode(), hashlib.sha256).digest()
    assert signature == base64.urlsafe_b64encode(confused).rstrip(b"=").decode()
    # A verifier pinned to RS256 refuses it.
    with pytest.raises(jwt.InvalidAlgorithmError):
        verify(forged, provider_key)


def test_truncated_signature_is_shorter_and_does_not_verify(token, provider_key):
    forged = forged_tokens.with_truncated_signature(token)
    assert forged.rsplit(".", 1)[0] == token.rsplit(".", 1)[0]
    assert 0 < len(forged.split(".")[2]) < len(token.split(".")[2])
    with pytest.raises(jwt.InvalidTokenError):
        verify(forged, provider_key)


@pytest.mark.parametrize(
    "expected,status,missing,passes",
    [
        ("401", 401, False, True),
        ("401", 403, False, False),
        ("401", 200, False, False),
        ("403", 403, False, True),
        ("403", 404, False, False),
        ("403", 200, False, False),
        (ALLOWED, 200, False, True),
        (ALLOWED, 422, False, True),
        (ALLOWED, 401, False, False),
        (ALLOWED, 403, False, False),
        (ALLOWED, 404, False, False),
        (ALLOWED, 404, True, True),
        (ALLOWED, 403, True, False),
        (UNREACHABLE, 403, False, True),
        (UNREACHABLE, 404, False, True),
        (UNREACHABLE, 200, False, False),
        (UNREACHABLE, 401, False, False),
        (UNREACHABLE, 500, False, False),
        (ALLOWED, 500, False, False),
        (ALLOWED, 502, False, False),
        (ALLOWED, 503, False, False),
        (ALLOWED, 504, True, False),
    ],
)
def test_verdict(expected, status, missing, passes):
    assert verdict(expected, status, missing) is passes


def test_every_matrix_row_refuses_the_anonymous_caller():
    assert all(row.anonymous == "401" for row in matrix("acme"))


def test_no_matrix_row_lets_the_reader_do_what_the_admin_may_not():
    for row in matrix("acme"):
        if row.reader == ALLOWED and row.admin is not None:
            assert row.admin == ALLOWED, row.path


def test_the_admin_is_refused_on_every_row_that_names_another_tenant():
    rows = [row for row in matrix("acme") if OTHER_TENANT in row.path]
    assert len(rows) >= 10
    assert all(row.admin == "403" and row.reader == "403" for row in rows)


def test_matrix_rows_are_distinct_and_name_the_tenant_given():
    rows = matrix("acme")
    keys = [(row.method, row.path) for row in rows]
    assert len(keys) == len(set(keys))
    assert ("GET", "/api/v1/tenants/acme/settings") in keys
