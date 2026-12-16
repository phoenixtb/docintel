"""The claims webhook's role cache: short-lived, and a failed lookup is never cached.

A role change in Zitadel reaches a user's next token only when this cache has expired, so
its lifetime bounds how long a demoted user keeps receiving the old role.
"""
import http.client
import importlib.util
from pathlib import Path

import pytest

MAIN = Path(__file__).resolve().parents[2] / "config" / "zitadel" / "actions-v2" / "main.py"


@pytest.fixture
def actions(monkeypatch):
    spec = importlib.util.spec_from_file_location("actions_v2_main", MAIN)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    clock = {"now": 1000.0}
    monkeypatch.setattr(module.time, "monotonic", lambda: clock["now"])
    module.clock = clock
    return module


def _answers(actions, monkeypatch, answers):
    calls = []

    def fetch(user_id, org_id):
        calls.append(user_id)
        return answers.pop(0)

    monkeypatch.setattr(actions, "_fetch_grants_from_api", fetch)
    return calls


def test_serves_the_login_burst_from_one_lookup(actions, monkeypatch):
    calls = _answers(actions, monkeypatch, [["tenant_user"]])
    for _ in range(3):
        assert actions.get_coarse_roles("u1", "org") == ["tenant_user"]
    assert calls == ["u1"]


def test_a_role_change_is_seen_once_the_short_ttl_has_passed(actions, monkeypatch):
    calls = _answers(actions, monkeypatch, [["tenant_admin"], ["tenant_user"]])
    assert actions.get_coarse_roles("u1", "org") == ["tenant_admin"]
    actions.clock["now"] += actions._CACHE_TTL + 1
    assert actions.get_coarse_roles("u1", "org") == ["tenant_user"]
    assert calls == ["u1", "u1"]


def test_the_ttl_stays_well_below_the_access_token_lifetime(actions):
    assert actions._CACHE_TTL <= 60


def test_a_failed_lookup_gives_no_roles_and_is_not_cached(actions, monkeypatch):
    calls = _answers(actions, monkeypatch, [None, ["tenant_admin"]])
    assert actions.get_coarse_roles("u1", "org") == []
    assert actions.get_coarse_roles("u1", "org") == ["tenant_admin"]
    assert calls == ["u1", "u1"]


@pytest.mark.parametrize(
    "failure",
    [
        ConnectionResetError("reset by peer"),
        http.client.RemoteDisconnected("closed without response"),
        http.client.IncompleteRead(b"{"),
        TimeoutError("timed out"),
    ],
    ids=["connection reset", "remote disconnected", "truncated body", "timeout"],
)
def test_a_failing_grant_search_is_a_failed_lookup_not_a_crash(actions, monkeypatch, failure):
    def urlopen(req, timeout):
        raise failure

    monkeypatch.setattr(actions, "_SA_PAT", "viewer-pat")
    monkeypatch.setattr(actions, "_PROJECT_ID", "docintel-project")
    monkeypatch.setattr(actions.urllib.request, "urlopen", urlopen)
    assert actions._fetch_grants_from_api("u1", "org") is None
    assert actions.get_coarse_roles("u1", "org") == []
    assert "u1" not in actions._GRANT_CACHE


def test_expired_entries_are_dropped_when_a_new_one_is_stored(actions, monkeypatch):
    _answers(actions, monkeypatch, [["tenant_user"], ["tenant_admin"]])
    actions.get_coarse_roles("u1", "org")
    actions.clock["now"] += actions._CACHE_TTL + 1
    actions.get_coarse_roles("u2", "org")
    assert set(actions._GRANT_CACHE) == {"u2"}
