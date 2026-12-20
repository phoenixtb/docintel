"""
Starts the ClickHouse image of docker-compose.yml with its mounted configuration and lists
the system log tables the server creates. A release that adds a log table would otherwise
bring back a table without retention, unnoticed. Requires Docker.
"""

import pathlib
import subprocess
import time
import uuid

import pytest
import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
CLICKHOUSE = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())["services"]["clickhouse"]

# crash_log gets a row only when the server crashes.
KEPT = {"query_log", "part_log", "crash_log"}
WITH_RETENTION = {"query_log", "part_log"}
START_TIMEOUT_S = 90


def _docker(*args: str) -> subprocess.CompletedProcess:
    return subprocess.run(["docker", *args], capture_output=True, text=True, check=False, timeout=300)


@pytest.fixture(scope="module")
def query():
    name = f"clickhouse-system-logs-{uuid.uuid4().hex[:8]}"
    mounts = [
        arg
        for mount in CLICKHOUSE["volumes"]
        if mount.startswith("./")
        for arg in ("-v", f"{REPO_ROOT}/{mount.removeprefix('./')}")
    ]
    assert mounts, "the compose service mounts no configuration"
    # The client looks the host name up even for a local connection, and there is no network.
    started = _docker(
        "run", "-d", "--name", name, "--network", "none", "--hostname", "localhost",
        "-e", "CLICKHOUSE_GRAFANA_PASSWORD=unused", *mounts, CLICKHOUSE["image"],
    )  # fmt: skip

    def run(sql: str) -> list[str]:
        result = _docker("exec", name, "clickhouse-client", "--query", sql)
        assert result.returncode == 0, result.stderr
        return result.stdout.split()

    try:
        assert started.returncode == 0, started.stderr
        deadline = time.monotonic() + START_TIMEOUT_S
        while _docker("exec", name, "clickhouse-client", "--query", "SELECT 1").returncode != 0:
            assert time.monotonic() < deadline, _docker("logs", name).stderr
            time.sleep(0.5)
        run("SYSTEM FLUSH LOGS")
        yield run
    finally:
        _docker("rm", "-f", "-v", name)


def test_clickhouse_writes_only_the_system_logs_kept_here(query):
    tables = query("SELECT name FROM system.tables WHERE database = 'system' AND engine LIKE '%MergeTree'")
    assert set(tables) == KEPT


def test_the_system_logs_that_grow_have_a_retention(query):
    tables = query(
        "SELECT name FROM system.tables WHERE database = 'system' AND engine_full LIKE '%TTL event_date + toIntervalDay(7)%'"
    )
    assert set(tables) == WITH_RETENTION
