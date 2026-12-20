# Quotas

A tenant's limits live in `admin.tenants` (`quota_documents`, `quota_queries_per_day`, each ≥ 0)
and are copied to the shared Redis, where the services that enforce them read them
([ADR-0017](../adr/0017-quotas.md)).

## Keys (shared Redis)

| Key | Value | Written by | Read by | Lifetime |
|---|---|---|---|---|
| `quota:{tenant}:limit:queries_per_day` | integer ≥ 0 | admin-service `QuotaLimitPublisher` | gateway `QuotaEnforcementFilter` | 15 min (`docintel.quotas.limit-ttl`), rewritten on every change and every 5 min (`docintel.quotas.publish-interval`) |
| `quota:{tenant}:limit:documents` | integer ≥ 0 | admin-service `QuotaLimitPublisher` | document-service (next change) | as above |
| `quota:{tenant}:queries:{yyyy-MM-dd}` | the day's answered queries (UTC day) | gateway, one Lua script | gateway | until 00:00 UTC of the next day |

Only ACTIVE tenants are written. A missing limit means no limit, never a refusal.

## Queries per day

- Counted: `POST /api/v1/query` and `POST /api/v1/query/stream`, per UTC day.
- A query that ends without a 2xx status gets its unit back.
- Refusal: 429, code `QUOTA_EXCEEDED` ([gateway-errors.md](gateway-errors.md)), header
  `Retry-After` with the seconds until 00:00 UTC.
- Limit 0: every query is refused.
