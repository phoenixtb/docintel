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
        self.failing = set()

    def compose(self, *args):
        self.commands.append(args)
        if args[0] in self.failing:
            raise RuntimeError(f"docker compose {args[0]}: failed")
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


def test_a_stop_that_fails_still_has_the_service_started(stack):
    fake = stack(["running healthy"])
    fake.failing = {"stop"}
    with pytest.raises(RuntimeError, match="compose stop"):
        with suite.stopped("redis"):
            pytest.fail("the block ran")
    assert fake.commands[-1] == ("start", "redis")


def test_a_service_that_cannot_be_started_again_ends_the_run(stack):
    fake = stack(["running healthy"])
    fake.failing = {"start"}
    with pytest.raises(suite.StackNotRestored, match="qdrant was stopped by this suite and is not back"):
        with suite.stopped("qdrant"):
            pass


def test_a_start_that_times_out_ends_the_run_too(stack, monkeypatch):
    stack(["running healthy"])
    real = suite.compose

    def compose(*args):
        if args[0] == "start":
            raise suite.subprocess.TimeoutExpired("docker compose start", 300)
        return real(*args)

    monkeypatch.setattr(suite, "compose", compose)
    with pytest.raises(suite.StackNotRestored):
        with suite.stopped("redis"):
            pass


@pytest.mark.parametrize("before", ["exited", "absent", "restarting", "running unhealthy", "running starting"])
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


def test_a_whole_stack_is_running_services_healthy_where_checked_and_finished_jobs():
    listing = """
        api-gateway|running|healthy|0
        opa|running||0
        object-store-init|exited||0
    """
    assert suite.not_ready(listing) == []


def test_an_unhealthy_starting_failed_or_restarting_service_makes_the_stack_not_whole():
    listing = """
        api-gateway|running|healthy|0
        qdrant|running|unhealthy|0
        rag-service|running|starting|0
        object-store-init|exited||1
        opa|restarting||0
    """
    assert suite.not_ready(listing) == ["qdrant (running unhealthy)", "rag-service (running starting)", "object-store-init (exited)", "opa (restarting)"]


def test_a_service_that_ran_when_the_suite_began_may_not_have_ended_even_cleanly():
    began = "redis|running|healthy|0\nobject-store-init|exited||0"
    later = "redis|exited||0\nobject-store-init|exited||0"
    expected = suite.running(began)
    assert expected == {"redis"}
    assert suite.not_ready(began, expected) == []
    assert suite.not_ready(later, expected) == ["redis (exited)"]
