"""The shared internal-auth verifier (docs/contracts/internal-auth.md)."""

import base64
import json
import time
from pathlib import Path

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from docintel_common.identity_testing import TestGateway
from docintel_common.internal_auth import (
    LEAST_PRIVILEGED_ROLE,
    MAX_TOKEN_LENGTH,
    CallerKind,
    CallerRefused,
    VerifiedCaller,
    authenticate_request,
    compute_service_token,
    load_identity_public_keys,
    verify_identity_token,
    verify_service_token,
)

SECRET = "test-secret"
AUDIENCE = "rag-service"
NOW = 1_768_471_200.0  # 2026-01-15T10:00:00Z

GATEWAY = TestGateway()
OTHER_GATEWAY = TestGateway()
KEYS = load_identity_public_keys(GATEWAY.public_keys_value)


def claims(**overrides) -> dict:
    return GATEWAY.claims(**{"audience": AUDIENCE, "issued_at": NOW, **overrides})


def verify(token: str, *, keys=KEYS, now: float = NOW, audience: str = AUDIENCE) -> VerifiedCaller:
    return verify_identity_token(token, audience=audience, public_keys=keys, now=now)


def refusal(token: str, **kwargs) -> str:
    with pytest.raises(CallerRefused) as refused:
        verify(token, **kwargs)
    return refused.value.reason


def spki(key) -> str:
    der = key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return base64.b64encode(der).decode()


# ---- Identity token: what a valid one yields --------------------------------------------


def test_returns_every_signed_field_of_a_valid_token():
    token = GATEWAY.sign(
        claims(
            tenant_id="acme",
            user_id="u7",
            role="tenant_admin",
            roles=["documents:r", "documents:w"],
            clearance="confidential",
            request_id="req-9",
        )
        | {"email": "a@example.test", "name": "Ada"}
    )

    assert verify(token) == VerifiedCaller(
        kind=CallerKind.GATEWAY,
        tenant_id="acme",
        user_id="u7",
        role="tenant_admin",
        roles=("documents:r", "documents:w"),
        clearance="confidential",
        email="a@example.test",
        name="Ada",
        request_id="req-9",
    )


def test_accepts_a_token_without_a_user_as_a_machine_token_has_none():
    assert verify(GATEWAY.sign(claims(user_id=None))).user_id == ""


def test_passes_on_a_token_without_a_tenant_with_an_empty_tenant_for_the_service_to_refuse():
    assert verify(GATEWAY.sign(claims(tenant_id=None))).tenant_id == ""


def test_accepts_the_audience_as_a_one_element_list():
    assert verify(GATEWAY.sign(claims(audience=[AUDIENCE]))).tenant_id == "tenant-a"


# ---- Identity token: signature ----------------------------------------------------------


def test_refuses_a_token_signed_by_a_key_that_is_not_configured():
    assert refusal(OTHER_GATEWAY.sign(claims())) == "signature matches no configured key"


def test_accepts_a_token_signed_by_any_configured_key_so_a_key_can_be_rotated():
    both = load_identity_public_keys(
        f"{OTHER_GATEWAY.public_keys_value} , {GATEWAY.public_keys_value}"
    )

    assert verify(GATEWAY.sign(claims()), keys=both).tenant_id == "tenant-a"
    assert verify(OTHER_GATEWAY.sign(claims()), keys=both).tenant_id == "tenant-a"


def test_refuses_a_token_whose_payload_was_changed_after_signing():
    header, _, signature = GATEWAY.sign(claims(role="tenant_user")).split(".")
    forged = (
        base64.urlsafe_b64encode(json.dumps(claims(role="platform_admin")).encode())
        .rstrip(b"=")
        .decode()
    )

    assert refusal(f"{header}.{forged}.{signature}") == "signature matches no configured key"


def test_refuses_a_token_signed_with_hmac_using_the_public_key_bytes_as_the_secret():
    # The classic algorithm confusion: the public key is not secret, so anyone can do this.
    # PyJWT refuses to sign this way, so the token is assembled by hand.
    import hashlib
    import hmac

    def b64url(raw: bytes) -> str:
        return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()

    public_der = base64.b64decode(GATEWAY.public_keys_value)
    header = b64url(json.dumps({"alg": "HS256", "typ": "docintel-identity+jwt"}).encode())
    payload = b64url(json.dumps(claims()).encode())
    mac = hmac.new(public_der, f"{header}.{payload}".encode(), hashlib.sha256).digest()
    token = f"{header}.{payload}.{b64url(mac)}"

    assert refusal(token) == "algorithm is not ES256"


def test_refuses_an_unsigned_token():
    token = jwt.encode(claims(), None, algorithm="none", headers={"typ": "docintel-identity+jwt"})

    assert refusal(token) == "algorithm is not ES256"


