"""
What the stream consumer relies on when it acknowledges an entry after the insert. Since 26.3
ClickHouse queues small inserts and deduplicates them by default, so this is checked against
the server the stack runs.
"""

import pytest
from clickhouse_connect.driver.exceptions import DatabaseError

from src.stream_consumer import AnalyticsStreamConsumer, _row_from_payload


@pytest.fixture
def consumer(settings) -> AnalyticsStreamConsumer:
    return AnalyticsStreamConsumer(settings, bus=object())


def _row(tenant: str) -> list:
    return _row_from_payload({"query_id": "q1", "tenant_id": tenant, "user_id": "u1", "latency_ms": 10})


def _stored(ch, db: str, tenant: str) -> int:
    return ch.query(
        f"SELECT count() FROM {db}.query_events WHERE tenant_id = {{t:String}}", parameters={"t": tenant}
    ).first_row[0]


def test_events_are_stored_when_the_insert_returns_and_equal_batches_are_all_kept(consumer, ch, db, tenant):
    for batches in range(1, 6):
        consumer._insert_rows([_row(tenant), _row(tenant)])

        assert _stored(ch, db, tenant) == 2 * batches


def test_an_insert_the_server_rejects_raises(consumer, ch, db, tenant):
    ch.command(f"ALTER TABLE {db}.query_events ADD CONSTRAINT refuse CHECK tenant_id != '{tenant}'")
    try:
        with pytest.raises(DatabaseError, match="refuse"):
            consumer._insert_rows([_row(tenant)])
    finally:
        ch.command(f"ALTER TABLE {db}.query_events DROP CONSTRAINT refuse")

    assert _stored(ch, db, tenant) == 0
