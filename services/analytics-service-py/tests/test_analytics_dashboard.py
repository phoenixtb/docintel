"""
Runs the SQL of Grafana's analytics dashboard against the schema this service creates, as the
ClickHouse user Grafana logs in with, and checks what else that user can do.
"""

import json
import re

import clickhouse_connect
import pytest
from clickhouse_connect.driver.exceptions import DatabaseError

from tests.conftest import GRAFANA_PASSWORD, GRAFANA_USER, REPO_ROOT

DASHBOARD = json.loads((REPO_ROOT / "config/grafana/dashboards/04-analytics-clickhouse.json").read_text())
TENANT = DASHBOARD["templating"]["list"][0]
QUERIES = {panel["title"]: target["rawSql"] for panel in DASHBOARD["panels"] for target in panel["targets"]}


def _connect(settings, password=GRAFANA_PASSWORD):
    return clickhouse_connect.get_client(
        host=settings.clickhouse_host,
        port=settings.clickhouse_port,
        username=GRAFANA_USER,
        password=password,
    )


@pytest.fixture
def grafana(settings):
    return _connect(settings)


def _expand(sql: str, tenant: str) -> str:
    """What Grafana and its plugin send. `tenant` replaces the variable as it stands: quoted
    when a tenant is selected, the variable's allValue for "All"."""
    sql = re.sub(r"\$__timeFilter\((\w+)\)", r"\1 >= now() - 3600", sql)
    sql = sql.replace("${tenant_id:singlequote}", tenant)
    assert "$" not in sql
    return sql


@pytest.fixture
def two_tenants(ch, db, tenant):
    other = f"{tenant}x"
    for name in (tenant, other):
        ch.command(
            f"INSERT INTO {db}.query_events (query_id, tenant_id, user_id, latency_ms, model_used, cache_hit, "
            f"query_text) VALUES ('q', '{name}', 'u', 100, 'm', true, 'a question')"
        )
        ch.command(
            f"INSERT INTO {db}.feedback_events (query_id, tenant_id, user_id, liked) VALUES ('q', '{name}', 'u', true)"
        )
    return tenant, other


@pytest.mark.parametrize("title", QUERIES)
def test_every_panel_query_runs_for_one_tenant_and_for_all(title, grafana, two_tenants):
    tenant, _ = two_tenants
    assert grafana.query(_expand(QUERIES[title], f"'{tenant}'")).result_rows
    assert grafana.query(_expand(QUERIES[title], TENANT["allValue"])).result_rows


def test_the_tenant_filter_counts_the_selected_tenant_only_and_all_counts_every_tenant(grafana, ch, db, two_tenants):
    tenant, _ = two_tenants
    sql = QUERIES["Total Queries"]
    everyone = ch.query(f"SELECT count() FROM {db}.query_events WHERE created_at >= now() - 3600").result_rows
    assert grafana.query(_expand(sql, f"'{tenant}'")).result_rows == [(1,)]
    assert grafana.query(_expand(sql, TENANT["allValue"])).result_rows == everyone
    assert everyone[0][0] >= 2


def test_the_tenant_list_shows_both_tenants(grafana, two_tenants):
    listed = {row[0] for row in grafana.query(TENANT["query"]).result_rows}
    assert set(two_tenants) <= listed


@pytest.mark.parametrize(
    "sql",
    [
        "SELECT query_text FROM docintel_analytics.query_events",
        "SELECT user_id FROM docintel_analytics.query_events",
        "SELECT answer_text FROM docintel_analytics.feedback_events",
        "SELECT comment FROM docintel_analytics.feedback_events",
        "SELECT * FROM default.other_application",
        "SELECT * FROM url('http://127.0.0.1:8123/ping', 'TSV', 'x String')",
    ],
)
def test_grafana_cannot_read_user_content_other_databases_or_urls(sql, grafana, ch):
    ch.command("CREATE TABLE IF NOT EXISTS default.other_application (x UInt8) ENGINE = Memory")
    with pytest.raises(DatabaseError, match="ACCESS_DENIED|Not enough privileges"):
        grafana.query(sql)


@pytest.mark.parametrize(
    "sql",
    [
        "INSERT INTO docintel_analytics.query_events (tenant_id) VALUES ('t')",
        "ALTER TABLE docintel_analytics.query_events DELETE WHERE 1",
        "DROP TABLE docintel_analytics.query_events",
        "CREATE TABLE docintel_analytics.t (x UInt8) ENGINE = Memory",
    ],
)
def test_grafana_cannot_write(sql, grafana):
    with pytest.raises(DatabaseError, match="ACCESS_DENIED|READONLY|Not enough privileges|readonly mode"):
        grafana.command(sql)


@pytest.mark.parametrize(
    "setting",
    [
        "max_memory_usage_for_user = 0",  # 0 means no limit
        "max_memory_usage_for_user = 1000000000",
        "max_execution_time = 0",
        "max_execution_time = 61",
    ],
)
def test_grafana_cannot_lift_its_limits(setting, grafana):
    with pytest.raises(DatabaseError, match=setting.split()[0]):
        grafana.query(f"SELECT 1 SETTINGS {setting}")


def test_grafana_queries_stop_at_the_memory_limit_of_the_user(grafana):
    with pytest.raises(DatabaseError, match="(?i)user memory limit exceeded"):
        # One array of 800 MB: unlike a GROUP BY, it cannot move to disk instead.
        grafana.query("SELECT length(groupArray(number)) FROM numbers(100000000)")


def test_grafana_user_needs_its_password(settings):
    with pytest.raises(DatabaseError, match="AUTHENTICATION_FAILED|Authentication failed"):
        _connect(settings, password="")
