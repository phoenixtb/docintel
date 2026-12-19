"""UserContext never invents an identity, and the read rule of document-acl.md."""

import pytest

from docintel_common.security import Classification, DocumentACL, UserContext, acl_permits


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


def test_a_missing_or_unknown_clearance_is_none_not_a_default():
    assert UserContext.from_gateway_headers({"X-Tenant-Id": "acme"}).clearance is None
    assert (
        UserContext.from_gateway_headers({"X-Tenant-Id": "acme", "X-User-Clearance": "top"}).clearance
        is None
    )


def test_the_coarse_role_and_the_permissions_are_kept_apart():
    ctx = UserContext.from_gateway_headers(
        {"X-Tenant-Id": "acme", "X-User-Role": "tenant_admin", "X-User-Roles": "documents:rw, query:execute"}
    )
    assert ctx.role == "tenant_admin"
    assert ctx.roles == ["documents:rw", "query:execute"]


def _user(clearance="internal", role="tenant_user", user_id="u1", permissions=()):
    return UserContext(
        user_id=user_id,
        org_id="acme",
        tenant_id="acme",
        role=role,
        roles=list(permissions),
        clearance=Classification(clearance) if clearance else None,
    )


def _acl(classification="internal", roles=(), users=()):
    return {"classification": classification, "allowed_roles": list(roles), "allowed_users": list(users)}


@pytest.mark.parametrize(
    ("clearance", "readable"),
    [
        (None, []),
        ("public", ["public"]),
        ("internal", ["public", "internal"]),
        ("confidential", ["public", "internal", "confidential"]),
        ("restricted", ["public", "internal", "confidential", "restricted"]),
    ],
)
def test_a_clearance_reads_its_own_classification_and_those_below(clearance, readable):
    user = _user(clearance=clearance)
    assert user.readable_classifications() == readable
    for classification in ("public", "internal", "confidential", "restricted"):
        assert acl_permits(user, _acl(classification)) is (classification in readable)


def test_an_open_document_is_read_by_every_role_with_the_clearance():
    assert acl_permits(_user(role="tenant_user"), _acl())
    assert acl_permits(_user(role=""), _acl())


def test_a_role_list_admits_the_listed_role_only():
    acl = _acl(roles=["tenant_admin"])
    assert acl_permits(_user(role="tenant_admin"), acl)
    assert not acl_permits(_user(role="tenant_user"), acl)


def test_a_permission_named_like_a_listed_role_admits_nobody():
    # allowed_roles holds coarse roles; it was once compared with permissions.
    acl = _acl(roles=["tenant_admin"])
    assert not acl_permits(_user(role="tenant_user", permissions=["tenant_admin"]), acl)


def test_a_user_list_alone_closes_the_document_to_everyone_else():
    acl = _acl(users=["u7"])
    assert acl_permits(_user(user_id="u7"), acl)
    assert not acl_permits(_user(user_id="u1"), acl)
    assert not acl_permits(_user(user_id="u1", role="tenant_admin", clearance="confidential"), acl)


def test_either_list_admits():
    acl = _acl(roles=["tenant_admin"], users=["u7"])
    assert acl_permits(_user(user_id="u7", role="tenant_user"), acl)
    assert acl_permits(_user(user_id="u1", role="tenant_admin"), acl)
    assert not acl_permits(_user(user_id="u1", role="tenant_user"), acl)


def test_a_listed_reader_still_needs_the_clearance():
    acl = _acl("confidential", roles=["tenant_user"], users=["u1"])
    assert not acl_permits(_user(clearance="internal", role="tenant_user", user_id="u1"), acl)


def test_a_caller_without_a_user_or_role_matches_no_list():
    assert not acl_permits(_user(user_id="", role=""), _acl(roles=[""], users=[""]))


def test_a_chunk_from_before_acls_is_internal_and_open():
    assert acl_permits(_user(clearance="internal"), {})
    assert not acl_permits(_user(clearance="public"), {})
    assert acl_permits(_user(), {"classification": None, "allowed_roles": None, "allowed_users": None})


@pytest.mark.parametrize(
    "acl",
    [
        {"classification": "secret"},
        {"classification": 2},
        {"classification": "internal", "allowed_roles": "tenant_user"},
        {"classification": "internal", "allowed_users": {"u1": True}},
        {"classification": "internal", "allowed_roles": 0, "allowed_users": False},
        {"classification": "internal", "allowed_roles": "", "allowed_users": {}},
        {"classification": []},
        {"classification": ["public", "restricted"]},
        {"classification": "internal", "allowed_roles": ["tenant_user"], "allowed_users": 0},
        {"classification": "internal", "allowed_roles": "x", "allowed_users": ["u1"]},
        {"classification": "internal", "allowed_roles": ["tenant_user"], "allowed_users": {}},
    ],
)
def test_an_acl_the_contract_does_not_write_admits_nobody(acl):
    assert not acl_permits(_user(clearance="restricted", role="tenant_user", user_id="u1"), acl)


def test_the_chunk_form_of_an_acl_is_the_three_fields():
    acl = DocumentACL(classification=Classification.CONFIDENTIAL, allowed_roles=["tenant_admin"])
    assert acl.to_meta() == {
        "classification": "confidential",
        "allowed_roles": ["tenant_admin"],
        "allowed_users": [],
    }