def test_refuses_a_jwt_of_another_type_such_as_a_users_access_token():
    assert refusal(GATEWAY.sign(claims(), token_type="JWT")) == (
        "token type is not docintel-identity+jwt"
    )
    assert refusal(GATEWAY.sign(claims(), token_type=None)) == (
        "token type is not docintel-identity+jwt"
    )


def test_refuses_text_that_is_not_a_token_and_an_oversized_header():
    assert refusal("not-a-token") == "not a signed JWT"
    assert refusal("") == "not a signed JWT"
    assert refusal("a" * (MAX_TOKEN_LENGTH + 1)) == "token too long"


def test_refuses_every_token_when_no_key_is_configured():
    assert refusal(GATEWAY.sign(claims()), keys=()) == "no identity public key configured"


# ---- Identity token: claims -------------------------------------------------------------


def test_refuses_a_token_issued_for_another_service():
    assert refusal(GATEWAY.sign(claims(audience="document-service"))) == (
        "audience is not rag-service"
    )


def test_refuses_a_token_issued_for_several_services_this_one_among_them():
    token = GATEWAY.sign(claims(audience=["rag-service", "document-service"]))

    assert refusal(token) == "audience is not rag-service"


def test_refuses_a_token_without_an_audience():
    without = claims()
    del without["aud"]

    assert refusal(GATEWAY.sign(without)) == "audience is not rag-service"


def test_refuses_a_token_from_another_issuer():
    assert refusal(GATEWAY.sign(claims(issuer="someone-else"))) == "issuer is not docintel-gateway"


def test_refuses_an_expired_token():
    assert refusal(GATEWAY.sign(claims(issued_at=NOW - 66))) == "expired"


def test_accepts_a_token_that_expired_within_the_clock_skew():
    assert verify(GATEWAY.sign(claims(issued_at=NOW - 63))).tenant_id == "tenant-a"


def test_refuses_a_token_issued_in_the_future():
    assert refusal(GATEWAY.sign(claims(issued_at=NOW + 30))) == "issued in the future"


def test_refuses_a_token_valid_for_longer_than_five_minutes():
    assert refusal(GATEWAY.sign(claims(ttl=301))) == "lifetime longer than 300s"


@pytest.mark.parametrize("missing", ["exp", "iat"])
def test_refuses_a_token_without_an_expiry_or_an_issue_time(missing):
    without = claims()
    del without[missing]

    assert refusal(GATEWAY.sign(without)) == f"no {missing}"


def test_refuses_a_token_without_a_role():
    assert refusal(GATEWAY.sign(claims(role=None))) == "no role"


@pytest.mark.parametrize(
    "wrong",
    [
        {"roles": "documents:delete_all"},
        {"roles": ["documents:r", 7]},
        {"tenant": 7},
        {"role": ["platform_admin"]},
        {"sub": 7},
        {"exp": "tomorrow"},
        {"iat": True},
        {"exp": NOW + 60.5},
        {"roles": None},
        {"clearance": {"level": "secret"}},
    ],
)
def test_refuses_a_claim_of_the_wrong_type(wrong):
    assert refusal(GATEWAY.sign(claims() | wrong)) == "a claim has the wrong type"


@pytest.mark.parametrize("never", [float("nan"), float("inf")])
def test_refuses_an_expiry_that_is_not_a_json_number_and_would_never_pass(never):
    # NaN compares false against every time: read as a number it would never expire.
    assert refusal(GATEWAY.sign(claims() | {"exp": never})) == "claims are not a JSON object"


def test_refuses_an_expiry_too_large_for_a_float_without_raising():
    assert refusal(GATEWAY.sign(claims() | {"iat": 10**400, "exp": 10**400})) == (
        "issued in the future"
    )


def test_refuses_a_payload_that_names_a_claim_twice():
    # json.loads would keep the second role; the Kotlin verifiers refuse the token.
    payload = json.dumps(claims())[:-1] + ', "role": "platform_admin"}'
    token = jwt.PyJWS().encode(
        payload.encode(),
        GATEWAY.private_key,
        algorithm="ES256",
        headers={"typ": "docintel-identity+jwt"},
    )

    assert refusal(token) == "claims are not a JSON object"


def test_uses_the_wall_clock_when_no_time_is_given():
    fresh = GATEWAY.sign(GATEWAY.claims(audience=AUDIENCE))
    stale = GATEWAY.sign(GATEWAY.claims(audience=AUDIENCE, issued_at=time.time() - 600))

    assert verify_identity_token(fresh, audience=AUDIENCE, public_keys=KEYS).tenant_id == "tenant-a"
    with pytest.raises(CallerRefused):
        verify_identity_token(stale, audience=AUDIENCE, public_keys=KEYS)


