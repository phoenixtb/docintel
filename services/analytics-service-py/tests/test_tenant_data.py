"""
One tenant's totals and its removal, against a real ClickHouse (the image the compose
stack runs) with the schema this service creates. Requires Docker; Testcontainers starts
and removes the container.
"""

import uuid
from collections.abc import Iterator
from datetime import datetime, timedelta

import pytest
from fastapi.testclient import TestClient
from testcontainers.core.container import DockerContainer
from testcontainers.core.wait_strategies import HttpWaitStrategy

from docintel_common.identity_testing import TestService
from src.config import Settings, get_settings
from src.db import ensure_schema, get_client
from src.main import app
from src.tenant_data import TENANT_TABLES, RemovalPending, delete_tenant_rows, tenant_stats
from tests.auth_headers import ADMIN_SERVICE, AUDIENCE, GATEWAY, gateway_headers, service_headers

# Keep in sync with the clickhouse service in docker-compose.yml (scripts/check-image-pins.sh).
CLICKHOUSE_IMAGE = "clickhouse/clickhouse-server:25.1.3.23"
USER = "analytics"
PASSWORD = "analytics-test"

OTHER_SERVICE = TestService("rag-service")


@pytest.fixture(scope="module")
def clickhouse() -> Iterator[dict[str, str]]:
    container = (
        DockerContainer(CLICKHOUSE_IMAGE)
        .with_exposed_ports(8123)
        .with_env("CLICKHOUSE_USER", USER)
        .with_env("CLICKHOUSE_PASSWORD", PASSWORD)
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
    yield current
    get_settings.cache_clear()


@pytest.fixture
def db(settings) -> str:
    return settings.clickhouse_database


@pytest.fixture
def ch(settings):
    return get_client(settings)


@pytest.fixture
def tenant() -> str:
    return f"t{uuid.uuid4().hex[:12]}"


@pytest.fixture
def client(settings) -> TestClient:
    return TestClient(app)


def _queries(ch, db: str, tenant: str, count: int, *, cache_hits: int = 0, age: timedelta = timedelta(0)) -> None:
    created = datetime.now().replace(microsecond=0) - age
    ch.insert(
        f"{db}.query_events",
        [[uuid.uuid4().hex, tenant, "u1", 10, "m", i < cache_hits, 1, "a question", created] for i in range(count)],
        column_names=[
            "query_id", "tenant_id", "user_id", "latency_ms", "model_used", "cache_hit",
            "source_count", "query_text", "created_at",
        ],
    )


def _feedback(ch, db: str, tenant: str, count: int) -> None:
    ch.insert(
        f"{db}.feedback_events",
        [[uuid.uuid4().hex, tenant, "u1", True, "a comment", "a question", "an answer"] for _ in range(count)],
        column_names=["query_id", "tenant_id", "user_id", "liked", "comment", "query_text", "answer_text"],
    )


def _rows(ch, db: str, table: str, tenant: str) -> int:
    return ch.query(
        f"SELECT count() FROM {db}.{table} WHERE tenant_id = {{t:String}}", parameters={"t": tenant}
    ).first_row[0]


# --- removal ---------------------------------------------------------------------------------


def test_removing_a_tenant_removes_its_rows_from_every_table_and_no_other_tenants(ch, db, tenant):
    other = f"{tenant}-other"
    _queries(ch, db, tenant, 3)
    _feedback(ch, db, tenant, 2)
    _queries(ch, db, other, 4)
    _feedback(ch, db, other, 1)

    removed = delete_tenant_rows(ch, db, tenant)

    assert removed == {"query_events": 3, "feedback_events": 2}
    # The call returned, so no mutation of these tables is left running in the background.
    assert ch.query(
        "SELECT count() FROM system.mutations WHERE database = {db:String} AND NOT is_done",
        parameters={"db": db},
    ).first_row[0] == 0
    assert [_rows(ch, db, table, tenant) for table in TENANT_TABLES] == [0, 0]
    assert _rows(ch, db, "query_events", other) == 4
    assert _rows(ch, db, "feedback_events", other) == 1


def test_removing_a_tenant_twice_removes_nothing_the_second_time(ch, db, tenant):
    _queries(ch, db, tenant, 2)
    delete_tenant_rows(ch, db, tenant)

    assert delete_tenant_rows(ch, db, tenant) == {"query_events": 0, "feedback_events": 0}


def test_a_tenant_id_is_compared_as_a_value_never_read_as_sql(ch, db, tenant):
    _queries(ch, db, tenant, 2)

    removed = delete_tenant_rows(ch, db, f"{tenant}' OR '1'='1")

    assert removed == {"query_events": 0, "feedback_events": 0}
    assert _rows(ch, db, "query_events", tenant) == 2


def test_every_table_with_a_tenant_column_is_one_the_removal_covers(ch, db):
    tables = ch.query(
        "SELECT DISTINCT table FROM system.columns WHERE database = {db:String} AND name = 'tenant_id'",
        parameters={"db": db},
    ).result_rows

    assert sorted(row[0] for row in tables) == sorted(TENANT_TABLES)


class _SlowStore:
    """A store whose mutations never finish: counts rows, accepts ALTERs, reports one unfinished."""

    def __init__(self) -> None:
        self.commands: list[str] = []

    def query(self, sql: str, parameters=None):
        row = (1, "") if "system.mutations" in sql else (5,)
        return type("Result", (), {"first_row": row})()

    def command(self, sql: str, parameters=None, settings=None) -> None:
        self.commands.append(sql)


def test_a_removal_not_finished_within_the_wait_is_pending_with_every_table_already_queued():
    store = _SlowStore()
    now = [0.0]

    def sleep(seconds: float) -> None:
        now[0] += seconds

    with pytest.raises(RemovalPending):
        delete_tenant_rows(store, "db", "t1", wait_seconds=1.0, poll_seconds=0.5, monotonic=lambda: now[0], sleep=sleep)

    assert [sql.split()[2] for sql in store.commands] == [f"db.{table}" for table in TENANT_TABLES]


def test_a_pending_removal_is_503_tenant_removal_pending(client, settings, monkeypatch, tenant):
    def pending(*_args, **_kwargs):
        raise RemovalPending("1 mutation(s) not finished")

    monkeypatch.setattr("src.main.delete_tenant_rows", pending)

    resp = client.delete("/internal/analytics/tenant", headers=service_headers(tenant))

    assert resp.status_code == 503
    assert resp.json()["error"]["code"] == "TENANT_REMOVAL_PENDING"


# --- totals ----------------------------------------------------------------------------------


def test_stats_count_a_tenants_queries_its_last_day_and_its_cache_hits(ch, db, tenant):
    _queries(ch, db, tenant, 4, cache_hits=1)
    _queries(ch, db, tenant, 4, cache_hits=1, age=timedelta(days=3))
    _queries(ch, db, f"{tenant}-other", 5)

    assert tenant_stats(ch, db, tenant) == {"totalQueries": 8, "queriesLast24h": 4, "cacheHitRate": 0.25}


def test_stats_of_a_tenant_without_queries_are_zero(ch, db, tenant):
    assert tenant_stats(ch, db, tenant) == {"totalQueries": 0, "queriesLast24h": 0, "cacheHitRate": 0.0}


# --- routes ----------------------------------------------------------------------------------


def test_admin_service_removes_the_tenant_its_token_names(client, ch, db, tenant):
    _queries(ch, db, tenant, 2)
    _feedback(ch, db, tenant, 1)

    resp = client.delete("/internal/analytics/tenant", headers=service_headers(tenant))

    assert resp.status_code == 200
    assert resp.json() == {"tenant_id": tenant, "removed": {"query_events": 2, "feedback_events": 1}}
    assert [_rows(ch, db, table, tenant) for table in TENANT_TABLES] == [0, 0]


def test_admin_service_reads_the_stats_of_the_tenant_its_token_names(client, ch, db, tenant):
    _queries(ch, db, tenant, 2, cache_hits=1)

    resp = client.get("/internal/analytics/tenant/stats", headers=service_headers(tenant))

    assert resp.status_code == 200
    assert resp.json() == {"totalQueries": 2, "queriesLast24h": 2, "cacheHitRate": 0.5}


@pytest.mark.parametrize(
    "headers",
    [
        lambda tenant: gateway_headers(tenant, role="platform_admin"),
        lambda tenant: gateway_headers(tenant, role="tenant_admin"),
        lambda tenant: OTHER_SERVICE.headers(audience=AUDIENCE, tenant_id=tenant),
    ],
    ids=["platform admin behind the gateway", "tenant admin behind the gateway", "another backend"],
)
@pytest.mark.parametrize("method,path", [("DELETE", "/internal/analytics/tenant"), ("GET", "/internal/analytics/tenant/stats")])
def test_only_admin_service_may_use_the_tenant_routes(client, ch, db, tenant, headers, method, path):
    _queries(ch, db, tenant, 1)

    resp = client.request(method, path, headers=headers(tenant))

    assert resp.status_code == 403
    assert resp.json()["error"]["code"] == "SERVICE_CALLER_REQUIRED"
    assert _rows(ch, db, "query_events", tenant) == 1


def test_the_tenant_routes_refuse_a_request_without_credentials(client, settings):
    assert client.delete("/internal/analytics/tenant").status_code == 403
    assert client.get("/internal/analytics/tenant/stats").status_code == 403


def test_a_store_that_does_not_answer_is_503_and_nothing_is_reported_removed(client, settings, monkeypatch, tenant):
    def unreachable(_settings):
        raise ConnectionError("connection refused")

    monkeypatch.setattr("src.main.get_client", unreachable)

    resp = client.delete("/internal/analytics/tenant", headers=service_headers(tenant))

    assert resp.status_code == 503
    assert resp.json()["error"]["code"] == "ANALYTICS_STORE_UNAVAILABLE"
