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
| `X-Request-Id` | client value if it matches `^[A-Za-z0-9._-]{1,64}$`, else a generated UUID (`RequestCorrelationFilter`) | yes |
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
those are always absent behind the gateway. A request without a valid JWT is never forwarded,
in any profile.

## The token

`HMAC-SHA256(message, INTERNAL_GATEWAY_SECRET)`, lower-case hex (64 characters), UTF-8 throughout.

| Form | Message | Sent by |
|---|---|---|
| gateway-style | `"{X-Request-Id}:{X-Tenant-Id}:{X-User-Id}"` (an absent header is the empty string) | api-gateway `InternalAuthFilter`, on every routed request |
| service-style | `":{X-Tenant-Id}:"` | services and operator scripts calling another service directly |

Implementations: `lib/docintel-common/docintel_common/internal_auth.py` (`compute_internal_token`,
`compute_service_token`, `verify_internal_token` for one form, `verify_request_token` for either
form); `HmacUtils` in document-service and admin-service. Comparison is constant-time over bytes, so
a non-ASCII token is a refusal, not an error.

A service-style caller may also send `X-Request-Id` for tracing; it is not part of that message.

### Field rule: no `:` in a signed field

The fields are joined with an unescaped `:`, so a `:` inside one moves the boundaries:
`"x:victim:acme:u7"` is the message for request `x:victim`, tenant `acme`, user `u7` and equally
for request `x`, tenant `victim`, user `acme:u7`. Two rules close this:

| Rule | Where |
|---|---|
| The gateway keeps a client `X-Request-Id` only if it is 1–64 characters of `[A-Za-z0-9._-]`; anything else is replaced with a UUID before it is signed | `RequestCorrelationFilter` |
| A verifier refuses a token when the `X-Request-Id`, `X-Tenant-Id` or `X-User-Id` it checks contains `:` | `verify_internal_token`, `HmacUtils.verify` |

Zitadel user ids are numeric strings, so no legitimate `sub` contains `:`. A tenant id containing
`:` fails closed: every request for that tenant is refused with 403. The service-style check passes
the empty string for request id and user, so a service caller's `X-Request-Id` is not constrained.

## How each backend verifies

