"""
What this service holds for one tenant: its totals, and its removal.

Called by admin-service only (routes under /internal/analytics/tenant in main.py):
the totals for the tenant list, the removal when a tenant is deleted.
"""

import time
from collections.abc import Callable
from typing import Any

# Every table with a tenant_id column. A table added to db.py without being added here
# would survive a tenant's deletion; test_tenant_data.py compares the two lists.
TENANT_TABLES = ("query_events", "feedback_events")


def tenant_stats(client: Any, db: str, tenant_id: str) -> dict[str, Any]:
    """Query totals of one tenant, in the field names admin-service reads."""
    row = client.query(
        f"SELECT count(), countIf(created_at >= now() - INTERVAL 24 HOUR), countIf(cache_hit)"
        f" FROM {db}.query_events WHERE tenant_id = {{tenant_id:String}}",
        parameters={"tenant_id": tenant_id},
    ).first_row
    total = int(row[0] or 0)
    return {
        "totalQueries": total,
        "queriesLast24h": int(row[1] or 0),
        "cacheHitRate": round(int(row[2] or 0) / total, 3) if total else 0.0,
    }


class RemovalPending(Exception):
    """The removal was queued but had not finished within the wait; repeating the call is safe."""


def delete_tenant_rows(
    client: Any,
    db: str,
    tenant_id: str,
    *,
    wait_seconds: float = 8.0,
    poll_seconds: float = 0.2,
    monotonic: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
) -> dict[str, int]:
    """
    Remove every row of [tenant_id] and return how many each table held when asked.

    `ALTER TABLE … DELETE` rewrites the affected parts without the rows: once the mutation
    is done no query reads them, and ClickHouse drops the old parts from disk after
    `old_parts_lifetime` (8 minutes by default). A lightweight `DELETE FROM` would keep the
    text in the parts until some later merge.

    The mutations of all tables are queued first, each durable once accepted, so a slow
    rewrite of one table never leaves another table's removal unsent. Then the call waits
    up to [wait_seconds] (below the caller's read timeout) for these tables to have no
    unfinished mutation, and raises [RemovalPending] otherwise. A repeat finds the rows
    still there and queues the same removal again, which is harmless, or finds none and
    returns zeroes. A mutation ClickHouse reports as failing is raised as an error.
    """
    parameters = {"tenant_id": tenant_id}
    removed: dict[str, int] = {}
    for table in TENANT_TABLES:
        removed[table] = int(
            client.query(
                f"SELECT count() FROM {db}.{table} WHERE tenant_id = {{tenant_id:String}}",
                parameters=parameters,
            ).first_row[0]
            or 0
        )
    for table in TENANT_TABLES:
        if removed[table]:
            client.command(
                f"ALTER TABLE {db}.{table} DELETE WHERE tenant_id = {{tenant_id:String}}",
                parameters=parameters,
                settings={"mutations_sync": 0},
            )

    deadline = monotonic() + wait_seconds
    while True:
        unfinished, failure = client.query(
            "SELECT count(), anyIf(latest_fail_reason, latest_fail_reason != '')"
            " FROM system.mutations"
            " WHERE database = {db:String} AND table IN {tables:Array(String)} AND NOT is_done",
            parameters={"db": db, "tables": list(TENANT_TABLES)},
        ).first_row
        if failure:
            raise RuntimeError(f"a mutation of the tenant tables is failing: {failure}")
        if not unfinished:
            return removed
        if monotonic() >= deadline:
            raise RemovalPending(f"{unfinished} mutation(s) of the tenant tables not finished")
        sleep(poll_seconds)
