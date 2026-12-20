"""
ClickHouse client and schema bootstrap.

Two tables owned by this service:
  query_events    — one row per RAG query (latency, model, cache hit)
  feedback_events — one row per user like/dislike with optional comment

Both expire: the text a user typed or was answered after `analytics_text_retention_days`,
the rows after `analytics_row_retention_months` (ClickHouse TTL, applied at startup).
"""

import asyncio
import logging
import re
from collections.abc import Awaitable, Callable

import clickhouse_connect

from .config import Settings
from .metrics import ANALYTICS_RETENTION_APPLIED

logger = logging.getLogger(__name__)

_CREATE_DATABASE = "CREATE DATABASE IF NOT EXISTS {db}"

_CREATE_QUERY_EVENTS = """
CREATE TABLE IF NOT EXISTS {db}.query_events (
    query_id          String,
    tenant_id         String,
    user_id           String,
    latency_ms        UInt32,
    model_used        String,
    cache_hit         Bool,
    source_count      UInt8,
    thinking_truncated Bool DEFAULT false,
    prompt_tokens      UInt32 DEFAULT 0,
    completion_tokens  UInt32 DEFAULT 0,
    cost_usd           Float64 DEFAULT 0.0,
    query_text          String DEFAULT '',
    retrieval_mode       String DEFAULT '',
    rerank_candidates_in  UInt16 DEFAULT 0,
    rerank_candidates_out UInt16 DEFAULT 0,
    reranker_degraded     Bool DEFAULT false,
    trace_id              String DEFAULT '',
    created_at        DateTime DEFAULT now()
) ENGINE = MergeTree()
ORDER BY (tenant_id, created_at)
"""

_ALTER_QUERY_EVENTS_THINKING_TRUNCATED = """
ALTER TABLE {db}.query_events
    ADD COLUMN IF NOT EXISTS thinking_truncated Bool DEFAULT false
"""

_ALTER_QUERY_EVENTS_TOKENS_COST = """
ALTER TABLE {db}.query_events
    ADD COLUMN IF NOT EXISTS prompt_tokens UInt32 DEFAULT 0,
    ADD COLUMN IF NOT EXISTS completion_tokens UInt32 DEFAULT 0,
    ADD COLUMN IF NOT EXISTS cost_usd Float64 DEFAULT 0.0
"""

# B1/B3/B4 — Insights transparency + corpus-gap + trace deep-link columns.
_ALTER_QUERY_EVENTS_INSIGHTS = """
ALTER TABLE {db}.query_events
    ADD COLUMN IF NOT EXISTS query_text String DEFAULT '',
    ADD COLUMN IF NOT EXISTS retrieval_mode String DEFAULT '',
    ADD COLUMN IF NOT EXISTS rerank_candidates_in UInt16 DEFAULT 0,
    ADD COLUMN IF NOT EXISTS rerank_candidates_out UInt16 DEFAULT 0,
    ADD COLUMN IF NOT EXISTS reranker_degraded Bool DEFAULT false,
    ADD COLUMN IF NOT EXISTS trace_id String DEFAULT ''
"""

_CREATE_FEEDBACK_EVENTS = """
CREATE TABLE IF NOT EXISTS {db}.feedback_events (
    query_id   String,
    tenant_id  String,
    user_id    String,
    liked      Nullable(Bool),
    comment    Nullable(String),
    query_text   String DEFAULT '',
    answer_text  String DEFAULT '',
    sources_json String DEFAULT '',
    created_at DateTime DEFAULT now()
) ENGINE = MergeTree()
ORDER BY (tenant_id, created_at)
"""

# B1 — Feedback Review page needs the query/answer/sources shown at the time
# feedback was given (denormalized from the frontend, not joined at read time).
_ALTER_FEEDBACK_EVENTS_REVIEW_FIELDS = """
ALTER TABLE {db}.feedback_events
    ADD COLUMN IF NOT EXISTS query_text String DEFAULT '',
    ADD COLUMN IF NOT EXISTS answer_text String DEFAULT '',
    ADD COLUMN IF NOT EXISTS sources_json String DEFAULT ''
"""


# The columns that hold what a user typed or was answered. When a TTL passes, ClickHouse
# replaces the value with the column's default ('' or NULL) at its next TTL merge of that part.
TEXT_COLUMNS: dict[str, tuple[str, ...]] = {
    "query_events": ("query_text",),
    "feedback_events": ("comment", "query_text", "answer_text", "sources_json"),
}


