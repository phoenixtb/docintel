# ADR-0016 — Analytics keep text for 90 days and rows for 13 months

Status: accepted (ClickHouse); the other stores of the same text are open

## Context

analytics-service writes two ClickHouse tables (`services/analytics-service-py/src/db.py`):
`query_events` holds each question as typed; `feedback_events` holds the question, the answer,
its sources and the user's comment. Until now both kept every row forever. The text is what a
user typed or was shown, can contain personal data, and is only needed while someone might
still review it; the figures beside it (latency, tokens, cost, cache hits, likes) feed the
Insights pages and Grafana, where a year-on-year comparison needs a little more than a year.

## Decision

1. **Text expires after `ANALYTICS_TEXT_RETENTION_DAYS` (default 90, at most 3650)**: a column
   TTL on `query_events.query_text` and on `feedback_events.query_text`, `answer_text`,
   `sources_json` and `comment`. ClickHouse then replaces the value with the column's default
   (`''`, or `NULL` for the comment); the row and its figures stay.
2. **Rows expire after `ANALYTICS_ROW_RETENTION_MONTHS` (default 13, at most 120)**: a table
   TTL on both tables. The upper bounds keep `created_at + interval` before 2106, past which a
   `DateTime` wraps into the past and every row would expire at once.
3. **analytics-service sets both at startup** (`apply_retention`), and only the TTLs that
   differ from the table's. A changed TTL makes ClickHouse rewrite every part to apply it to
   rows already written (`MATERIALIZE TTL`); the ALTER is sent with `alter_sync=0`, so startup
   waits only for the TTL to be stored and the rewrite runs as a mutation in the background.
4. **A failed start is retried** every `ANALYTICS_SCHEMA_RETRY_INTERVAL_S` (60 s) until
   ClickHouse accepts. Until then the gauge `analytics_retention_applied` is 0, `/health` says
   `"schema": "retrying"`, and after 15 minutes the alert `AnalyticsRetentionNotApplied` fires:
   without the TTLs nothing expires.
5. **TTLs act at a TTL merge**, which ClickHouse runs at most every 4 hours per partition
   (`merge_with_ttl_timeout`); these tables have one partition, so an expired value can stay
   readable for several hours after its time.

## Not covered

The same text is also held elsewhere, each with its own lifetime:

| Store | What | Kept |
|---|---|---|
| Langfuse (ClickHouse and object store) | question and answer per trace | forever: the open-source edition has no retention; per-project retention (`LANGFUSE_INIT_PROJECT_RETENTION`) needs its commercial licence |
| Redis stream `analytics.query` | each question on its way to analytics-service | the last ~100 000 entries (trimmed by count, persisted); at low traffic longer than 90 days |
| rag-service conversations (PostgreSQL) | the user's own chat history | until the user deletes the conversation: a feature, not telemetry |
| rag-service answer cache (Qdrant) | question and answer | until the tenant's cache is invalidated |

Options for Langfuse: the commercial licence; a daily job deleting traces older than the text
retention through Langfuse's public API; or not sending question and answer text. For the
stream: trimming by age (`XADD … MINID`) besides length. Both are open decisions.

## Consequences

- The Feedback review page shows feedback older than the text retention without its question,
  answer and comment (`—`); the frequent and zero-result query lists only cover that period
  (`query_text != ''` already excludes blanks).
- Shortening a retention deletes data at the next merge, without a way back; lengthening it
  does not bring blanked text back.
- A tenant removal (`src/tenant_data.py`) waits up to 8 s for every unfinished mutation of the
  two tables, so one that meets a longer rewrite answers `RemovalPending` (503) and admin-service
  retries it until the rewrite is done. A rewrite that keeps failing fails every removal (500)
  until it is killed (runbook). The gauge says only that the TTLs are stored, not that the
  rewrite finished.
