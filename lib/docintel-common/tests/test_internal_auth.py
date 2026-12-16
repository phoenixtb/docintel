"""The shared internal-token verifier (docs/contracts/internal-auth.md)."""

from docintel_common.internal_auth import (
    CallerKind,
    VerifiedCaller,
    compute_internal_token,
    compute_service_token,
    verify_caller,
    verify_internal_token,
    verify_request_token,
)

SECRET = "test-secret"


def gateway_token(request_id: str, tenant_id: str, user_id: str) -> str:
    return compute_internal_token(request_id, tenant_id, user_id, SECRET)


def test_gateway_token_verifies_for_its_own_request_tenant_and_user():
    token = gateway_token("req-1", "acme", "u7")
    assert verify_request_token(token, "req-1", "acme", "u7", SECRET)


def test_service_token_verifies_without_request_id_or_user():
    token = compute_service_token("acme", SECRET)
    assert verify_request_token(token, "", "acme", "", SECRET)


def test_service_token_verifies_when_the_caller_also_sends_a_request_id_and_user():
    token = compute_service_token("acme", SECRET)
    assert verify_request_token(token, "req-9", "acme", "u7", SECRET)


def test_gateway_token_is_refused_for_another_tenant():
    token = gateway_token("req-1", "acme", "u7")
    assert not verify_request_token(token, "req-1", "victim", "u7", SECRET)


def test_gateway_token_is_refused_for_another_user():
    token = gateway_token("req-1", "acme", "u7")
    assert not verify_request_token(token, "req-1", "acme", "u8", SECRET)


def test_service_token_is_refused_for_another_tenant():
    token = compute_service_token("acme", SECRET)
    assert not verify_request_token(token, "", "victim", "", SECRET)


def test_token_signed_with_another_secret_is_refused():
    token = compute_internal_token("req-1", "acme", "u7", "other-secret")
    assert not verify_request_token(token, "req-1", "acme", "u7", SECRET)


def test_tampered_token_is_refused():
    token = gateway_token("req-1", "acme", "u7")
    tampered = token[:-1] + ("0" if token[-1] != "0" else "1")
    assert not verify_request_token(tampered, "req-1", "acme", "u7", SECRET)


def test_missing_token_or_secret_is_refused():
    token = gateway_token("req-1", "acme", "u7")
    assert not verify_request_token("", "req-1", "acme", "u7", SECRET)
    assert not verify_request_token(token, "req-1", "acme", "u7", "")


def test_non_ascii_token_is_a_refusal_not_an_exception():
    assert not verify_internal_token("é" * 64, "req-1", "acme", "u7", SECRET)
    assert not verify_request_token("tökén", "req-1", "acme", "u7", SECRET)


def test_a_token_over_a_colon_request_id_cannot_be_replayed_with_shifted_fields():
    # Signed "x:victim:acme:u7" for request id "x:victim", tenant "acme", user "u7".
    # Read as request id "x", tenant "victim", user "acme:u7" the bytes are identical.
    token = gateway_token("x:victim", "acme", "u7")
    assert not verify_request_token(token, "x", "victim", "acme:u7", SECRET)


def test_a_token_over_a_colon_tenant_cannot_be_replayed_with_shifted_fields():
    token = gateway_token("req-1", "victim:x", "u7")
    assert not verify_request_token(token, "req-1", "victim", "x:u7", SECRET)


def test_a_colon_in_any_field_is_refused_even_with_a_matching_signature():
    for request_id, tenant_id, user_id in [
        ("x:y", "acme", "u7"),
        ("req-1", "ac:me", "u7"),
        ("req-1", "acme", "u:7"),
    ]:
        token = gateway_token(request_id, tenant_id, user_id)
        assert not verify_request_token(token, request_id, tenant_id, user_id, SECRET)


# ---- Which form matched ------------------------------------------------------------------


def test_a_gateway_token_identifies_a_gateway_caller_with_its_signed_user():
    token = gateway_token("req-1", "acme", "u7")
    assert verify_caller(token, "req-1", "acme", "u7", SECRET) == VerifiedCaller(
        kind=CallerKind.GATEWAY, tenant_id="acme", user_id="u7"
    )


def test_a_service_token_identifies_a_service_caller():
    token = compute_service_token("acme", SECRET)
    assert verify_caller(token, "", "acme", "", SECRET) == VerifiedCaller(
        kind=CallerKind.SERVICE, tenant_id="acme", user_id=""
    )


def test_a_service_caller_never_carries_the_unsigned_user_id_it_sends():
    token = compute_service_token("acme", SECRET)
    caller = verify_caller(token, "req-9", "acme", "u7", SECRET)
    assert caller is not None
    assert caller.kind is CallerKind.SERVICE
    assert caller.user_id == ""


def test_a_token_valid_in_both_forms_is_a_service_caller():
    # With no request id and no user the two forms sign the same message.
    token = gateway_token("", "acme", "")
    caller = verify_caller(token, "", "acme", "", SECRET)
    assert caller is not None
    assert caller.kind is CallerKind.SERVICE


def test_a_caller_without_a_tenant_keeps_an_empty_tenant_never_default():
    token = compute_service_token("", SECRET)
    caller = verify_caller(token, "", "", "", SECRET)
    assert caller == VerifiedCaller(kind=CallerKind.SERVICE, tenant_id="", user_id="")


def test_an_unverifiable_token_identifies_no_caller():
    token = gateway_token("req-1", "acme", "u7")
    assert verify_caller(token, "req-1", "victim", "u7", SECRET) is None
    assert verify_caller("", "req-1", "acme", "u7", SECRET) is None