# ---- Contract vectors: the same tokens every signer and verifier is tested against ------

VECTORS = json.loads(
    (Path(__file__).parent / "fixtures" / "internal-auth.vectors.json").read_text("utf-8")
)
VECTOR_KEYS = load_identity_public_keys(VECTORS["public_key"])


@pytest.mark.parametrize("signer", ["gateway", "python"])
def test_verifies_the_contract_vector_whichever_library_signed_it(signer):
    caller = verify_identity_token(
        VECTORS["tokens"][signer],
        audience=VECTORS["audience"],
        public_keys=VECTOR_KEYS,
        now=VECTORS["valid_at"],
    )

    expected = VECTORS["identity"]
    assert caller == VerifiedCaller(
        kind=CallerKind.GATEWAY,
        tenant_id=expected["tenant_id"],
        user_id=expected["user_id"],
        role=expected["role"],
        roles=tuple(expected["roles"]),
        clearance=expected["clearance"],
        email=expected["email"],
        name=expected["name"],
        request_id=expected["request_id"],
    )


@pytest.mark.parametrize("signer", ["gateway", "python"])
def test_refuses_the_contract_vector_once_expired_and_for_another_audience(signer):
    token = VECTORS["tokens"][signer]

    with pytest.raises(CallerRefused, match="expired"):
        verify_identity_token(
            token,
            audience=VECTORS["audience"],
            public_keys=VECTOR_KEYS,
            now=VECTORS["expired_at"],
        )
    with pytest.raises(CallerRefused, match="audience"):
        verify_identity_token(
            token, audience="rag-service", public_keys=VECTOR_KEYS, now=VECTORS["valid_at"]
        )


def test_the_python_test_signer_produces_the_claims_of_the_contract_vector():
    # TestGateway stands in for the gateway in every Python service's tests; if it drifted
    # from what the gateway signs, those tests would prove nothing about real requests.
    def unverified(token: str) -> tuple[dict, dict]:
        return jwt.get_unverified_header(token), jwt.decode(
            token, options={"verify_signature": False}
        )

    assert unverified(VECTORS["tokens"]["python"]) == unverified(VECTORS["tokens"]["gateway"])


# ---- Public keys ------------------------------------------------------------------------


def test_loads_one_or_several_keys_ignoring_spaces_and_empty_entries():
    assert len(load_identity_public_keys(GATEWAY.public_keys_value)) == 1
    two = f" {GATEWAY.public_keys_value},, {OTHER_GATEWAY.public_keys_value} "
    assert len(load_identity_public_keys(two)) == 2


@pytest.mark.parametrize("value", ["", "  ", ","])
def test_refuses_to_load_no_key_at_all(value):
    with pytest.raises(ValueError, match="INTERNAL_IDENTITY_PUBLIC_KEYS is not set"):
        load_identity_public_keys(value)


def test_refuses_to_load_text_that_is_not_a_key():
    with pytest.raises(ValueError, match=r"\[0\] is not a base64 SPKI DER public key"):
        load_identity_public_keys("not base64 !")
    with pytest.raises(ValueError, match=r"\[1\] is not a base64 SPKI DER public key"):
        load_identity_public_keys(f"{GATEWAY.public_keys_value},{base64.b64encode(b'x').decode()}")


def test_refuses_to_load_a_key_of_another_kind():
    p384 = ec.generate_private_key(ec.SECP384R1())
    rsa_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)

    with pytest.raises(ValueError, match="not an EC P-256 key"):
        load_identity_public_keys(spki(p384))
    with pytest.raises(ValueError, match="not an EC P-256 key"):
        load_identity_public_keys(spki(rsa_key))


# ---- Service token ----------------------------------------------------------------------


def test_service_token_verifies_for_its_own_tenant():
    assert verify_service_token(compute_service_token("acme", SECRET), "acme", SECRET)


def test_service_token_is_refused_for_another_tenant():
    assert not verify_service_token(compute_service_token("acme", SECRET), "victim", SECRET)


def test_service_token_signed_with_another_secret_is_refused():
    assert not verify_service_token(compute_service_token("acme", "other"), "acme", SECRET)


def test_tampered_service_token_is_refused():
    token = compute_service_token("acme", SECRET)
    tampered = token[:-1] + ("0" if token[-1] != "0" else "1")

    assert not verify_service_token(tampered, "acme", SECRET)


def test_service_token_for_a_tenant_id_containing_the_separator_is_refused():
    assert not verify_service_token(compute_service_token("a:b", SECRET), "a:b", SECRET)


def test_empty_token_or_secret_is_refused():
    assert not verify_service_token("", "acme", SECRET)
    assert not verify_service_token(compute_service_token("acme", ""), "acme", "")


