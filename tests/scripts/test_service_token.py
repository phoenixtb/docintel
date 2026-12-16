"""
scripts/lib/service_token.py: the operator's service token (docs/contracts/internal-auth.md).

The script signs with the openssl command and no Python dependency; these tests verify its
output with PyJWT, the library the Python backends verify with.

Run with: uv run --no-project --with pytest --with 'pyjwt[crypto]' pytest tests/scripts/test_service_token.py
"""

import base64
import importlib.util
import os
import subprocess
import sys
from pathlib import Path

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

SCRIPT = Path(__file__).resolve().parents[2] / "scripts" / "lib" / "service_token.py"

spec = importlib.util.spec_from_file_location("service_token", SCRIPT)
service_token = importlib.util.module_from_spec(spec)
spec.loader.exec_module(service_token)

NOW = 1_768_471_200


@pytest.fixture(scope="module")
def key() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def private_value(key: ec.EllipticCurvePrivateKey) -> str:
    der = key.private_bytes(
        serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
    )
    return base64.b64encode(der).decode()


def test_signs_a_token_the_backends_library_verifies(key):
    token = service_token.sign_service_token("data-loader", "alpha", private_value(key), now=NOW)

    claims = jwt.decode(
        token,
        key.public_key(),
        algorithms=["ES256"],
        audience="data-loader",
        issuer="operator",
        options={"verify_exp": False, "verify_iat": False},
    )

    assert jwt.get_unverified_header(token) == {"alg": "ES256", "typ": "docintel-service+jwt"}
    assert claims == {
        "iss": "operator",
        "aud": "data-loader",
        "tenant": "alpha",
        "iat": NOW,
        "exp": NOW + 60,
    }


def test_every_signature_verifies_whatever_the_size_of_r_and_s(key):
    # DER drops leading zero bytes and adds one for a high bit; 64 tokens cover both cases.
    for tenant in range(64):
        token = service_token.sign_service_token("data-loader", f"t{tenant}", private_value(key))
        jwt.decode(token, key.public_key(), algorithms=["ES256"], audience="data-loader")


def test_leaves_the_tenant_out_when_there_is_none(key):
    token = service_token.sign_service_token("data-loader", "", private_value(key), now=NOW)

    assert "tenant" not in jwt.decode(token, options={"verify_signature": False})


def test_a_key_of_another_pair_does_not_verify(key):
    other = ec.generate_private_key(ec.SECP256R1())
    token = service_token.sign_service_token("data-loader", "alpha", private_value(other))

    with pytest.raises(jwt.InvalidSignatureError):
        jwt.decode(token, key.public_key(), algorithms=["ES256"], audience="data-loader")


def run_script(*args: str, env: dict[str, str]) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        capture_output=True,
        text=True,
        env={"PATH": os.environ["PATH"], **env},
        check=False,
    )


def test_the_command_reads_the_key_from_the_environment_and_prints_only_the_token(key):
    result = run_script("data-loader", "alpha", env={"SERVICE_KEY_OPERATOR": private_value(key)})

    assert result.returncode == 0, result.stderr
    claims = jwt.decode(
        result.stdout.strip(), key.public_key(), algorithms=["ES256"], audience="data-loader"
    )
    assert (claims["iss"], claims["tenant"]) == ("operator", "alpha")


def test_the_key_file_is_read_when_the_environment_has_no_key(key, tmp_path):
    env_file = tmp_path / ".env"
    env_file.write_text(f"OTHER=1\nSERVICE_KEY_OPERATOR={private_value(key)}\n")

    assert service_token.load_key(env_file) == private_value(key)


def test_a_key_that_is_no_key_stops_the_command_without_echoing_it():
    result = run_script("data-loader", "alpha", env={"SERVICE_KEY_OPERATOR": "bm90LWEta2V5"})

    assert result.returncode != 0
    assert result.stdout == ""
    assert "bm90LWEta2V5" not in result.stderr
    assert "SERVICE_KEY_OPERATOR is not a usable" in result.stderr


def test_the_command_needs_an_audience_and_a_tenant(key):
    result = run_script("data-loader", env={"SERVICE_KEY_OPERATOR": private_value(key)})

    assert result.returncode == 2
    assert result.stdout == ""
