"""
A real ClickHouse (the image the compose stack runs) with the schema this service creates,
for the tests that ask for it. Requires Docker; Testcontainers starts and removes it.
"""

import pathlib
import time
import uuid
from collections.abc import Iterator

import pytest
from testcontainers.core.container import DockerContainer
from testcontainers.core.wait_strategies import HttpWaitStrategy

from src.config import Settings, get_settings
from src.db import ensure_schema, get_client
from tests.auth_headers import ADMIN_SERVICE, GATEWAY, OTHER_SERVICE

# Keep in sync with the clickhouse service in docker-compose.yml (scripts/check-image-pins.sh).
CLICKHOUSE_IMAGE = "clickhouse/clickhouse-server:26.3.80.13"
USER = "analytics"
PASSWORD = "analytics-test"
REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
GRAFANA_USER = "grafana_reader"
GRAFANA_PASSWORD = "grafana-test"


@pytest.fixture(scope="session")
def clickhouse() -> Iterator[dict[str, str]]:
    container = (
        DockerContainer(CLICKHOUSE_IMAGE)
        .with_exposed_ports(8123)
        .with_env("CLICKHOUSE_USER", USER)
        .with_env("CLICKHOUSE_PASSWORD", PASSWORD)
        .with_env("CLICKHOUSE_GRAFANA_PASSWORD", GRAFANA_PASSWORD)
        .with_volume_mapping(
            str(REPO_ROOT / "config/clickhouse/grafana-user.xml"),
            "/etc/clickhouse-server/users.d/grafana-user.xml",
        )
        .waiting_for(HttpWaitStrategy(8123, "/ping").for_status_code(200))
    )
    with container:
        yield {
            "CLICKHOUSE_HOST": container.get_container_host_ip(),
            "CLICKHOUSE_PORT": str(container.get_exposed_port(8123)),
            "CLICKHOUSE_USER": USER,
            "CLICKHOUSE_PASSWORD": PASSWORD,
        }


@pytest.fixture
def settings(clickhouse, monkeypatch) -> Iterator[Settings]:
    """Settings as the service reads them, pointing at the container, schema created."""
    for name, value in clickhouse.items():
        monkeypatch.setenv(name, value)
    monkeypatch.setenv(
        "INTERNAL_SERVICE_PUBLIC_KEYS",
        f"{ADMIN_SERVICE.public_keys_entry};{OTHER_SERVICE.public_keys_entry}",
    )
    monkeypatch.setenv("INTERNAL_IDENTITY_PUBLIC_KEYS", GATEWAY.public_keys_value)
    get_settings.cache_clear()
    current = get_settings()
    ensure_schema(current)
    # The first start sets the retention, which ClickHouse applies in a background mutation;
    # tests that count mutations must not see it.
    wait_for_mutations(get_client(current), current.clickhouse_database)
    yield current
    get_settings.cache_clear()


def wait_for_mutations(client, db: str, timeout_s: float = 30.0) -> None:
    """Returns once no mutation of the database is unfinished; fails after the time limit."""
    deadline = time.monotonic() + timeout_s
    while client.query(
        "SELECT count() FROM system.mutations WHERE database = {db:String} AND NOT is_done",
        parameters={"db": db},
    ).first_row[0]:
        assert time.monotonic() < deadline, f"mutations of {db} still running after {timeout_s} s"
        time.sleep(0.05)


@pytest.fixture
def db(settings) -> str:
    return settings.clickhouse_database


@pytest.fixture
def ch(settings):
    return get_client(settings)


@pytest.fixture
def tenant() -> str:
    return f"t{uuid.uuid4().hex[:12]}"
