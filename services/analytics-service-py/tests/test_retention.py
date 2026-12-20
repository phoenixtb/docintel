"""
How long ClickHouse keeps analytics: the text a user typed or was answered expires first,
the rows later. Against a real ClickHouse with the schema this service creates (conftest.py),
whose startup applied the configured retention.
"""

import asyncio
import uuid
from datetime import datetime, timedelta

import pytest
from prometheus_client import REGISTRY
from pydantic import ValidationError

from src.config import Settings
from src.db import TEXT_COLUMNS, apply_retention, keep_trying_schema, start_schema
from src.metrics import ANALYTICS_RETENTION_APPLIED
from tests.conftest import wait_for_mutations


def _query(ch, db: str, tenant: str, age: timedelta) -> str:
    query_id = uuid.uuid4().hex
    ch.insert(
        f"{db}.query_events",
        [[query_id, tenant, "u1", 10, "m", False, 1, 42, "a question", datetime.now().replace(microsecond=0) - age]],
        column_names=[
            "query_id", "tenant_id", "user_id", "latency_ms", "model_used", "cache_hit",
            "source_count", "prompt_tokens", "query_text", "created_at",
        ],
    )
    return query_id


def _feedback(ch, db: str, tenant: str, age: timedelta) -> str:
    query_id = uuid.uuid4().hex
    ch.insert(
        f"{db}.feedback_events",
        [[query_id, tenant, "u1", True, "a comment", "a question", "an answer", '[{"s":1}]',
          datetime.now().replace(microsecond=0) - age]],
        column_names=[
            "query_id", "tenant_id", "user_id", "liked", "comment", "query_text", "answer_text",
            "sources_json", "created_at",
        ],
    )
    return query_id


def _merge(ch, db: str) -> None:
    # A TTL acts when a part is merged; FINAL merges now instead of at the next TTL merge.
    for table in TEXT_COLUMNS:
        ch.command(f"OPTIMIZE TABLE {db}.{table} FINAL")


def _query_texts(ch, db: str, tenant: str) -> dict[str, tuple]:
    return {
        r[0]: r[1:]
        for r in ch.query(
            f"SELECT query_id, query_text, prompt_tokens, latency_ms FROM {db}.query_events"
            " WHERE tenant_id = {t:String}",
            parameters={"t": tenant},
        ).result_rows
    }


def _columns(ch, db: str) -> list[tuple]:
    return ch.query(
        "SELECT table, name, type, default_kind, default_expression FROM system.columns"
        " WHERE database = {db:String} ORDER BY table, name",
        parameters={"db": db},
    ).result_rows


def _mutations(ch, db: str) -> int:
    return ch.query("SELECT count() FROM system.mutations WHERE database = {db:String}", parameters={"db": db}).first_row[0]


def test_a_question_older_than_the_text_retention_keeps_its_figures_but_loses_its_text(ch, db, tenant, settings):
    days = settings.analytics_text_retention_days
    old = _query(ch, db, tenant, timedelta(days=days + 1))
    recent = _query(ch, db, tenant, timedelta(days=days - 1))

    _merge(ch, db)

    rows = _query_texts(ch, db, tenant)
    assert rows[old] == ("", 42, 10)
    assert rows[recent] == ("a question", 42, 10)


def test_feedback_older_than_the_text_retention_keeps_its_verdict_but_loses_every_text(ch, db, tenant, settings):
    days = settings.analytics_text_retention_days
    old = _feedback(ch, db, tenant, timedelta(days=days + 1))
    recent = _feedback(ch, db, tenant, timedelta(days=days - 1))

    _merge(ch, db)

    rows = {
        r[0]: r[1:]
        for r in ch.query(
            f"SELECT query_id, liked, comment, query_text, answer_text, sources_json FROM {db}.feedback_events"
            " WHERE tenant_id = {t:String}",
            parameters={"t": tenant},
        ).result_rows
    }
    assert rows[old] == (True, None, "", "", "")
    assert rows[recent] == (True, "a comment", "a question", "an answer", '[{"s":1}]')


def test_rows_older_than_the_row_retention_are_removed(ch, db, tenant, settings):
    months = settings.analytics_row_retention_months
    expired, kept = timedelta(days=months * 31 + 1), timedelta(days=max(months - 1, 0) * 30)
    _query(ch, db, tenant, expired)
    kept_query = _query(ch, db, tenant, kept)
    _feedback(ch, db, tenant, expired)
    kept_feedback = _feedback(ch, db, tenant, kept)

    _merge(ch, db)

    def ids(table: str) -> set[str]:
        return {
            r[0]
            for r in ch.query(
                f"SELECT query_id FROM {db}.{table} WHERE tenant_id = {{t:String}}", parameters={"t": tenant}
            ).result_rows
        }

    assert ids("query_events") == {kept_query}
    assert ids("feedback_events") == {kept_feedback}


