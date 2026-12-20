# API Gateway

**Language/Framework:** Kotlin · Spring Cloud Gateway (WebFlux / Netty)  
**Port:** `8080`  
**Source:** `services/api-gateway/`

---

## Responsibilities

- Single entry point for all client traffic
- JWT authentication via Zitadel OIDC
- RBAC authorization via OPA (Open Policy Agent)
- Per-tenant rate limiting and quota enforcement
- Request routing with path rewriting to downstream services
- Header injection (tenant claims extracted from JWT)

---

## Filter Execution Order

Filters run in priority order before any route handler (orders as in the code):

| Order | Filter | Purpose |
|-------|--------|---------|
| WebFilter, `HIGHEST_PRECEDENCE` | `RequestCorrelationFilter` | Chooses the request's `X-Request-Id` (client's if well-formed, else a UUID) before the security chain, so every problem document carries it |
| WebFilter, `-100` | Spring Security | Verifies the JWT (see Security) |
| `HIGHEST_PRECEDENCE + 10` | `SecurityHeadersFilter` | Adds HSTS, CSP and related response headers to routed responses |
| `-100` | `TenantFilter` | Extracts `tenant_id`/`role`/user fields from the verified JWT, injects them as `X-*` headers |
| `-99` | `InternalAuthFilter` | Signs `X-Internal-Service-Token` over request id, tenant and user |
| `-98` | `OpaAuthorizationFilter` | Calls OPA `/v1/data/docintel/authz/allow` — fails closed (403 if OPA is down) |
| `-97` | `QuotaEnforcementFilter` | Enforces Redis-backed per-tenant document and daily query quotas |
| route filters (`1`…) | Rate limiter | Token bucket per tenant via `RedisRateLimiter` |
| `10001` | `UpstreamCallFilter` | Per-backend circuit breaker around the proxied call; marks its failures for the 503/504 problems |

---

## JWT Claim Extraction (`TenantFilter`)

Tries the following sources in order to resolve `tenant_id`:
1. Direct `tenant_id` JWT claim
2. Nested `tenant.tenant_id` map (Zitadel scope format)
3. First group matching `tenant-*` pattern from `groups` claim

Role is extracted from the `role` JWT claim (default: `tenant_user`).

Headers forwarded downstream:

| Header | Source |
|--------|--------|
| `X-Tenant-Id` | Resolved tenant ID |
| `X-User-Role` | JWT `role` claim |
| `X-User-Id` | JWT `sub` |
| `X-User-Email` | JWT `email` |
| `X-User-Name` | JWT `name` / `preferred_username` |
| `Authorization` | Original JWT, passed through |

---

## OPA Authorization (`OpaAuthorizationFilter`)

All non-health requests are evaluated against the OPA policy at `config/opa/policies/docintel.rego`.

Input sent to OPA:
```json
{
  "method": "PATCH",
  "path": "/api/v1/tenants/alpha/settings",
  "role": "tenant_admin",
  "tenant_id": "alpha"
}
```

**Policy summary:**

| Role | Access |
|------|--------|
| `platform_admin` | Unrestricted |
| `tenant_admin` | All routes except `/api/v1/admin*` and `/api/v1/tenants*` (platform-only), plus own tenant's `/settings` and `/users` |
| `tenant_user` | Documents (GET), queries, conversations, feedback, analytics, vector-stats, sample-datasets |

OPA container runs with `--watch` so policy file changes hot-reload automatically.

---

## Quota Enforcement (`QuotaEnforcementFilter`)

Redis keys used:

| Key | Meaning |
|-----|---------|
| `quota:{tenant_id}:limit:documents` | Max document count (set by admin-service on tenant create/update) |
| `quota:{tenant_id}:doc_count` | Current document count |
| `quota:{tenant_id}:limit:queries_per_day` | Max daily queries |
| `quota:{tenant_id}:daily_queries:{date}` | Today's query count (TTL ~25h) |

Returns `429 Too Many Requests` with `X-Quota-Exceeded` header when exceeded.

---

## Rate Limiting

Two Redis rate limiters (token bucket):

| Limiter Bean | Routes | Rate | Burst |
|---|---|---|---|
| `defaultRedisRateLimiter` | All routes (default) | 100 req/s | 150 |
| `queryRedisRateLimiter` | `/api/v1/query`, `/api/v1/query/stream` | 20 req/s | 30 |

Key resolver: `X-Tenant-Id` header (tenant-scoped).

---

## Route Table (docker profile)

