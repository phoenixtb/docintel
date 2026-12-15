# Contract — internal authentication (gateway and services → backends)

Backends do not validate JWTs. They trust identity headers only on a request that carries a valid
`X-Internal-Service-Token`: an HMAC that the gateway, or a calling service, computes with the
shared `INTERNAL_GATEWAY_SECRET`. This page defines the headers, the token, which paths are open,
what a rejection looks like, and what the token does not protect.

## Headers the gateway emits

`TenantFilter` first removes every inbound header whose name starts, in any case, with `x-user-`,
`x-tenant-`, `x-org-` or `x-internal-`. It then sets the identity headers from the validated JWT.
A header without a source claim is absent, never client-controlled.

| Header | Source | Always present |
|---|---|---|
| `X-Request-Id` | client value if sent, else a generated UUID (`RequestCorrelationFilter`) | yes |
| `X-Tenant-Id` | claim `tenant_id`; a JWT without it gets 403 `TENANT_CLAIM_MISSING` | yes |
| `X-User-Id` | claim `sub` | when non-blank |
| `X-User-Email` | claim `email` | when non-blank |
| `X-User-Name` | claim `name`, else `preferred_username` | when non-blank |
| `X-User-Role` | claim `role` if it is `platform_admin`, `tenant_admin` or `tenant_user`; otherwise `tenant_user` | yes |
| `X-User-Roles` | claim `roles` (fine-grained permissions), comma-joined | yes (may be empty) |
| `X-User-Clearance` | claim `clearance`, default `internal` | yes |
| `X-Internal-Service-Token` | gateway-style token (below) | yes |

The Zitadel action `config/zitadel/actions-v2/main.py` emits `tenant_id`, `role`, `roles` and
`clearance`. The gateway sets no `X-Org-*`, `X-User-Department` or `X-User-Region` header, so
those are always absent behind the gateway. Under the `dev` profile (no JWT) the gateway sends
tenant `default`, role `tenant_user` and no user headers.

## The token

`HMAC-SHA256(message, INTERNAL_GATEWAY_SECRET)`, lower-case hex (64 characters), UTF-8 throughout.

| Form | Message | Sent by |
|---|---|---|
| gateway-style | `"{X-Request-Id}:{X-Tenant-Id}:{X-User-Id}"` (an absent header is the empty string) | api-gateway `InternalAuthFilter`, on every routed request |
| service-style | `":{X-Tenant-Id}:"` | services and operator scripts calling another service directly |

Implementations: `lib/docintel-common/docintel_common/internal_auth.py` (`compute_internal_token`,
`compute_service_token`, `verify_internal_token`, constant-time compare);
`HmacUtils` in document-service and admin-service.

A service-style caller may also send `X-Request-Id` for tracing; it is not part of that message.

## How each backend verifies

| Backend | Forms accepted | Open without a token |
|---|---|---|
| document-service, admin-service (`InternalAuthFilter`) | gateway-style from the received headers, or service-style | `/actuator/**`, `/v3/api-docs/**`, `/swagger-ui/**` |
| data-loader (`require_internal_token`) | gateway-style from the received headers, or service-style | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json` |
| analytics-service-py (`require_internal_token` on the `api` router) | gateway-style from the received headers, or service-style | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json` |
| ingestion-service (`require_internal_token`) | gateway-style from the received headers only; a service-style token verifies only when the caller sends neither `X-Request-Id` nor `X-User-Id` | `/health`, `/metrics`, `/docs` |
| rag-service (`require_internal_token`, on query, conversation and `/vector-stats` routes) | as ingestion-service | `/health`, `/metrics`, and unverified: `/`, `/models` and the `/internal/settings-cache`, `/internal/user-settings-cache`, `/internal/model-profiles*` routes |

data-loader takes the tenant only from the verified `X-Tenant-Id`; a request body `tenant_id` is
ignored. analytics-service-py records query and feedback events under the verified `X-Tenant-Id`,
ignoring the body `tenant_id`. In both, a verified request without `X-Tenant-Id` where a tenant is
needed gets 403.

Known exception: rag-service `DELETE /internal/conversations/tenant` compares the token with the
raw secret instead of verifying an HMAC, so admin-service's signed call to it is refused.

## Rejection

No token, a token that verifies in neither accepted form, or a service started without
`INTERNAL_GATEWAY_SECRET` → `403` with the common error envelope:

```json
{"error": {"code": "FORBIDDEN", "message": "Invalid X-Internal-Service-Token", "request_id": "…"}}
```

The `message` varies by cause and service; clients branch on the status and `code` only.

## Callers

| Caller | Target | Form |
|---|---|---|
| api-gateway | every routed backend | gateway-style |
| admin-service `DocumentServiceClient`, `AnalyticsServiceClient`, `RagServiceClient` | document-, analytics-, rag-service | service-style, with `X-Request-Id` |
| document-service `VectorStoreClient` | ingestion-service | service-style, with `X-Request-Id` when one is in the MDC |
| data-loader and ingestion-service `document_client.py` | document-service | service-style, with `X-Request-Id` |
| `scripts/seed-data.sh` | data-loader on the host port | service-style; secret from the environment or `.env` |
| `tests/integration/run_tests.py` (seeding) | data-loader on the host port | service-style; secret from `.env` or the environment |
| compose healthchecks, Prometheus | `/health`, `/actuator/**`, `/metrics` | none (open paths) |

## Limitations

- **The token binds three values only.** `X-User-Role`, `X-User-Roles`, `X-User-Clearance`,
  `X-User-Email`, `X-User-Name`, the method, the path and the body are unsigned. A holder of one
  valid token can change any of them.
- **No expiry and no replay protection.** A captured token stays valid for its
  request id/tenant/user triple until the secret is rotated.
- **A service token is a constant bearer secret per tenant.** It ignores `X-User-Id`, so its holder
  can act as any user and any role in that tenant.
- **One secret for every service, no audience.** A token accepted by one backend is accepted by
  all, and any compromised service can mint tokens for any tenant.
- **The message is not length-prefixed.** Fields are joined with `:` without escaping, and the
  gateway keeps a client-supplied `X-Request-Id`, so field boundaries are ambiguous.

The replacement (a short-lived signed internal token that carries every identity claim, with an
audience) is a separate change.
