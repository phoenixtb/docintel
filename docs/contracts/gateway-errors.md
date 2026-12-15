# Contract — api-gateway error responses

What a client of the gateway (`:8080`) receives when the gateway itself refuses or cannot complete
a request. Errors a backend returns are passed through unchanged, status and body; their codes are
catalogued with the backend (for admin-service, [admin-authorisation](admin-authorisation.md)).

## Envelope

Every error the gateway emits on purpose has this body, `Content-Type: application/json`
(`services/api-gateway/.../error/ErrorEnvelope.kt`, `writeErrorEnvelope`):

```json
{"error": {"code": "UPSTREAM_TIMEOUT", "message": "The upstream service did not respond in time.", "request_id": "3f0c…"}}
```

| Field | Meaning |
|---|---|
| `code` | stable, upper snake case; clients branch on it |
| `message` | for humans; may change |
| `request_id` | the request's `X-Request-Id` as the client sent it, `-` when it sent none |

## Codes

| Status | `code` | Emitted by | Cause |
|---|---|---|---|
| 401 | `UNAUTHORIZED` | `config/SecurityConfig.kt` (both entry points) | no bearer token, or a token whose signature, `exp`/`nbf` (60 s skew), `iss` or `aud` fails; also any non-actuator request on the management port without a token |
| 401 | `UNAUTHORIZED` | `filter/TenantFilter.kt` | a routed request without a JWT security context; unreachable while every route requires a token (defence in depth) |
| 403 | `FORBIDDEN` | `config/SecurityConfig.kt` (access-denied handler) | a valid token on the management port for anything but `/actuator/**` |
| 403 | `FORBIDDEN` | `filter/OpaAuthorizationFilter.kt` | OPA denied the method and path for the caller's permissions or tenant, OPA failed or its breaker is open (fail closed), or the request carries no tenant |
| 403 | `TENANT_CLAIM_MISSING` | `filter/TenantFilter.kt` | the validated JWT has no non-blank `tenant_id` claim |
| 429 | `TOO_MANY_REQUESTS` | `filter/QuotaEnforcementFilter.kt` | the tenant's document or daily query quota (Redis) is used up; also sets `X-Quota-Exceeded` |
| 503 | `SERVICE_UNAVAILABLE` | `filter/InternalAuthFilter.kt` | `INTERNAL_GATEWAY_SECRET` is not set; every routed request fails until it is |
| 503 | `UPSTREAM_UNAVAILABLE` | `error/UpstreamErrorHandler.kt` | the backend refused the connection, its host did not resolve, the connect timeout passed, or the backend's circuit breaker is open (the request was not sent) |
| 504 | `UPSTREAM_TIMEOUT` | `error/UpstreamErrorHandler.kt` | the backend sent no response headers within the route's response timeout |

## Timeouts and circuit breakers

| Setting | Value | Where |
|---|---|---|
| Connect timeout | 2 s (`GATEWAY_CONNECT_TIMEOUT_MS`); SSE routes 5 s, query stream 10 s | `spring.cloud.gateway.httpclient.connect-timeout`, route metadata `connect-timeout` |
| Response timeout | 60 s (`GATEWAY_RESPONSE_TIMEOUT`) | `spring.cloud.gateway.httpclient.response-timeout` |
| Response timeout, `POST /api/v1/query` | 400 s | route `rag-service-query` |
| Response timeout, `GET,POST /api/v1/documents`, `DELETE /api/v1/documents/all` | 300 s | routes `document-service-root`, `document-service-delete-all` |
| Response timeout, SSE routes | none (`-1`) | `document-service-events`, `document-service-cleanup-jobs-events`, `rag-service-query-stream`, `data-loader-dataset-progress` |
| Circuit breaker | one per backend host; opens at 50 % failures over the last 20 calls (at least 10); open 15 s; 3 trial calls | `resilience4j.circuitbreaker.configs.upstream`, `filter/UpstreamCircuitBreakerFilter.kt` |

The response timeout runs from the start of the request until the backend's response headers
arrive, so it includes sending the request body; it does not limit how long a response body
streams. Only timeouts and connection-level I/O failures count against a breaker; a backend's own
4xx or 5xx answer does not. SSE routes are not behind a breaker. The gateway retries no request.
All values are in `services/api-gateway/src/main/resources/application.yml`.

## Responses outside the envelope

| Status | When | Body |
|---|---|---|
| 400 | Spring Security's firewall rejects the path (`//`, `/./`, `/../`, `;`, encoded `/` or `.`) | empty |
| 429 | the per-tenant rate limiter (`RequestRateLimiter`: 100 req/s, burst 150; queries 20 req/s, burst 30) | empty; `X-RateLimit-*` headers |
| 404 | no route matches the path | Boot's default error JSON |
| 500 | an upstream failure not listed above (for example the backend resets the connection mid-request) | Boot's default error JSON |
| any | a backend's own response | the backend's body, unchanged |