| Gateway Path | Rewrites To | Service |
|---|---|---|
| `GET,PATCH /api/v1/tenants/*/settings` | `/internal/tenants/{tid}/settings` | admin-service:8082 |
| `/api/v1/tenants`, `/api/v1/tenants/**` | `/internal/tenants{segment}` | admin-service:8082 |
| `/api/v1/admin/**` | `/internal/{segment}` | admin-service:8082 |
| `/api/v1/documents`, `/api/v1/documents/**` | `/internal/documents{segment}` | document-service:8081 |
| `/api/v1/documents/all` (DELETE) | `/internal/documents/all` | document-service:8081 |
| `/api/v1/query` | `/query` | rag-service:8000 |
| `/api/v1/query/stream` | `/query/stream` | rag-service:8000 |
| `/api/v1/conversations`, `/api/v1/conversations/**` | `/conversations{segment}` | rag-service:8000 |
| `/api/v1/models` | `/models` | rag-service:8000 |
| `/api/v1/vector-stats` | `/vector-stats` | rag-service:8000 |
| `/api/v1/classify-domain` | `/classify-domain` | rag-service:8000 |
| `/api/v1/sample-datasets/**` | `/sample-datasets{segment}` | rag-service:8000 |
| `/api/v1/feedback` | `/events/feedback` | analytics-service:8001 |
| `/api/v1/analytics/**` | `/analytics/{segment}` | analytics-service:8001 |

---

## Security (Spring Security)

- One chain for every profile: a valid JWT is required on port 8080 for everything but `GET /health` and `/openapi.json`. The token's signature (keys from `ZITADEL_JWK_SET_URI`, the internal Docker URL), `exp` (required)/`nbf`, `iss` (`ZITADEL_ISSUER_URI`) and `aud` (must contain `ZITADEL_PROJECT_ID`) are checked; the gateway does not start if the issuer, audience or key-set URI is blank. If the JWKS cannot be fetched for a key the gateway has not cached, the answer is 503 `SERVICE_UNAVAILABLE`, not 401.
- Actuator (`/actuator/health`, `/actuator/prometheus`, …) is served only on the management port 9080, which compose does not publish.
- Error responses: [contracts/gateway-errors.md](../contracts/gateway-errors.md).
- CSRF disabled.
- CORS: only the origins listed in `CORS_ALLOWED_ORIGINS` (`docintel.cors.allowed-origins`, comma-separated); methods `GET, POST, PUT, PATCH, DELETE, OPTIONS`; `allowCredentials=true`.

---

## Key Files

| File | Purpose |
|------|---------|
| `config/GatewayConfig.kt` | OPA WebClient bean, rate limiter beans, key resolver |
| `config/SecurityConfig.kt` | Spring Security, CORS, JWT resource server |
| `filter/RequestCorrelationFilter.kt` | `X-Request-Id` choice (WebFilter, first) |
| `filter/TenantFilter.kt` | JWT extraction, header injection (order -100) |
| `filter/InternalAuthFilter.kt` | internal token signing (order -99) |
| `filter/OpaAuthorizationFilter.kt` | OPA RBAC enforcement (order -98) |
| `filter/QuotaEnforcementFilter.kt` | Redis-backed quota enforcement (order -97) |
| `filter/UpstreamCallFilter.kt` | per-backend circuit breaker; marks proxied-call failures (order 10001) |
| `error/UpstreamErrorHandler.kt` | 503/504 problem documents for proxied-call failures |
| `controller/HealthController.kt` | `GET /health` (public, reports OPA and Redis) |
| `application.yml` | the one route table, rate limiters, timeouts, JWT checks, management port, breaker settings |
| `application-docker.yml` | Redis host and password inside compose |

---

## Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `ZITADEL_JWK_SET_URI` | none (required) | JWKS endpoint for JWT validation (compose: `http://zitadel-oidc/oauth/v2/keys`) |
| `ZITADEL_ISSUER_URI` | none (required) | exact `iss` of accepted tokens (compose: `http://localhost:9095`) |
| `ZITADEL_PROJECT_ID` | none (required) | required in `aud`; from `config/zitadel/generated.env` |
| `GATEWAY_CONNECT_TIMEOUT_MS` | `2000` | connect timeout to backends |
| `GATEWAY_RESPONSE_TIMEOUT` | `60s` | default wait for a backend's response headers |
| `ADMIN_SERVICE_URL` | `http://localhost:8082` (compose: `http://admin-service:8082`) | Admin service URL |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:3001` | comma-separated origins allowed by CORS |
| `OPA_URL` | `http://opa:8181` | OPA policy engine URL |
| `SPRING_DATA_REDIS_PASSWORD` | `redissecret` | Redis password |
