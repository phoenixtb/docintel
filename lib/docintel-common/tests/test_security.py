"""UserContext built from forwarded headers never invents an identity."""

from docintel_common.security import Classification, UserContext


def test_empty_headers_give_an_empty_tenant_and_user_not_default():
    ctx = UserContext.from_gateway_headers({})
    assert ctx.tenant_id == ""
    assert ctx.org_id == ""
    assert ctx.user_id == ""


def test_blank_tenant_header_stays_empty():
    ctx = UserContext.from_gateway_headers({"X-Tenant-Id": "", "X-User-Id": "u7"})
    assert ctx.tenant_id == ""
    assert ctx.user_id == "u7"


def test_default_is_an_ordinary_tenant_when_it_is_sent():
    ctx = UserContext.from_gateway_headers({"X-Tenant-Id": "default"})
    assert ctx.tenant_id == "default"
    assert ctx.org_id == "default"


def test_headers_are_read_in_either_case():
    ctx = UserContext.from_gateway_headers(
        {"x-tenant-id": "acme", "x-user-id": "u7", "x-user-clearance": "restricted"}
    )
    assert (ctx.tenant_id, ctx.user_id) == ("acme", "u7")
    assert ctx.clearance is Classification.RESTRICTED
