# Contract — api-gateway error responses

What a client of the gateway (`:8080`) receives when the gateway itself refuses or cannot complete
a request. Errors a backend returns are passed through unchanged, status and body; their codes are
catalogued with the backend (for admin-service, [admin-authorisation](admin-authorisation.md)).

## Body

Every error the gateway emits on purpose is the problem document of [errors](errors.md),
`Content-Type: application/problem+json`
(`services/api-gateway/.../error/Problems.kt`, `writeProblem`):

```json
{"type": "urn:docintel:problem:upstream-timeout", "title": "Gateway Timeout", "status": 504, "detail": "The upstream service did not respond in time.", "code": "UPSTREAM_TIMEOUT", "request_id": "3f0c…"}
```

| Member | Meaning |
|---|---|
| `code` | stable, upper snake case; clients branch on it |
| `detail` | for humans; may change |
| `request_id` | equal to the response's `X-Request-Id` header: the client's `X-Request-Id` if it matches `^[A-Za-z0-9._-]{1,64}$`, otherwise a UUID the gateway generated. It is also the id forwarded to (and signed for) the backend |

## Codes

| Status | `code` | Emitted by | Cause |
|---|---|---|---|
| 401 | `UNAUTHORIZED` | `config/SecurityConfig.kt` (both entry points) | no bearer token and no signed-in session, or a token that is malformed, has no `exp`, or whose signature, `exp`/`nbf` (60 s skew), `iss` or `aud` fails; also any non-actuator request on the management port without a token |
| 401 | `UNAUTHORIZED` | `filter/TenantFilter.kt` | a routed request without a JWT security context; unreachable while every route requires a token (defence in depth) |
| 403 | `FORBIDDEN` | `config/SecurityConfig.kt` (access-denied handler) | a valid token on the management port for anything but `/actuator/**` |
| 403 | `FORBIDDEN` | `filter/OpaAuthorizationFilter.kt` | OPA denied the method and path for the caller's permissions or tenant, OPA failed or its breaker is open (fail closed), or the request carries no tenant |
| 403 | `CSRF_TOKEN_INVALID` | `config/SecurityConfig.kt` (CSRF) | a request that changes something, authenticated by the session cookie, without the session's token in `X-CSRF-Token` ([browser-session.md](browser-session.md)) |
| 403 | `TENANT_CLAIM_MISSING` | `filter/TenantFilter.kt` | the validated JWT has no non-blank `tenant_id` claim |
| 403 | `TENANT_CLAIM_INVALID` | `filter/TenantFilter.kt` | the validated JWT's `tenant_id` claim is not a tenant id ([tenant-id.md](tenant-id.md)) |
| 429 | `TOO_MANY_REQUESTS` | `filter/QuotaEnforcementFilter.kt` | the tenant's document or daily query quota (Redis) is used up; also sets `X-Quota-Exceeded` |
| 503 | `SERVICE_UNAVAILABLE` | `filter/InternalIdentityFilter.kt` | the matched route names no audience, so no identity token can be signed for it; startup refuses such a route table (`RouteAudienceCheck`), so this is a route added at runtime |
| 503 | `SERVICE_UNAVAILABLE` | `config/SecurityConfig.kt` (token failure handler) | the token's signing key is not cached and the IdP's JWKS could not be fetched, so the token could not be checked; clears once the JWKS answers. Also: a session's access token was due for renewal and the IdP's token endpoint could not be reached or gave no usable answer ([browser-session.md](browser-session.md)) |
| 503 | `UPSTREAM_UNAVAILABLE` | `error/UpstreamErrorHandler.kt` | the proxied call failed to connect: the backend refused the connection, its host did not resolve, or the connect timeout passed; or the backend's circuit breaker is open (the request was not sent). SSE routes included |
| 504 | `UPSTREAM_TIMEOUT` | `error/UpstreamErrorHandler.kt` | the backend sent no response headers within the route's response timeout |