def apply_retention(client, db: str, text_days: int, row_months: int) -> list[str]:
    """Sets the text and row TTLs of both tables; returns the clauses it changed.

    Only the TTLs that differ from the table's are altered, so a restart with the same values
    issues no ALTER. A changed TTL makes ClickHouse rewrite every part to apply it to rows
    already written (`MATERIALIZE TTL`); `alter_sync=0` returns once the new TTL is stored and
    leaves that rewrite to run in the background, listed in `system.mutations`.
    The intervals are written as ClickHouse stores them, which is what makes them comparable.
    """
    text_ttl = f"created_at + toIntervalDay({int(text_days)})"
    row_ttl = f"created_at + toIntervalMonth({int(row_months)})"
    if text_days >= row_months * 28:
        logger.warning(
            "Text retention (%d days) is not shorter than row retention (%d months): rows expire first",
            text_days,
            row_months,
        )
    changed: list[str] = []
    for table, columns in TEXT_COLUMNS.items():
        ddl, engine = client.query(
            "SELECT create_table_query, engine_full FROM system.tables"
            " WHERE database = {db:String} AND name = {t:String}",
            parameters={"db": db, "t": table},
        ).first_row
        clauses = [
            f"MODIFY COLUMN {column} TTL {text_ttl}"
            for column in columns
            if not re.search(rf"`{column}` [^,`]* TTL {re.escape(text_ttl)}[,)]", ddl)
        ]
        if not re.search(rf" TTL {re.escape(row_ttl)}( SETTINGS |$)", engine):
            clauses.append(f"MODIFY TTL {row_ttl}")
        if clauses:
            client.command(f"ALTER TABLE {db}.{table} " + ", ".join(clauses), settings={"alter_sync": 0})
            logger.info(
                "Retention of %s set: %s; existing rows follow in the background (system.mutations)",
                table,
                "; ".join(clauses),
            )
            changed.extend(f"{table}: {clause}" for clause in clauses)
    return changed


def get_client(settings: Settings):
    return clickhouse_connect.get_client(
        host=settings.clickhouse_host,
        port=settings.clickhouse_port,
        username=settings.clickhouse_user,
        password=settings.clickhouse_password,
    )


def ensure_schema(settings: Settings) -> None:
    db = settings.clickhouse_database
    client = get_client(settings)
    client.command(_CREATE_DATABASE.format(db=db))
    client.command(_CREATE_QUERY_EVENTS.format(db=db))
    client.command(_CREATE_FEEDBACK_EVENTS.format(db=db))
    # Idempotent migrations: add columns to existing tables
    client.command(_ALTER_QUERY_EVENTS_THINKING_TRUNCATED.format(db=db))
    client.command(_ALTER_QUERY_EVENTS_TOKENS_COST.format(db=db))
    client.command(_ALTER_QUERY_EVENTS_INSIGHTS.format(db=db))
    client.command(_ALTER_FEEDBACK_EVENTS_REVIEW_FIELDS.format(db=db))
    apply_retention(
        client, db, settings.analytics_text_retention_days, settings.analytics_row_retention_months
    )
    logger.info("ClickHouse schema ready (database=%s)", db)


async def start_schema(
    settings: Settings, ensure: Callable[[Settings], None] | None = None
) -> "asyncio.Task[None] | None":
    """At startup: the schema and its retention, tried once now and, if ClickHouse refuses,
    again in the background. Returns the retrying task, or None when the first try succeeded.

    The service serves meanwhile; its writes fail until the tables exist.
    """
    ensure = ensure or ensure_schema
    try:
        await asyncio.to_thread(ensure, settings)
    except Exception as e:
        ANALYTICS_RETENTION_APPLIED.set(0)
        logger.error(
            "ClickHouse schema bootstrap failed, retrying every %.0f s: %s",
            settings.analytics_schema_retry_interval_s,
            e,
        )
        return asyncio.create_task(keep_trying_schema(settings, ensure))
    ANALYTICS_RETENTION_APPLIED.set(1)
    return None


async def keep_trying_schema(
    settings: Settings,
    ensure: Callable[[Settings], None] | None = None,
    wait: Callable[[float], Awaitable[None]] = asyncio.sleep,
) -> None:
    """After a failed start: waits, tries again, until the schema and its retention are set.

    Until then `analytics_retention_applied` stays 0, which the alert
    `AnalyticsRetentionNotApplied` reports: without the TTLs nothing expires.
    """
    ensure = ensure or ensure_schema
    while True:
        await wait(settings.analytics_schema_retry_interval_s)
        try:
            await asyncio.to_thread(ensure, settings)
        except Exception as e:
            logger.error("ClickHouse schema bootstrap failed again: %s", e)
        else:
            ANALYTICS_RETENTION_APPLIED.set(1)
            logger.info("ClickHouse schema ready after retrying")
            return
