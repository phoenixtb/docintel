#!/usr/bin/env python3
"""
Sign a service token as the operator (docs/contracts/internal-auth.md).

    service_token.py <audience> <tenant>      prints the token on stdout

For the person at this machine who calls a backend directly: scripts/seed-data.sh and the
integration harness call data-loader this way. The token names `operator` as its issuer, one
backend as its audience and one tenant, and is valid for 60 seconds, so callers sign one per
request.

The key is SERVICE_KEY_OPERATOR (base64 PKCS#8 DER, EC P-256), read from the environment or,
failing that, from the .env at the repository root. Standard library and the `openssl`
command only, so it runs before any project environment exists. The private key reaches
openssl through a pipe: it is never a command-line argument and never written to disk.
"""

# The system python3 of a Mac is 3.9, which cannot evaluate `X | None` in a signature.
from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import time
from pathlib import Path

ISSUER = "operator"
KEY_VARIABLE = "SERVICE_KEY_OPERATOR"
TOKEN_TYPE = "docintel-service+jwt"
TTL_SECONDS = 60


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def load_key(env_file: Path | None = None) -> str:
    """SERVICE_KEY_OPERATOR from the environment, else from .env; exits when it is nowhere."""
    value = os.environ.get(KEY_VARIABLE, "").strip()
    if value:
        return value
    env_file = env_file or Path(__file__).resolve().parents[2] / ".env"
    if env_file.is_file():
        for line in env_file.read_text().splitlines():
            if line.startswith(f"{KEY_VARIABLE}="):
                value = line.split("=", 1)[1].strip().strip("\"'")
    if not value:
        sys.exit(f"{KEY_VARIABLE} is not set and not in {env_file}. Run ./scripts/setup.sh first.")
    return value


def _raw_signature(der: bytes) -> bytes:
    """An ECDSA signature as JWS wants it: r and s, 32 bytes each, from openssl's DER SEQUENCE."""

    def integer(at: int) -> tuple[int, int]:
        if der[at] != 0x02:
            raise ValueError("not a DER integer")
        length = der[at + 1]
        start = at + 2
        return int.from_bytes(der[start : start + length], "big"), start + length

    if der[0] != 0x30:
        raise ValueError("not a DER sequence")
    # A P-256 signature is at most 72 bytes, so the sequence length is one byte.
    r, after_r = integer(2)
    s, _ = integer(after_r)
    try:
        return r.to_bytes(32, "big") + s.to_bytes(32, "big")
    except OverflowError:
        raise ValueError("not a P-256 signature") from None


def _sign(signing_input: bytes, private_key: str) -> bytes:
    """ES256 over `signing_input` with openssl; the key goes in through an inherited pipe."""
    pem = (
        "-----BEGIN PRIVATE KEY-----\n"
        + "\n".join(private_key[i : i + 64] for i in range(0, len(private_key), 64))
        + "\n-----END PRIVATE KEY-----\n"
    ).encode("ascii")
    read_end, write_end = os.pipe()
    try:
        try:
            os.write(write_end, pem)
        finally:
            os.close(write_end)
        result = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", f"/dev/fd/{read_end}"],
            input=signing_input,
            capture_output=True,
            pass_fds=(read_end,),
            check=False,
        )
    finally:
        os.close(read_end)
    if result.returncode != 0:
        # openssl's message names the file descriptor, not the key.
        sys.exit(f"{KEY_VARIABLE} is not a usable EC P-256 PKCS#8 key (openssl could not sign).")
    try:
        return _raw_signature(result.stdout)
    except (ValueError, IndexError):
        # A key on a larger curve signs, with integers that do not fit 32 bytes.
        sys.exit(f"{KEY_VARIABLE} is not an EC P-256 key.")


def sign_service_token(
    audience: str, tenant_id: str, private_key: str, now: float | None = None
) -> str:
    issued_at = int(time.time() if now is None else now)
    claims: dict[str, object] = {
        "iss": ISSUER,
        "aud": audience,
        "iat": issued_at,
        "exp": issued_at + TTL_SECONDS,
    }
    if tenant_id.strip():
        claims["tenant"] = tenant_id
    header = {"alg": "ES256", "typ": TOKEN_TYPE}
    signing_input = ".".join(
        _b64url(json.dumps(part, separators=(",", ":")).encode()) for part in (header, claims)
    )
    return f"{signing_input}.{_b64url(_sign(signing_input.encode('ascii'), private_key))}"


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(__doc__.strip().splitlines()[2].strip(), file=sys.stderr)
        return 2
    print(sign_service_token(argv[1], argv[2], load_key()))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
