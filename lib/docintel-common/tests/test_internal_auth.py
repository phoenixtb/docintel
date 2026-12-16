"""The shared internal-auth verifier (docs/contracts/internal-auth.md)."""

import base64
import json
import time
from pathlib import Path

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from docintel_common.identity_testing import TestGateway, TestService
from docintel_common.internal_auth import (
    LEAST_PRIVILEGED_ROLE,
    MAX_TOKEN_LENGTH,
    CallerKind,
    CallerRefused,
    VerifiedCaller,
    authenticate_request,
    load_identity_public_keys,
    load_service_private_key,
    load_service_public_keys,
    sign_service_token,
    verify_identity_token,
    verify_service_token,
)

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

ADMIN = TestService("admin-service")
LOADER = TestService("data-loader")
STRANGER = TestService("ingestion-service")
SERVICE_KEYS = load_service_public_keys(f"{ADMIN.public_keys_entry};{LOADER.public_keys_entry}")


def verify_service(token: str, *, keys=SERVICE_KEYS, now: float = NOW) -> VerifiedCaller:
    return verify_service_token(token, audience=AUDIENCE, service_keys=keys, now=now)


def service_refusal(token: str, **kwargs) -> str:
    with pytest.raises(CallerRefused) as refused:
        verify_service(token, **kwargs)
    return refused.value.reason


def service_claims(service: TestService = ADMIN, **overrides) -> dict:
    return {
        "iss": service.name,
        "aud": AUDIENCE,
        "tenant": "acme",
        "iat": int(NOW),
        "exp": int(NOW) + 60,
    } | overrides


def test_a_service_token_yields_the_tenant_and_the_service_that_signed_it():
    token = ADMIN.token(audience=AUDIENCE, tenant_id="acme", now=NOW)

    assert verify_service(token) == VerifiedCaller(
        kind=CallerKind.SERVICE, tenant_id="acme", service="admin-service"
    )


def test_a_service_caller_has_no_user_and_the_least_privileged_role():
    caller = verify_service(
        ADMIN.sign(service_claims(sub="u7", role="platform_admin", roles=["x"]))
    )

    assert (caller.user_id, caller.role, caller.roles) == ("", LEAST_PRIVILEGED_ROLE, ())


def test_a_service_token_is_valid_for_sixty_seconds():
    token = sign_service_token(
        issuer="admin-service",
        audience=AUDIENCE,
        tenant_id="acme",
        private_key=ADMIN.private_key,
        now=NOW,
    )
    payload = jwt.decode(token, options={"verify_signature": False})

    assert jwt.get_unverified_header(token) == {"alg": "ES256", "typ": "docintel-service+jwt"}
    assert payload == {
        "iss": "admin-service",
        "aud": AUDIENCE,
        "tenant": "acme",
        "iat": int(NOW),
        "exp": int(NOW) + 60,
    }
    assert service_refusal(token, now=NOW + 66) == "expired"


def test_a_service_token_without_a_tenant_is_a_caller_without_a_tenant():
    assert verify_service(ADMIN.token(audience=AUDIENCE, tenant_id="", now=NOW)).tenant_id == ""


def test_refuses_a_service_this_backend_was_not_given_a_key_for():
    token = STRANGER.token(audience=AUDIENCE, now=NOW)

    assert service_refusal(token) == "signature matches no configured key"


def test_refuses_a_service_that_signs_as_another():
    # data-loader is trusted here, but only as data-loader.
    forged = LOADER.sign(service_claims(ADMIN))

    assert service_refusal(forged) == "issuer is not data-loader"


def test_refuses_a_service_token_issued_for_another_backend():
    token = ADMIN.token(audience="document-service", now=NOW)

    assert service_refusal(token) == f"audience is not {AUDIENCE}"


def test_refuses_an_expired_or_overlong_service_token():
    assert service_refusal(ADMIN.token(audience=AUDIENCE, now=NOW - 66)) == "expired"
    assert service_refusal(ADMIN.sign(service_claims(exp=int(NOW) + 301))) == (
        "lifetime longer than 300s"
    )


def test_refuses_the_gateways_identity_token_as_a_service_token_and_the_reverse():
    # Even a key trusted for both purposes could not turn one kind of token into the other.
    gateway_as_service = load_service_public_keys(f"docintel-gateway={GATEWAY.public_keys_value}")
    identity = GATEWAY.sign(claims())

    assert service_refusal(identity, keys=gateway_as_service) == (
        "token type is not docintel-service+jwt"
    )
    assert refusal(ADMIN.token(audience=AUDIENCE, now=NOW)) == (
        "token type is not docintel-identity+jwt"
    )