def test_a_restart_with_the_same_retention_alters_nothing(ch, db, settings):
    before = _mutations(ch, db)

    changed = apply_retention(ch, db, settings.analytics_text_retention_days, settings.analytics_row_retention_months)

    assert changed == []
    assert _mutations(ch, db) == before


def test_rows_written_before_the_tables_had_a_retention_lose_their_text_without_a_merge(ch, db, tenant, settings):
    days = settings.analytics_text_retention_days
    ch.command(f"ALTER TABLE {db}.query_events MODIFY COLUMN query_text REMOVE TTL, REMOVE TTL")
    try:
        old = _query(ch, db, tenant, timedelta(days=days + 1))
        recent = _query(ch, db, tenant, timedelta(days=days - 1))

        changed = apply_retention(ch, db, days, settings.analytics_row_retention_months)
        wait_for_mutations(ch, db)

        assert len(changed) == 2
        rows = _query_texts(ch, db, tenant)
        assert rows[old][0] == ""
        assert rows[recent][0] == "a question"
    finally:
        apply_retention(ch, db, days, settings.analytics_row_retention_months)
        wait_for_mutations(ch, db)


def test_a_changed_retention_replaces_the_previous_one_and_leaves_the_columns_as_they_were(ch, db, settings):
    columns = _columns(ch, db)
    try:
        changed = apply_retention(ch, db, 30, 6)
        wait_for_mutations(ch, db)

        assert len(changed) == sum(len(c) + 1 for c in TEXT_COLUMNS.values())
        for table in TEXT_COLUMNS:
            ddl = ch.query(f"SHOW CREATE TABLE {db}.{table}").first_row[0]
            assert ddl.count("TTL created_at + toIntervalDay(30)") == len(TEXT_COLUMNS[table])
            assert "TTL created_at + toIntervalMonth(6)" in ddl
            assert f"toIntervalDay({settings.analytics_text_retention_days})" not in ddl
        assert _columns(ch, db) == columns
        assert apply_retention(ch, db, 30, 6) == []
    finally:
        apply_retention(ch, db, settings.analytics_text_retention_days, settings.analytics_row_retention_months)
        wait_for_mutations(ch, db)


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("ANALYTICS_TEXT_RETENTION_DAYS", "0"),
        ("ANALYTICS_ROW_RETENTION_MONTHS", "0"),
        # Past 2106 `created_at + interval` wraps into the past and would expire everything.
        ("ANALYTICS_TEXT_RETENTION_DAYS", "3651"),
        ("ANALYTICS_ROW_RETENTION_MONTHS", "121"),
    ],
)
def test_a_retention_out_of_bounds_stops_the_service_from_starting(monkeypatch, name, value):
    monkeypatch.setenv(name, value)
    with pytest.raises(ValidationError):
        Settings()


def test_a_failed_start_is_retried_until_the_schema_and_retention_are_set():
    attempts: list[int] = []
    waits: list[float] = []

    def ensure(_settings) -> None:
        attempts.append(1)
        if len(attempts) < 3:
            raise ConnectionError("ClickHouse is starting")

    async def wait(seconds: float) -> None:
        waits.append(seconds)

    ANALYTICS_RETENTION_APPLIED.set(0)
    settings = Settings(analytics_schema_retry_interval_s=7)

    asyncio.run(keep_trying_schema(settings, ensure=ensure, wait=wait))

    assert len(attempts) == 3
    assert waits == [7, 7, 7]
    assert REGISTRY.get_sample_value("analytics_retention_applied") == 1


def test_a_start_that_clickhouse_refuses_reports_the_retention_missing_and_retries_in_the_background():
    calls: list[int] = []

    def ensure(_settings) -> None:
        calls.append(1)
        raise ConnectionError("ClickHouse is down")

    async def start() -> tuple[bool, float | None]:
        task = await start_schema(Settings(analytics_schema_retry_interval_s=3600), ensure=ensure)
        try:
            return task is not None and not task.done(), REGISTRY.get_sample_value("analytics_retention_applied")
        finally:
            if task is not None:
                task.cancel()

    ANALYTICS_RETENTION_APPLIED.set(1)

    retrying, applied = asyncio.run(start())

    assert retrying
    assert applied == 0
    assert calls == [1]


def test_a_start_that_clickhouse_accepts_reports_the_retention_set_and_leaves_nothing_running():
    ANALYTICS_RETENTION_APPLIED.set(0)

    task = asyncio.run(start_schema(Settings(), ensure=lambda _settings: None))

    assert task is None
    assert REGISTRY.get_sample_value("analytics_retention_applied") == 1