| Backend | Forms accepted | Open without a token |
|---|---|---|
| document-service, admin-service (`InternalAuthFilter`) | gateway-style from the received headers, or service-style | `/actuator/**`, `/v3/api-docs/**`, `/swagger-ui/**` |
| data-loader (`require_internal_token`) | gateway-style from the received headers, or service-style | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json` |
| analytics-service-py (`require_internal_token` on the `api` router) | gateway-style from the received headers, or service-style | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json` |
| ingestion-service (`require_internal_token`) | gateway-style from the received headers, or service-style | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json` |
| rag-service (`require_internal_token`, on query, conversation, `/models`, `/vector-stats` and every `/internal/*` route) | gateway-style from the received headers, or service-style | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json`, and unverified: `/` (static service info) |

Every Python backend calls `verify_caller` (`docintel_common.internal_auth`); document-service
and admin-service apply the same two checks in `InternalAuthFilter`.

## Caller kind and what a backend takes from the identity

The form that verified is the **caller kind**: `GATEWAY` (a user whose JWT the gateway
validated) or `SERVICE` (another backend acting for a tenant). The service form is tried first,
so a token that verifies in both forms, which needs an empty request id and user id, is
`SERVICE`. Kotlin keeps the kind in the request attribute set by `InternalAuthFilter`
(admin-service also in `Caller.kind`); Python in `VerifiedCaller.kind`.

| Value | GATEWAY caller | SERVICE caller |
|---|---|---|
| tenant | signed `X-Tenant-Id` | signed `X-Tenant-Id` |
| user id | signed `X-User-Id` | none: the header is unsigned and is dropped (Python) |
| role | `X-User-Role`, unsigned (Limitations) | rag-service and ingestion-service: `tenant_user`; admin-service platform routes: refused; elsewhere the unsigned header |

Rules every backend follows:

- **No tenant, no request.** A verified request without `X-Tenant-Id` is refused with 403
  `TENANT_IDENTITY_MISSING` (data-loader: 403 `FORBIDDEN`). Nothing substitutes a tenant:
  `default` is an ordinary tenant id that must be sent like any other. Code that runs outside a
  request (schedulers, startup) has no tenant, which row-level security matches to no row, until
  it sets one or elevates explicitly.
- **Tenant, user and role come from the headers above, never from the body or the query
  string.** Body fields named `tenant_id` or `user_id` are still accepted and ignored.
- **A route that acts for a user needs a signed user**: 403 `USER_IDENTITY_MISSING` otherwise.
  In rag-service these are the conversation routes, a query that names a `conversation_id` and
  `DELETE /internal/user-settings-cache`; in analytics-service-py, `POST /events/feedback`.
- **Conversations belong to one user of one tenant.** rag-service matches every conversation
  read, write, history load and message insert on tenant and signed user id (`src/db.py`);
  another user's conversation answers exactly like a missing one (404; a query naming it gets an
  empty history and stores nothing). `DELETE /internal/conversations/tenant` is the one
  tenant-wide operation and accepts only a SERVICE caller (403 `SERVICE_CALLER_REQUIRED`).
- **rag-service binds the row-level-security variables from the verified identity**
  (`require_tenant`), not from raw headers in middleware.
- **ingestion-service** deletes vectors only for the signed tenant; a GATEWAY caller with
  `platform_admin` may name another. A `documents.ready` message without a tenant is logged at
  ERROR, acknowledged and dropped.

data-loader takes the tenant only from the verified `X-Tenant-Id`; a request body `tenant_id` is
ignored. analytics-service-py records query and feedback events under the verified `X-Tenant-Id` and the
signed `X-User-Id`, ignoring the body `tenant_id` and `user_id`. In both, a verified request without `X-Tenant-Id` where a tenant is
needed gets 403.

analytics-service-py aggregate reads (`/analytics/*`) are unfiltered only when `X-User-Role` is
`platform_admin`. Every other caller, including a service-style caller that sends no role, is
scoped to the verified `X-Tenant-Id`; without one the read gets 403. `default` is an ordinary
tenant id. The `tenant_id` query parameter is never used for scoping.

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
| admin-service `DocumentServiceClient`, `AnalyticsServiceClient`, `RagServiceClient` | document-service, analytics-service-py, rag-service `DELETE /internal/conversations/tenant` | service-style, with `X-Request-Id` |
| document-service `VectorStoreClient` | ingestion-service | service-style, with `X-Request-Id` when one is in the MDC |
| data-loader and ingestion-service `document_client.py` | document-service | service-style, with `X-Request-Id` |
| `scripts/seed-data.sh` | data-loader on the host port | service-style; secret from the environment or `.env` |
| `tests/integration/run_tests.py` (seeding) | data-loader on the host port | service-style; secret from `.env` or the environment |
| compose healthchecks, Prometheus | `/health`, `/actuator/**`, `/metrics` | none (open paths) |

## Limitations

- **The token binds three values only.** `X-User-Role`, `X-User-Roles`, `X-User-Clearance`,
  `X-User-Email`, `X-User-Name`, the method, the path and the body are unsigned. A holder of one
  valid token can change any of them, including setting `X-User-Role: platform_admin`, which
  bypasses row-level security in document-service and admin-service and unscopes analytics reads.
- **No expiry and no replay protection.** A captured token stays valid for its
  request id/tenant/user triple until the secret is rotated.
- **A service token is a constant bearer secret per tenant.** It ignores `X-User-Id`, so its holder
  can act as any user and any role in that tenant.
- **One secret for every service, no audience.** A token accepted by one backend is accepted by
  all, and any compromised service can mint tokens for any tenant.
- **The message is not length-prefixed.** Field boundaries hold only because of the field rule
  above; a field that legitimately needs `:` cannot be carried.

The replacement (a short-lived signed internal token that carries every identity claim, with an
audience) is a separate change.