def with_header(token: str, header_json: str) -> str:
    """`token` under exactly this header text; its signature is not what refuses it."""
    header = base64.urlsafe_b64encode(header_json.encode()).rstrip(b"=").decode()
    return header + token[token.index(".") :]


def test_refuses_a_header_that_names_the_token_type_twice():
    # PyJWT would read the last `typ`; the Kotlin verifiers' parser refuses the header.
    twice = '{"alg":"ES256","typ":"docintel-identity+jwt","typ":"docintel-service+jwt"}'
    token = with_header(ADMIN.token(audience=AUDIENCE, now=NOW), twice)

    assert service_refusal(token) == "not a signed JWT"
    assert refusal(with_header(GATEWAY.sign(claims()), twice[:-1] + ',"alg":"ES256"}')) == (
        "not a signed JWT"
    )


@pytest.mark.parametrize("crit", ['["exp"]', "[]", '""', "0", "false", "null", "{}"])
def test_refuses_a_header_with_critical_parameters_whatever_their_value(crit):
    header = '{"alg":"ES256","typ":"docintel-service+jwt","crit":' + crit + "}"

    assert service_refusal(with_header(ADMIN.token(audience=AUDIENCE, now=NOW), header)) == (
        "critical header parameters"
    )


def test_the_signer_leaves_out_a_tenant_that_is_only_spaces():
    token = sign_service_token(
        issuer="admin-service",
        audience=AUDIENCE,
        tenant_id="  ",
        private_key=ADMIN.private_key,
        now=NOW,
    )

    assert "tenant" not in jwt.decode(token, options={"verify_signature": False})


def test_refuses_every_service_token_when_no_service_is_trusted():
    token = ADMIN.token(audience=AUDIENCE, now=NOW)

    assert service_refusal(token, keys=load_service_public_keys("")) == (
        "this service accepts no service callers"
    )


def test_refuses_the_retired_hmac_token():
    import hashlib
    import hmac

    token = hmac.new(b"test-secret", b":acme:", hashlib.sha256).hexdigest()

    assert service_refusal(token) == "not a signed JWT"


def test_accepts_either_key_of_a_service_while_it_rotates():
    old, new = TestService("admin-service"), TestService("admin-service")
    both = f"{old.public_keys_entry},{new.public_keys_entry.split('=', 1)[1]}"
    keys = load_service_public_keys(both)

    assert verify_service(old.token(audience=AUDIENCE, now=NOW), keys=keys).service == (
        "admin-service"
    )
    assert verify_service(new.token(audience=AUDIENCE, now=NOW), keys=keys).service == (
        "admin-service"
    )


@pytest.mark.parametrize("signer", ["kotlin", "python"])
def test_verifies_the_service_contract_vector_whichever_library_signed_it(signer):
    vector = VECTORS["service"]
    keys = load_service_public_keys(f"{vector['issuer']}={vector['public_key']}")
    token = vector["tokens"][signer]

    caller = verify_service_token(
        token, audience=vector["audience"], service_keys=keys, now=VECTORS["valid_at"]
    )

    assert caller == VerifiedCaller(
        kind=CallerKind.SERVICE, tenant_id=vector["tenant"], service=vector["issuer"]
    )
    with pytest.raises(CallerRefused, match="expired"):
        verify_service_token(
            token, audience=vector["audience"], service_keys=keys, now=VECTORS["expired_at"]
        )
    with pytest.raises(CallerRefused, match="audience is not rag-service"):
        verify_service_token(
            token, audience="rag-service", service_keys=keys, now=VECTORS["valid_at"]
        )


def test_the_python_signer_produces_the_claims_of_the_service_contract_vector():
    vector = VECTORS["service"]
    signed = sign_service_token(
        issuer=vector["issuer"],
        audience=vector["audience"],
        tenant_id=vector["tenant"],
        private_key=ADMIN.private_key,
        now=VECTORS["issued_at"],
    )

    for token in (vector["tokens"]["kotlin"], vector["tokens"]["python"]):
        assert jwt.decode(signed, options={"verify_signature": False}) == jwt.decode(
            token, options={"verify_signature": False}
        )
        assert jwt.get_unverified_header(signed) == {
            k: jwt.get_unverified_header(token)[k] for k in ("alg", "typ")
        }


# ---- Service keys -----------------------------------------------------------------------


def test_loads_the_trusted_services_ignoring_spaces_and_empty_entries():
    keys = load_service_public_keys(f" {ADMIN.public_keys_entry} ; ;{LOADER.public_keys_entry};")

    assert sorted(keys) == ["admin-service", "data-loader"]


def test_an_empty_service_key_list_trusts_no_service():
    assert dict(load_service_public_keys("")) == {}


