"""The claims webhook counts only grants on the DocIntel project.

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
    calls = _api_answers(actions, monkeypatch, [{"projectId": OTHER, "roleKeys": ["platform_admin"]}])
    claims = _claims(actions, _body())
    assert calls, "the payload carried no grants, so the API must have been asked"
    assert claims["roles"] == []
    assert claims["role"] == "tenant_user"


def test_an_api_grant_on_the_docintel_project_counts(actions, monkeypatch):
    _api_answers(actions, monkeypatch, [
        {"projectId": OTHER, "roleKeys": ["platform_admin"]},
        {"projectId": DOCINTEL, "roleKeys": ["tenant_user"]},
    ])
    assert actions.get_coarse_roles("u1", "org-1") == ["tenant_user"]


# ---- Fail closed ---------------------------------------------------------------------------

def test_without_a_project_id_no_grant_counts_in_either_path(actions, monkeypatch):
    monkeypatch.setattr(actions, "_PROJECT_ID", "")
    _api_answers(actions, monkeypatch, [{"projectId": DOCINTEL, "roleKeys": ["platform_admin"]}])
    claims = _claims(actions, _body([{"project_id": DOCINTEL, "roles": ["platform_admin"]}]))
    assert claims["roles"] == []
    assert claims["role"] == "tenant_user"
    assert claims["clearance"] == "public"
