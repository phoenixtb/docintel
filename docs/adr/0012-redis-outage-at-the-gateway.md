# ADR-0012 — A Redis outage costs a request at most a bounded wait at the gateway

- Status: accepted; in code at the gateway
- Date: 2026-12-19

## Context

The gateway asks the Redis it shares with the backends twice before it routes a request: the
rate limiter on every route, and the quota filter on uploads and queries (queries only since
ADR-0017). The connection had
no timeout of its own, so Lettuce's default applied: 60 s a command. With the Redis container
stopped, a plain document list hung for more than a minute, as did every other request; when
Redis refused the connection outright, the rate limiter let the request through and the quota
filter failed it with a 500. Document-service is built to take an upload while Redis is down
(the event waits in its outbox), but no upload reached it.

Neither check is an access rule. Who may do what is decided by the token and OPA, which fail
closed. Rate limits and quotas limit use.

## Decision

1. **Bound the wait.** The shared Redis connection has a 1 s connect timeout and a 1 s command
   timeout (`GATEWAY_REDIS_CONNECT_TIMEOUT`, `GATEWAY_REDIS_TIMEOUT`); the quota decision as a
   whole has 1 s (`docintel.quota.redis-timeout`).
2. **Let the request through when Redis gives no answer.** The rate limiter already does. The
   quota filter now does the same and logs a warning naming the tenant. It decides before it
   passes the request on, so a failure further down the chain is never taken for Redis's.
3. **The session store is not part of this.** It is another Redis, with its own timeout, and a
   request that needs a session it cannot read is not authenticated.

## Consequences

- With Redis down a request takes up to about 1 s longer (the rate limiter; a query about 2 s,
  the quota filter running after it) and is otherwise served; uploads are accepted and ingested when Redis returns.
- During an outage a tenant can exceed its daily query quota, and queries made then are not
  counted (the document quota is counted elsewhere: ADR-0017). A Redis that is slow, not down, can count a query whose answer arrives after
  the time limit: the day's counter may then stand one above the limit. If quotas become a billing or abuse control, this decision is the one to
  revisit: refusing with a 503 of its own is the alternative.
- A failed quota check is counted in `docintel_quota_checks_total{outcome="unchecked"}`
  (ADR-0017); a failed rate-limit check only in the log. The log is loud during an outage:
  Spring Cloud Gateway's rate limiter logs an ERROR with a stack trace for every request, and
  the quota filter a WARN for every query.

## Evidence

`QuotaEnforcementFilterTest`; `RedisSilentTest` (a Redis that accepts the connection and never
answers); `UpstreamFailureAttributionTest` "a Redis outage costs a query
neither its quota check's answer nor its backend"; on a running stack,
`tests/integration/run_failure_suite.py --only redis`.
