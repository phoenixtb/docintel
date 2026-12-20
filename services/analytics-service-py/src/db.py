"""
ClickHouse client and schema bootstrap.

Two tables owned by this service:
  query_events    — one row per RAG query (latency, model, cache hit)
  feedback_events — one row per user like/dislike with optional comment

Both expire: the text a user typed or was answered after `analytics_text_retention_days`,
the rows after `analytics_row_retention_months` (ClickHouse TTL, applied at startup).
"""

import logging
import re

import clickhouse_connect

from .config import Settings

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


# The columns that hold what a user typed or was answered, with their declared types: a
# column's TTL is set by restating the column. When a TTL passes, ClickHouse replaces the
# value with the column's default ('' or NULL) at its next merge of that part.
TEXT_COLUMNS: dict[str, dict[str, str]] = {
    "query_events": {"query_text": "String DEFAULT ''"},
    "feedback_events": {
        "comment": "Nullable(String)",
        "query_text": "String DEFAULT ''",
        "answer_text": "String DEFAULT ''",
        "sources_json": "String DEFAULT ''",
    },
}


def apply_retention(client, db: str, text_days: int, row_months: int) -> list[str]:
    """Sets the text and row TTLs of both tables; returns the clauses it had to change.

    A changed TTL makes ClickHouse rewrite every part of the table (in the background, as a
    mutation), so a TTL already in place is left alone: a restart changes nothing.
    The intervals are written as ClickHouse stores them, which is what makes them comparable.
    """
    text_ttl = f"created_at + toIntervalDay({int(text_days)})"
    row_ttl = f"created_at + toIntervalMonth({int(row_months)})"
    changed: list[str] = []
    for table, columns in TEXT_COLUMNS.items():
        ddl = client.query(
            "SELECT create_table_query FROM system.tables WHERE database = {db:String} AND name = {t:String}",
            parameters={"db": db, "t": table},
        ).first_row[0]
        clauses = [
            f"MODIFY COLUMN {column} {declared} TTL {text_ttl}"
            for column, declared in columns.items()
            if not re.search(rf"`{column}` [^,`]* TTL {re.escape(text_ttl)}[,)]", ddl)
        ]
        engine = ddl.partition(" ENGINE = ")[2]
        if not re.search(rf" TTL {re.escape(row_ttl)}( SETTINGS |$)", engine):
            clauses.append(f"MODIFY TTL {row_ttl}")
        if clauses:
            client.command(f"ALTER TABLE {db}.{table} " + ", ".join(clauses))
            logger.info("Retention of %s set: %s", table, "; ".join(clauses))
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
