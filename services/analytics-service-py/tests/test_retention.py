"""
How long ClickHouse keeps analytics: the text a user typed or was answered expires first,
the rows later. Against a real ClickHouse with the schema this service creates (conftest.py),
whose startup applied the default retention (90 days of text, 13 months of rows).
"""

import uuid
from datetime import datetime, timedelta

import pytest
from pydantic import ValidationError

from src.config import Settings
from src.db import TEXT_COLUMNS, apply_retention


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
    # TTLs are applied when a part is merged; FINAL merges now instead of within hours.
    for table in TEXT_COLUMNS:
        ch.command(f"OPTIMIZE TABLE {db}.{table} FINAL")


def test_a_question_older_than_the_text_retention_keeps_its_figures_but_loses_its_text(ch, db, tenant):
    old = _query(ch, db, tenant, timedelta(days=91))
    recent = _query(ch, db, tenant, timedelta(days=89))

    _merge(ch, db)

    rows = dict(
        (r[0], r[1:])
        for r in ch.query(
            f"SELECT query_id, query_text, prompt_tokens, latency_ms FROM {db}.query_events"
            " WHERE tenant_id = {t:String}",
            parameters={"t": tenant},
        ).result_rows
    )
    assert rows[old] == ("", 42, 10)
    assert rows[recent] == ("a question", 42, 10)


def test_feedback_older_than_the_text_retention_keeps_its_verdict_but_loses_every_text(ch, db, tenant):
    old = _feedback(ch, db, tenant, timedelta(days=91))
    recent = _feedback(ch, db, tenant, timedelta(days=89))

    _merge(ch, db)

    rows = dict(
        (r[0], r[1:])
        for r in ch.query(
            f"SELECT query_id, liked, comment, query_text, answer_text, sources_json FROM {db}.feedback_events"
            " WHERE tenant_id = {t:String}",
            parameters={"t": tenant},
        ).result_rows
    )
    assert rows[old] == (True, None, "", "", "")
    assert rows[recent] == (True, "a comment", "a question", "an answer", '[{"s":1}]')


def test_rows_older_than_the_row_retention_are_removed(ch, db, tenant):
    old_query = _query(ch, db, tenant, timedelta(days=13 * 31 + 1))
    kept_query = _query(ch, db, tenant, timedelta(days=12 * 30))
    old_feedback = _feedback(ch, db, tenant, timedelta(days=13 * 31 + 1))
    kept_feedback = _feedback(ch, db, tenant, timedelta(days=12 * 30))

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
    assert old_query not in ids("query_events") and old_feedback not in ids("feedback_events")


def test_a_restart_with_the_same_retention_changes_nothing(ch, db, settings):
    assert apply_retention(ch, db, settings.analytics_text_retention_days, settings.analytics_row_retention_months) == []


def test_a_changed_retention_replaces_the_previous_one_on_every_text_column_and_both_tables(ch, db, settings, tenant):
    written_before = _query(ch, db, tenant, timedelta(days=60))
    try:
        changed = apply_retention(ch, db, 30, 6)
        _merge(ch, db)

        expected_count = sum(len(columns) + 1 for columns in TEXT_COLUMNS.values())
        assert len(changed) == expected_count
        for table in TEXT_COLUMNS:
            ddl = ch.query(f"SHOW CREATE TABLE {db}.{table}").first_row[0]
            assert "toIntervalDay(90)" not in ddl and "toIntervalMonth(13)" not in ddl
            assert ddl.count("TTL created_at + toIntervalDay(30)") == len(TEXT_COLUMNS[table])
            assert "TTL created_at + toIntervalMonth(6)" in ddl
        assert apply_retention(ch, db, 30, 6) == []
        text = ch.query(
            f"SELECT query_text FROM {db}.query_events WHERE query_id = {{q:String}}", parameters={"q": written_before}
        ).first_row[0]
        assert text == ""
    finally:
        apply_retention(ch, db, settings.analytics_text_retention_days, settings.analytics_row_retention_months)


@pytest.mark.parametrize("name", ["ANALYTICS_TEXT_RETENTION_DAYS", "ANALYTICS_ROW_RETENTION_MONTHS"])
def test_a_retention_below_one_stops_the_service_from_starting(monkeypatch, name):
    monkeypatch.setenv(name, "0")
    with pytest.raises(ValidationError):
        Settings()