`UPSTREAM_*` codes describe the proxied call only: `filter/UpstreamCallFilter.kt` marks the errors
of that call, and nothing else is answered with them. A failure of the gateway's own dependencies
(Redis, OPA) is never reported as an upstream one, even when it is a refused connection too.

## Timeouts and circuit breakers

| Setting | Value | Where |
|---|---|---|
| Connect timeout | 2 s (`GATEWAY_CONNECT_TIMEOUT_MS`); SSE routes 5 s, query stream 10 s | `spring.cloud.gateway.httpclient.connect-timeout`, route metadata `connect-timeout` |
| Response timeout | 60 s (`GATEWAY_RESPONSE_TIMEOUT`) | `spring.cloud.gateway.httpclient.response-timeout` |
| Response timeout, `POST /api/v1/query` | 400 s | route `rag-service-query` |
| Response timeout, `GET,POST /api/v1/documents`, `DELETE /api/v1/documents/all` | 300 s | routes `document-service-root`, `document-service-delete-all` |
| Response timeout, tenant creation and deletion: `POST /api/v1/tenants`, `DELETE /api/v1/tenants/{id}`, `POST /api/v1/admin/tenants`, `DELETE /api/v1/admin/tenants/{id}` | 300 s | routes `admin-tenants-lifecycle`, `admin-service-tenant-lifecycle` |
| Response timeout, SSE routes | none (`-1`): no bound on the wait for the response headers | `document-service-events`, `document-service-cleanup-jobs-events`, `rag-service-query-stream`, `data-loader-dataset-progress` |
| Shared Redis (rate limits, quotas) | connect 1 s, command 1 s (`GATEWAY_REDIS_CONNECT_TIMEOUT`, `GATEWAY_REDIS_TIMEOUT`); the quota decision 1 s in all. Without an answer the request is let through uncounted and a warning is logged ([ADR-0012](../adr/0012-redis-outage-at-the-gateway.md)) | `spring.data.redis.*`, `docintel.quota.redis-timeout`, `filter/QuotaEnforcementFilter.kt` |
| Circuit breaker | one per backend, named `host:port` of the route URI; opens at 50 % failures over the last 20 calls (at least 10); open 15 s; 3 trial calls | `resilience4j.circuitbreaker.configs.upstream`, `filter/UpstreamCallFilter.kt` |

The response timeout runs from the start of the request until the backend's response headers
arrive, so it includes sending the request body; neither it nor the breaker limits how long a
response body streams. The gateway retries no request. All values are in
`services/api-gateway/src/main/resources/application.yml`.

What counts as a failure against a backend's breaker:

| Failure of the proxied call | GET, HEAD, DELETE, OPTIONS | POST, PUT, PATCH |
|---|---|---|
| connection refused, reset or closed; unknown host; connect timeout | counts | counts |
| response timeout | counts | does not count: the timeout includes the upload, so a slow client could otherwise open the breaker |
| the backend's own 4xx/5xx answer | does not count | does not count |

SSE routes are not behind a breaker. **Residual risk:** the breaker is per backend, not per
tenant. Requests without a body that stall the backend (for example one tenant's expensive
`GET`s) still open it for every tenant of that backend for 15 s.

## Responses outside the problem document

| Status | When | Body |
|---|---|---|
| 400 | Spring Security's firewall rejects the path (`//`, `/./`, `/../`, `;`, encoded `/` or `.`) | empty |
| 429 | the per-tenant rate limiter (`RequestRateLimiter`: 100 req/s, burst 150; queries 20 req/s, burst 30) | empty; `X-RateLimit-*` headers |
| 404 | no route matches the path | Boot's default error JSON |
| 500 | an upstream failure not listed above (for example the backend resets the connection mid-request) | Boot's default error JSON |
| 500 | a gateway dependency other than Redis fails before the request is routed; no backend is called | Boot's default error JSON |
| 500 | the JWT decoder fails for a reason other than the token or the JWKS fetch | Boot's default error JSON |
| any | a backend's own response | the backend's body, unchanged |
