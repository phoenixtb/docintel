# ADR-0016 — Analytics keep text for 90 days and rows for 13 months

Status: accepted (ClickHouse); Langfuse open

## Context

analytics-service writes two ClickHouse tables (`services/analytics-service-py/src/db.py`):
`query_events` holds each question as typed; `feedback_events` holds the question, the answer,
its sources and the user's comment. Until now both kept every row forever. The text is what a
user typed or was shown, can contain personal data, and is only needed while someone might
still review it; the figures beside it (latency, tokens, cost, cache hits, likes) feed the
Insights pages and Grafana, where a year-on-year comparison needs a little more than a year.

Langfuse holds the same question and answer per trace. Its open-source edition has no
retention: per-project retention (`LANGFUSE_INIT_PROJECT_RETENTION`) is a feature of its
commercial licence.

## Decision

1. **Text expires after `ANALYTICS_TEXT_RETENTION_DAYS` (default 90)**: a column TTL on
   `query_events.query_text` and on `feedback_events.query_text`, `answer_text`,
   `sources_json` and `comment`. ClickHouse then replaces the value with the column's default
   (`''`, or `NULL` for the comment); the row and its figures stay.
2. **Rows expire after `ANALYTICS_ROW_RETENTION_MONTHS` (default 13)**: a table TTL on both
   tables.
3. **analytics-service applies both at startup** (`apply_retention`), and only the TTLs that
   differ from what the table has: a changed TTL makes ClickHouse rewrite every part, so a
   restart with the same values changes nothing. Rows written before a TTL existed are
   rewritten too.
4. **TTLs act when ClickHouse merges a part** (by default at least every 4 hours per part), so
   an expired value can stay readable for a few hours after its time.
5. **Langfuse is not covered.** Options, none taken yet: the commercial licence's retention;
   a daily job that deletes traces older than the text retention through Langfuse's public
   API; or not sending question and answer text to Langfuse.

## Consequences

- The Feedback review page shows feedback older than the text retention without its question,
  answer and comment; the frequent and zero-result query lists only cover that period
  (`query_text != ''` already excludes blanks).
- Shortening a retention deletes data at the next merge, without a way back; lengthening it
  does not bring blanked text back.
- Tenant removal (`src/tenant_data.py`) is unchanged and still removes a tenant's rows at once.
