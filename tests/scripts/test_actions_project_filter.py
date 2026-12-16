"""The claims webhook counts only active grants on the DocIntel project.

A role key means something only on the DocIntel project: Zitadel's own project, or one an
organisation owner creates, can define `platform_admin` too, and a grant there must never
become DocIntel permissions. Both sources of grants are checked: the webhook payload and the
Management API search. Without a configured project id nothing counts (fail closed).
"""
import importlib.util
import io
import json
from pathlib import Path

import pytest

MAIN = Path(__file__).resolve().parents[2] / "config" / "zitadel" / "actions-v2" / "main.py"
DOCINTEL = "docintel-project"
OTHER = "someone-elses-project"
# The JSON value Zitadel v4.12.1's Management API writes for an active user grant
# (v1UserGrantState in its management.swagger.json; seen in a live grant search).
ACTIVE = "USER_GRANT_STATE_ACTIVE"


@pytest.fixture
def actions(monkeypatch):
    spec = importlib.util.spec_from_file_location("actions_v2_main", MAIN)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setattr(module, "_PROJECT_ID", DOCINTEL)
    monkeypatch.setattr(module, "_SA_PAT", "viewer-pat")
    return module


def _api_answers(actions, monkeypatch, grants):
    """The Management API grant search answers with these grants."""
    calls = []

    def urlopen(req, timeout):
        calls.append(req.full_url)
        return io.BytesIO(json.dumps({"result": grants}).encode())

    monkeypatch.setattr(actions.urllib.request, "urlopen", urlopen)
    return calls


def _claims(actions, body):
    return {c["key"]: c["value"] for c in actions.resolve_claims(body)}


def _body(user_grants=None):
    body = {"org": {"id": "org-1", "name": "Alpha"}, "userinfo": {"sub": "u1"}}
    if user_grants is not None:
        body["user_grants"] = user_grants
    return body


# ---- Payload path --------------------------------------------------------------------------

def test_a_payload_grant_on_another_project_is_ignored(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [])
    claims = _claims(actions, _body([{"project_id": OTHER, "roles": ["platform_admin"]}]))
    assert claims["roles"] == []
    assert claims["role"] == "tenant_user"
    assert claims["clearance"] == "public"


def test_a_payload_grant_on_the_docintel_project_counts(actions, monkeypatch):
    calls = _api_answers(actions, monkeypatch, [])
    claims = _claims(actions, _body([
        {"project_id": OTHER, "roles": ["platform_admin"]},
        {"project_id": DOCINTEL, "roles": ["tenant_admin"]},
    ]))
    assert claims["role"] == "tenant_admin"
    assert "admin.tenants.settings:rw" in claims["roles"]
    assert "admin:rw" not in claims["roles"]
    assert calls == []


# ---- Management API path -------------------------------------------------------------------

def test_an_api_grant_on_another_project_is_ignored(actions, monkeypatch):
    calls = _api_answers(actions, monkeypatch, [{"projectId": OTHER, "roleKeys": ["platform_admin"], "state": ACTIVE}])
    claims = _claims(actions, _body())
    assert calls, "the payload carried no grants, so the API must have been asked"
    assert claims["roles"] == []
    assert claims["role"] == "tenant_user"


def test_an_api_grant_on_the_docintel_project_counts(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [
        {"projectId": OTHER, "roleKeys": ["platform_admin"], "state": ACTIVE},
        {"projectId": DOCINTEL, "roleKeys": ["tenant_user"], "state": ACTIVE},
    ])
    assert actions.get_coarse_roles("u1", "org-1") == ["tenant_user"]


# ---- Grant state (Management API path) -----------------------------------------------------

def test_a_deactivated_api_grant_gives_no_role(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [
        {"projectId": DOCINTEL, "roleKeys": ["platform_admin"], "state": "USER_GRANT_STATE_INACTIVE"},
    ])
    claims = _claims(actions, _body())
    assert claims["roles"] == []
    assert claims["role"] == "tenant_user"
    assert claims["clearance"] == "public"


@pytest.mark.parametrize("grant", [
    {"projectId": DOCINTEL, "roleKeys": ["tenant_admin"]},
    {"projectId": DOCINTEL, "roleKeys": ["tenant_admin"], "state": "USER_GRANT_STATE_UNSPECIFIED"},
    {"projectId": DOCINTEL, "roleKeys": ["tenant_admin"], "state": None},
    {"projectId": DOCINTEL, "roleKeys": ["tenant_admin"], "state": 1},
], ids=["missing", "unspecified", "null", "numeric"])
def test_an_api_grant_without_the_active_state_does_not_count(actions, monkeypatch, grant):
    _api_answers(actions, monkeypatch, [grant])
    assert actions.get_coarse_roles("u1", "org-1") == []


def test_an_active_grant_counts_beside_a_deactivated_one(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [
        {"projectId": DOCINTEL, "roleKeys": ["platform_admin"], "state": "USER_GRANT_STATE_INACTIVE"},
        {"projectId": DOCINTEL, "roleKeys": ["tenant_user"], "state": ACTIVE},
    ])
    assert actions.get_coarse_roles("u1", "org-1") == ["tenant_user"]


# ---- Fail closed ---------------------------------------------------------------------------

def test_without_a_project_id_no_grant_counts_in_either_path(actions, monkeypatch):
    monkeypatch.setattr(actions, "_PROJECT_ID", "")
    _api_answers(actions, monkeypatch, [{"projectId": DOCINTEL, "roleKeys": ["platform_admin"], "state": ACTIVE}])
    claims = _claims(actions, _body([{"project_id": DOCINTEL, "roles": ["platform_admin"]}]))
    assert claims["roles"] == []
    assert claims["role"] == "tenant_user"
    assert claims["clearance"] == "public"


# ---- Tenant claim --------------------------------------------------------------------------
# The gateway refuses a token without tenant_id (403 TENANT_CLAIM_MISSING); a substitute
# tenant would put every such user into the same tenant's data.

@pytest.mark.parametrize("org", [
    {"id": "org-1"},
    {"id": "org-1", "name": "", "primary_domain": ""},
    {"id": "org-1", "name": None, "primaryDomain": None},
], ids=["absent", "empty", "null"])
def test_an_org_without_a_name_or_domain_yields_no_tenant_claim(actions, monkeypatch, org):
    _api_answers(actions, monkeypatch, [])
    claims = _claims(actions, {"org": org, "userinfo": {"sub": "u1"}})
    assert "tenant_id" not in claims
    assert claims["role"] == "tenant_user"


def test_a_payload_without_an_org_yields_no_tenant_claim(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [])
    assert "tenant_id" not in _claims(actions, {"userinfo": {"sub": "u1"}})


def test_the_tenant_is_the_lower_cased_org_name_else_its_primary_domain(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [])
    assert _claims(actions, _body())["tenant_id"] == "alpha"
    by_domain = {"org": {"id": "org-1", "primary_domain": "Beta.Example"}, "userinfo": {"sub": "u1"}}
    assert _claims(actions, by_domain)["tenant_id"] == "beta.example"


def test_an_org_named_default_is_an_ordinary_tenant(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [])
    body = {"org": {"id": "org-1", "name": "default"}, "userinfo": {"sub": "u1"}}
    assert _claims(actions, body)["tenant_id"] == "default"