@pytest.mark.parametrize(
    "value, message",
    [
        ("admin-service", "have the form issuer=key"),
        ("=abc", "have the form issuer=key"),
        ("admin-service=", "no key for admin-service"),
        ("admin-service=not-base64!", "is not a base64 SPKI DER public key"),
    ],
)
def test_refuses_a_malformed_service_key_list(value, message):
    with pytest.raises(ValueError, match=message):
        load_service_public_keys(value)


def test_refuses_a_service_named_twice():
    with pytest.raises(ValueError, match="names admin-service twice"):
        load_service_public_keys(f"{ADMIN.public_keys_entry};{ADMIN.public_keys_entry}")


def test_refuses_one_key_listed_for_two_services():
    # The caller is named by whose key verified: the second service could never be reached.
    key = ADMIN.public_keys_entry.split("=", 1)[1]

    with pytest.raises(ValueError, match="lists one key for admin-service and data-loader"):
        load_service_public_keys(f"admin-service={key};data-loader={key}")


def test_loads_this_services_private_key():
    key = load_service_private_key(ADMIN.private_key_value)

    assert key.public_key().public_numbers() == ADMIN.private_key.public_key().public_numbers()


def test_refuses_a_private_key_that_is_no_p256_key_without_quoting_it():
    p384 = ec.generate_private_key(ec.SECP384R1()).private_bytes(
        serialization.Encoding.DER,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )

    with pytest.raises(ValueError, match="is not an EC P-256 key"):
        load_service_private_key(base64.b64encode(p384).decode())
    with pytest.raises(ValueError) as refused:
        load_service_private_key("c2VjcmV0LW1hdGVyaWFs")
    assert "c2VjcmV0" not in str(refused.value)
    assert refused.value.__cause__ is None


# ---- A request --------------------------------------------------------------------------


def authenticate(headers: dict, *, service_keys=SERVICE_KEYS, now: float = NOW) -> VerifiedCaller:
    return authenticate_request(
        headers, audience=AUDIENCE, public_keys=KEYS, service_keys=service_keys, now=now
    )


def service_headers(tenant_id: str = "acme") -> dict:
    return {
        "X-Internal-Service-Token": ADMIN.token(audience=AUDIENCE, tenant_id=tenant_id, now=NOW)
    }


def test_a_request_with_the_gateways_token_is_a_gateway_caller_with_the_signed_identity():
    token = GATEWAY.sign(claims(tenant_id="acme", user_id="u7", role="tenant_admin"))

    caller = authenticate({"X-Internal-Identity": token})

    assert (caller.kind, caller.tenant_id, caller.user_id, caller.role, caller.service) == (
        CallerKind.GATEWAY,
        "acme",
        "u7",
        "tenant_admin",
        "",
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
        kind=CallerKind.SERVICE, tenant_id="acme", service="admin-service"
    )


def test_a_service_caller_has_no_user_role_or_permissions_whatever_headers_it_sends():
    caller = authenticate(
        service_headers("acme")
        | {
            "X-Tenant-Id": "victim",
            "X-User-Id": "u7",
            "X-User-Role": "platform_admin",
            "X-User-Roles": "documents:delete_all",
            "X-User-Clearance": "restricted",
        }
    )

    assert (caller.tenant_id, caller.user_id, caller.role, caller.roles, caller.clearance) == (
        "acme",
        "",
        LEAST_PRIVILEGED_ROLE,
        (),
        None,
    )


def test_an_invalid_identity_token_is_refused_even_beside_a_valid_service_token():
    headers = service_headers() | {"X-Internal-Identity": OTHER_GATEWAY.sign(claims())}

    with pytest.raises(CallerRefused, match="signature matches no configured key"):
        authenticate(headers)


def test_a_request_with_no_credentials_is_refused():
    with pytest.raises(CallerRefused, match="neither"):
        authenticate({"X-Tenant-Id": "acme", "X-User-Id": "u7", "X-User-Role": "platform_admin"})


def test_the_gateways_token_is_accepted_by_a_backend_that_trusts_no_service():
    caller = authenticate(
        {"X-Internal-Identity": GATEWAY.sign(claims())}, service_keys=load_service_public_keys("")
    )

    assert caller.kind is CallerKind.GATEWAY


def test_header_names_are_matched_without_regard_to_case():
    lower = {k.lower(): v for k, v in service_headers("acme").items()}
    upper = {"X-INTERNAL-IDENTITY": GATEWAY.sign(claims(tenant_id="acme"))}

    assert authenticate(lower).tenant_id == "acme"
    assert authenticate(upper).kind is CallerKind.GATEWAY
