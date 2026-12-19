"""
Unit tests for the failure suite's own logic: that a stopped service is started again
whatever the case does, that a case never starts on a service that is already down,
and how an error code is read. No network, no Docker: `compose` and `state` are replaced.
"""

from __future__ import annotations

import httpx
import pytest

import run_failure_suite as suite


class Stack:
    """Stands in for the compose project: records the commands, answers `state`."""

    def __init__(self, states):
        self.states = list(states)
        self.commands = []

    def compose(self, *args):
        self.commands.append(args)
        return ""

    def state(self, service):
        return self.states.pop(0) if len(self.states) > 1 else self.states[0]


@pytest.fixture
def stack(monkeypatch):
    def install(states):
        fake = Stack(states)
        monkeypatch.setattr(suite, "compose", fake.compose)
        monkeypatch.setattr(suite, "state", fake.state)
        monkeypatch.setattr(suite.time, "sleep", lambda seconds: None)
        return fake

    return install


def test_a_service_is_stopped_for_the_block_and_started_after_it(stack):
    fake = stack(["running healthy", "exited", "running healthy"])
    with suite.stopped("qdrant"):
        assert fake.commands == [("stop", "-t", "10", "qdrant")]
    assert fake.commands[-1] == ("start", "qdrant")


def test_a_service_is_started_again_when_the_case_raises(stack):
    fake = stack(["running healthy"])
    with pytest.raises(httpx.ConnectError):
        with suite.stopped("opa"):
            raise httpx.ConnectError("refused")
    assert fake.commands == [("stop", "-t", "10", "opa"), ("start", "opa")]


@pytest.mark.parametrize("before", ["exited ", "absent", "restarting "])
def test_a_case_does_not_start_on_a_service_that_is_not_running(stack, before):
    fake = stack([before])
    with pytest.raises(RuntimeError, match="not running before the case starts"):
        with suite.stopped("redis"):
            pytest.fail("the block ran")
    assert fake.commands == []


def test_a_service_without_a_health_check_counts_as_started_when_running(stack):
    stack(["running"])
    suite.wait_started("object-store")


def test_starting_waits_while_the_health_check_has_not_passed(stack):
    fake = stack(["running starting", "running starting", "running healthy"])
    suite.wait_started("document-service")
    assert fake.states == ["running healthy"]


def test_a_service_that_never_becomes_healthy_is_an_error(stack, monkeypatch):
    stack(["running unhealthy"])
    ticks = iter(range(0, 10_000, 60))
    monkeypatch.setattr(suite.time, "monotonic", lambda: next(ticks))
    with pytest.raises(RuntimeError, match="did not come back: running unhealthy"):
        suite.wait_started("rag-service")


@pytest.mark.parametrize(
    "response, code",
    [
        (httpx.Response(503, json={"error": {"code": "UPSTREAM_UNAVAILABLE", "message": "m"}}), "UPSTREAM_UNAVAILABLE"),
        (httpx.Response(500, json={"status": 500, "error": "Internal Server Error"}), ""),
        (httpx.Response(429, content=b""), ""),
        (httpx.Response(502, content=b"<html>bad gateway</html>"), ""),
        (httpx.Response(200, json=[1, 2]), ""),
    ],
)
def test_an_error_code_is_read_only_from_the_gateway_envelope(response, code):
    assert suite.error_code(response) == code


def test_every_case_named_in_the_help_text_exists():
    assert set(suite.CASES) == {"races", "opa", "document-service", "qdrant", "object-store", "ingestion-service", "redis"}