def test_non_ascii_service_token_is_refused_without_raising():
    assert not verify_service_token("tökén", "acme", SECRET)


def test_service_token_is_hmac_sha256_over_the_tenant_between_two_colons():
    # The wire format document-service and admin-service compute in Kotlin (HmacUtils).
    import hashlib
    import hmac

    expected = hmac.new(SECRET.encode(), b":acme:", hashlib.sha256).hexdigest()

    assert compute_service_token("acme", SECRET) == expected


# ---- A request --------------------------------------------------------------------------


def authenticate(headers: dict, *, secret: str = SECRET, now: float = NOW) -> VerifiedCaller:
    return authenticate_request(
        headers, audience=AUDIENCE, public_keys=KEYS, secret=secret, now=now
    )


def service_headers(tenant_id: str = "acme") -> dict:
    return {
        "X-Tenant-Id": tenant_id,
        "X-Internal-Service-Token": compute_service_token(tenant_id, SECRET),
    }


def test_a_request_with_the_gateways_token_is_a_gateway_caller_with_the_signed_identity():
    token = GATEWAY.sign(claims(tenant_id="acme", user_id="u7", role="tenant_admin"))

    caller = authenticate({"X-Internal-Identity": token})

    assert (caller.kind, caller.tenant_id, caller.user_id, caller.role) == (
        CallerKind.GATEWAY,
        "acme",
        "u7",
        "tenant_admin",
    )


def test_identity_headers_beside_the_token_change_nothing():
    token = GATEWAY.sign(claims(tenant_id="acme", user_id="u7", role="tenant_user"))

    caller = authenticate(
        {
            "X-Internal-Identity": token,
            "X-Tenant-Id": "victim",
            "X-User-Id": "u8",
            "X-User-Role": "platform_admin",
            "X-User-Roles": "documents:delete_all",
        }
    )

    assert (caller.tenant_id, caller.user_id, caller.role, caller.roles) == (
        "acme",
        "u7",
        "tenant_user",
        (),
    )


def test_a_request_with_a_service_token_is_a_service_caller_for_the_signed_tenant():
    assert authenticate(service_headers("acme")) == VerifiedCaller(
        kind=CallerKind.SERVICE, tenant_id="acme"
    )


def test_a_service_caller_has_no_user_role_or_permissions_whatever_headers_it_sends():
    caller = authenticate(
        service_headers("acme")
        | {
            "X-User-Id": "u7",
            "X-User-Role": "platform_admin",
            "X-User-Roles": "documents:delete_all",
            "X-User-Clearance": "restricted",
        }
    )

    assert (caller.user_id, caller.role, caller.roles, caller.clearance) == (
        "",
        LEAST_PRIVILEGED_ROLE,
        (),
        None,
    )


def test_a_service_token_without_a_tenant_header_is_a_caller_without_a_tenant():
    headers = {"X-Internal-Service-Token": compute_service_token("", SECRET)}

    assert authenticate(headers).tenant_id == ""


def test_an_invalid_identity_token_is_refused_even_beside_a_valid_service_token():
    headers = service_headers() | {"X-Internal-Identity": OTHER_GATEWAY.sign(claims())}

    with pytest.raises(CallerRefused, match="signature matches no configured key"):
        authenticate(headers)


def test_the_retired_gateway_form_hmac_is_refused():
    import hashlib
    import hmac

    token = hmac.new(SECRET.encode(), b"req-1:acme:u7", hashlib.sha256).hexdigest()
    headers = {
        "X-Request-Id": "req-1",
        "X-Tenant-Id": "acme",
        "X-User-Id": "u7",
        "X-Internal-Service-Token": token,
    }

    with pytest.raises(CallerRefused, match="invalid X-Internal-Service-Token"):
        authenticate(headers)


def test_a_request_with_no_credentials_is_refused():
    with pytest.raises(CallerRefused, match="neither"):
        authenticate({"X-Tenant-Id": "acme", "X-User-Id": "u7", "X-User-Role": "platform_admin"})


def test_a_service_token_is_refused_when_no_secret_is_configured():
    with pytest.raises(CallerRefused, match="INTERNAL_GATEWAY_SECRET is not set"):
        authenticate(service_headers(), secret="")


def test_the_gateways_token_is_accepted_when_no_service_secret_is_configured():
    caller = authenticate({"X-Internal-Identity": GATEWAY.sign(claims())}, secret="")

    assert caller.kind is CallerKind.GATEWAY


def test_header_names_are_matched_without_regard_to_case():
    lower = {k.lower(): v for k, v in service_headers("acme").items()}
    upper = {"X-INTERNAL-IDENTITY": GATEWAY.sign(claims(tenant_id="acme"))}

    assert authenticate(lower).tenant_id == "acme"
    assert authenticate(upper).kind is CallerKind.GATEWAY
