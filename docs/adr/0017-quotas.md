# ADR-0017 — Quotas: limits from admin-service through Redis, each counted where it can be

Status: accepted; in code (queries at the gateway, documents in document-service)

## Context

Each tenant has two limits in `admin.tenants`: `quota_documents` and `quota_queries_per_day`.
The gateway had a filter reading `quota:{tenant}:limit:*` keys from the shared Redis, but nothing
wrote them, so no quota was ever enforced. Its daily count also read the local date, counted a
query rag-service then refused (422), could let two simultaneous queries both take the last unit,
and answered with the rate limiter's code. Owner decision 2026-12-21: quotas must work.

## Decision

1. **admin-service publishes the limits** to the shared Redis (`QuotaLimitPublisher`): on tenant
   creation and on a quota change, after the change is committed, and for every ACTIVE tenant at
   startup and every 5 minutes. Each key lives 15 minutes, so a Redis that lost its data has the
   limits back within one sweep and a deleted tenant's limits run out. PostgreSQL stays the
   source; admin-service answers no service callers (ADR-0004), so readers cannot ask it.
2. **A missing limit is no limit.** A quota limits use, it is not an access rule (ADR-0012):
   no key, Redis failing or silent → the request goes on uncounted. The metric
   `docintel_quota_checks_total{kind,outcome}` tells `counted`, `refused`, `no_limit` and
   `unchecked` apart.
3. **The gateway counts queries per UTC day** (`POST /api/v1/query` and `/query/stream`) with one
   Lua script: read the limit, `INCR` the day's count, `EXPIREAT` the end of the day, and give
   the unit back when over the limit, so concurrent queries never exceed it. A query for
   which rag-service's 2xx headers never reached the gateway gets its unit back (backend
   4xx/5xx, connection failure, client gone before the answer began). Counted routes are marked `quota: queries` in their metadata, not
   matched by path, and the filter runs after the route filters, so a query the rate limiter
   refuses takes no unit. A refusal is 429 `QUOTA_EXCEEDED` with `Retry-After` until
   00:00 UTC, a code apart from the rate limiter's `TOO_MANY_REQUESTS`.
4. **Documents are counted by document-service**, the only service that knows how many a
   tenant has. An upload that adds a document reads the limit before its transaction (Redis is
   a remote call), looks at the count before storing the file, and decides inside the
   registering transaction under `pg_advisory_xact_lock` keyed on the tenant, taken before the
   row lock: uploads that may add a document to one tenant count and insert one after another,
   a second upload of the same content finds the first's row (a duplicate, not a refusal), and
   the lock ends with the transaction. A refusal is 403 `DOCUMENT_QUOTA_EXCEEDED`, not 429: waiting frees nothing,
   deleting a document does. The gateway's document check, which read a count nothing
   maintained, is removed.

## Consequences

- A quota change takes effect at once when Redis is up, else within one sweep (5 min).
- Over a UTC day a tenant can exceed the query limit only while Redis is down, by what passed
  uncounted.
- Admin-service down for longer than the key lifetime (15 min) lifts every limit until it is back.
- A streamed answer is counted once its 200 is sent, even if the stream later reports an error.
- A sweep that read the tenants just before a quota change can write the old value just after
  the change's own write; it is corrected by the next sweep (5 min). Not worth a lock for a
  limit of use.
- Limits are `NOT NULL` and `≥ 0` in the database (V10), so neither a missing value read as 0
  nor a negative one can lock a tenant out.
- Uploads that add a document to one tenant are serialised for the length of their registering
  transaction (milliseconds; no remote call inside it). A refusal decided under the lock leaves
  the stored object at its content-addressed key, as any failed registration does; the look
  before storing makes that rare.
- Documents registered by data-loader from the object store (sample datasets) are not limited.
- With Redis down, an upload that may add a document waits up to document-service's Redis
  command timeout (5 s, `REDIS_TIMEOUT`) for the limit, then goes on unchecked.
