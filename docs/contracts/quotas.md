# Quotas

A tenant's limits live in `admin.tenants` (`quota_documents`, `quota_queries_per_day`, each ≥ 0)
and are copied to the shared Redis, where the services that enforce them read them
([ADR-0017](../adr/0017-quotas.md)).

## Keys (shared Redis)

| Key | Value | Written by | Read by | Lifetime |
|---|---|---|---|---|
| `quota:{tenant}:limit:queries_per_day` | integer ≥ 0 (a value that is not a number counts as no limit) | admin-service `QuotaLimitPublisher` | gateway `QuotaEnforcementFilter` | 15 min (`docintel.quotas.limit-ttl`), rewritten on every change and every 5 min (`docintel.quotas.publish-interval`) |
| `quota:{tenant}:limit:documents` | integer ≥ 0 | admin-service `QuotaLimitPublisher` | document-service (next change) | as above |
| `quota:{tenant}:queries:{yyyy-MM-dd}` | the day's answered queries (UTC day) | gateway, one Lua script | gateway | until 00:00 UTC of the next day |

Only ACTIVE tenants are written. A missing limit means no limit, never a refusal.

## Queries per day

- Counted: `POST` on the gateway routes whose metadata has `quota: queries`, today
  `/api/v1/query` and `/api/v1/query/stream`, per UTC day, after the rate limiter: a query it
  refuses takes no unit.
- A query gets its unit back when rag-service's 2xx headers did not reach the gateway:
  rag-service answered 4xx/5xx, the connection failed, or the client went away before then. A
  query whose 2xx headers arrived is counted, even if the stream then breaks, reports an error,
  or the client leaves before the gateway writes the answer.
- A client that leaves while the counting script runs (one Redis round trip) keeps its unit
  taken; so can a query when Redis answers after the 1 s limit. Either can leave the day's count
  above the queries answered.
- Refusal: 429, code `QUOTA_EXCEEDED` ([gateway-errors.md](gateway-errors.md)), header
  `Retry-After` with the seconds until 00:00 UTC.
- Limit 0: every query is refused.

## Metric

`docintel_quota_checks_total{kind="queries", outcome}` (gateway), outcome one of `counted`,
`refused`, `no_limit`, `unchecked` (Redis failed or silent), `given_back`, `give_back_failed`.
