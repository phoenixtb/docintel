# Contract — internal authentication (gateway and services → backends)

Backends do not validate user JWTs. A backend accepts a request from exactly two kinds of caller,
each proven by one header, and takes the caller's identity from what that header signs and from
nothing else. Decision record: [ADR-0003](../adr/0003-gateway-signed-identity.md).

| Caller | Header | What is signed | Key |
|---|---|---|---|
| the API gateway, for a user | `X-Internal-Identity` | the whole identity, for one backend, for 60 seconds | EC P-256 private key held by the gateway only |
| another backend, for a tenant | `X-Internal-Service-Token` | the tenant | `INTERNAL_GATEWAY_SECRET`, shared by the six backends |

## The identity token (`X-Internal-Identity`)

A compact JWS signed with ES256. The gateway issues one per forwarded request
(`InternalIdentityFilter`, `InternalIdentitySigner`).

Header: `{"alg": "ES256", "typ": "docintel-identity+jwt"}`. No `kid`: a verifier tries each
configured public key.

| Claim | Type | Value | Present |
|---|---|---|---|
| `iss` | string | `docintel-gateway` | always |
| `aud` | string | the one backend the route forwards to (table below) | always |
| `iat`, `exp` | number (epoch seconds) | issue time; `iat` + 60 s (`docintel.security.internal-identity.ttl`, at most 5 min) | always |
| `tenant` | string | access-token claim `tenant_id`; a JWT without it gets 403 `TENANT_CLAIM_MISSING` at the gateway | always |
| `sub` | string | access-token claim `sub` (the user id) | when non-blank |
| `role` | string | `platform_admin`, `tenant_admin` or `tenant_user`; any other access-token `role` becomes `tenant_user` | always |
| `roles` | array of strings | access-token claim `roles` (fine-grained permissions); may be empty | always |
| `clearance` | string | access-token claim `clearance`, default `internal` | always |
| `email`, `name` | string | access-token `email`; `name`, else `preferred_username` | when non-blank |
| `rid` | string | the request id (`X-Request-Id`) the token was issued for | always |

### Audiences

Every gateway route declares `metadata.audience`; the gateway refuses to start with a route that
names none or an unknown one (`RouteAudienceCheck`), and answers 503 rather than forward without
one. Each backend accepts only its own name.

| `aud` | Backend | Where the backend fixes it |
|---|---|---|
| `document-service` | document-service | `InternalIdentityConfig.AUDIENCE` |
| `admin-service` | admin-service | `InternalIdentityConfig.AUDIENCE` |
| `rag-service` | rag-service | `IDENTITY_AUDIENCE` in `src/api/dependencies.py` |
| `ingestion-service` | ingestion-service | `IDENTITY_AUDIENCE` in `src/api/main.py` |
| `data-loader` | data-loader | `IDENTITY_AUDIENCE` in `src/api/main.py` |
| `analytics-service` | analytics-service-py | `IDENTITY_AUDIENCE` in `src/main.py` |

### Verification

Implementations: `InternalIdentityVerifier` in document-service and admin-service (Nimbus JOSE);
`verify_identity_token` in `lib/docintel-common/docintel_common/internal_auth.py` (PyJWT). A
token is refused unless every row holds, checked in this order:

| Check | Refused when |
|---|---|
| size | longer than 8192 characters |
| shape | not a three-part compact JWS |
| `alg` | anything but `ES256` (so `none`, and HMAC keyed with the public key, never reach a key) |
| `typ` | anything but `docintel-identity+jwt`, compared exactly, case included (a user's access token is not an identity token) |
| `crit` | present and non-empty |
| signature | matches none of the configured public keys |
| `iss` | not `docintel-gateway` |
| `aud` | not exactly this backend: a string equal to its name, or a one-element array holding it |
| payload | not a JSON object; a member name repeated; `NaN` or `Infinity` anywhere |
| `iat`, `exp` | missing or not an integer (whole epoch seconds; a fraction is refused, not rounded); `exp` ≤ now − 5 s; `iat` > now + 5 s; `exp` − `iat` > 300 s |
| `role` | missing or blank |
| types | `tenant`, `sub`, `role`, `clearance`, `email`, `name`, `rid` present and not a string; `roles` present and not an array of strings (`null` included) |

The table holds for both implementations: where a library is more lenient than a row (Nimbus
turns a numeric `sub` into a string and truncates a fractional time; `json.loads` keeps the last
of two members and reads `NaN`), the verifier checks the signed payload itself. The payload row
is checked after the signature and reported as the same refusal.

A token without `tenant` verifies and yields an empty tenant, which the backend then refuses with
`TENANT_IDENTITY_MISSING` (below), so the two failures keep different codes.

### Keys

| Variable | Format | Given to |
|---|---|---|
| `INTERNAL_IDENTITY_PRIVATE_KEY` | base64 of the PKCS#8 DER private key, EC P-256 | api-gateway only |
| `INTERNAL_IDENTITY_PUBLIC_KEYS` | comma-separated base64 of SPKI DER public keys, EC P-256 | the six backends |

`scripts/setup.sh` generates the pair (`ensure_identity_key_pair`) and compose refuses to start
without either. The gateway and every backend validate their key at startup and do not start
with a missing or malformed one, or one on another curve (secp256k1 included). The list holds more than one key only during a rotation
(runbook: `docs/dev/mental-model/gotchas-and-runbook.md`).

### Test vectors

`internal-auth.vectors.json` beside this file holds one token signed by the gateway's signer and
one signed by the Python test signer, their public key, the instants at which they are valid and
expired, and the identity they carry. The gateway's signer test, both Kotlin verifiers and the
Python verifier run against a copy inside their module; `scripts/check-identity-vector-copies.sh`
(CI) fails when a copy differs.

## The service token (`X-Internal-Service-Token`)

`HMAC-SHA256(":{X-Tenant-Id}:", INTERNAL_GATEWAY_SECRET)`, lower-case hex (64 characters), UTF-8
throughout. An absent `X-Tenant-Id` is the empty string. Implementations: `compute_service_token`
and `verify_service_token` (`docintel_common.internal_auth`); `HmacUtils` in document-service and
admin-service. Comparison is constant-time over bytes, so a non-ASCII token is a refusal, not an
error. A tenant id containing `:` is refused: the message is the tenant between two separators.

A service caller may send `X-Request-Id` for tracing; nothing signs it.

The gateway does not hold `INTERNAL_GATEWAY_SECRET` and never sends this header. The earlier
gateway form of the token, an HMAC over request id, tenant and user, is accepted nowhere.

## Authenticating a request

Every backend applies the same rule (`InternalAuthFilter` in Kotlin, `authenticate_request` in
Python):

1. `X-Internal-Identity` present → verify it as above. Valid: a **GATEWAY** caller. Invalid: 403,
   even when a valid service token is also present.
2. Otherwise `X-Internal-Service-Token` present and valid for the request's `X-Tenant-Id` → a
   **SERVICE** caller.
3. Otherwise 403.

| Value | GATEWAY caller | SERVICE caller |
|---|---|---|
| tenant | claim `tenant` | the signed `X-Tenant-Id` |
| user id | claim `sub` | none |
| role | claim `role` | `tenant_user` |
| permissions | claim `roles` | none |
| clearance | claim `clearance` | none (`internal` where one is needed) |
| email, name | claims `email`, `name` | none |

**No backend reads an `X-User-*`, `X-Tenant-*` or `X-Org-*` request header after
authentication.** In document-service and admin-service the filter chain continues with an
`IdentityHeaderRequest`, which answers those header names from the verified caller and hides
whatever the inbound request carried, so controllers that declare `@RequestHeader("X-Tenant-Id")`
receive the verified value. The Python services read the `VerifiedCaller` object.

The gateway still removes every inbound `x-user-*`, `x-tenant-*`, `x-org-*` and `x-internal-*`
header (`TenantFilter`) and still forwards `X-Tenant-Id`, `X-User-Id`, `X-User-Role`,
`X-User-Roles`, `X-User-Clearance`, `X-User-Email` and `X-User-Name` set from the access token.
Those forwarded headers are for network traces and proxies; no backend decides on them.

`X-Request-Id` is the client's value if it matches `^[A-Za-z0-9._-]{1,64}$`, else a generated
UUID (`RequestCorrelationFilter`). Backends use the header for log correlation; the `rid` claim
records which request the token was issued for and is not compared with the header.

### Open paths

| Backend | Open without credentials |
|---|---|
| document-service, admin-service | `/actuator/**`, `/v3/api-docs/**`, `/swagger-ui/**` |
| data-loader, analytics-service-py, ingestion-service | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json` |
| rag-service | `/health`, `/metrics`, FastAPI `/docs`, `/openapi.json`, `/` (static service info) |

## Rules every backend follows

- **No tenant, no request.** A verified request without a tenant is refused with 403
  `TENANT_IDENTITY_MISSING` (data-loader: 403 `FORBIDDEN`). Nothing substitutes a tenant:
  `default` is an ordinary tenant id. Code that runs outside a request (schedulers, startup) has
  no tenant, which row-level security matches to no row, until it sets one or elevates explicitly.
- **Tenant, user, role, permissions and clearance come from the verified caller, never from the
  body, the query string or a header.** Body fields named `tenant_id` or `user_id` are still
  accepted and ignored.
- **A route that acts for a user needs a user**: 403 `USER_IDENTITY_MISSING` for a SERVICE
  caller or a token without `sub`. In rag-service these are the conversation routes, a query that
  names a `conversation_id` and `DELETE /internal/user-settings-cache`; in analytics-service-py,
  `POST /events/feedback`; in admin-service, `/internal/users/me/preferences`.
- **A SERVICE caller has a tenant and nothing else**: wherever a backend decides on a role, a
  permission, a clearance or a user, it gets the lowest answer. It is refused on admin-service
  platform routes, cannot name another tenant in a path, and cannot assign roles. It is not
  refused on tenant routes for its own tenant, whatever the operation: backends leave the
  question of which role may perform an operation to OPA at the gateway, which a service call
  does not pass (see Limitations). One route is written for services only: rag-service
  `DELETE /internal/conversations/tenant` accepts only a SERVICE caller (403
  `SERVICE_CALLER_REQUIRED`), and rag-service's path-tenant and platform checks let a SERVICE
  caller through because the calling backend has already authorised the operation.
- **Conversations belong to one user of one tenant.** rag-service matches every conversation
  read, write, history load and message insert on tenant and user id (`src/db.py`); another
  user's conversation answers exactly like a missing one.
- **rag-service binds the row-level-security variables from the verified caller**
  (`require_tenant`): tenant and `role`.
- **ingestion-service** deletes vectors only for the caller's tenant; a caller whose signed role
  is `platform_admin` may name another. A `documents.ready` message without a tenant is logged
  at ERROR, acknowledged and dropped.
- **analytics-service-py** aggregate reads (`/analytics/*`) are unfiltered only for a signed
  `platform_admin` role; every other caller is scoped to its verified tenant. The `tenant_id`
  query parameter is never used for scoping. Events are recorded under the verified tenant and
  user.
- **Logs carry tenant and user only once verified.** Until authentication succeeds the log
  context holds `-` for both, so a refused request never logs a claimed identity as fact.

## Rejection

No credentials, credentials that do not verify, or a service token while the backend has no
`INTERNAL_GATEWAY_SECRET` → `403` with the common error envelope:

```json
{"error": {"code": "FORBIDDEN", "message": "Invalid X-Internal-Identity", "request_id": "…"}}
```

The `message` varies by cause and service and never says why a token failed; the reason
(`expired`, `audience is not rag-service`, …) is logged at WARN. Clients branch on the status
and `code` only.

## Callers

| Caller | Target | Credential |
|---|---|---|
| api-gateway | every routed backend | identity token for that backend |
| admin-service `DocumentServiceClient`, `AnalyticsServiceClient`, `RagServiceClient` | document-service, analytics-service-py, rag-service `DELETE /internal/conversations/tenant` | service token, with `X-Request-Id` |
| document-service `VectorStoreClient` | ingestion-service | service token, with `X-Request-Id` when one is in the MDC |
| data-loader and ingestion-service `document_client.py` | document-service | service token, with `X-Request-Id` |
| `scripts/seed-data.sh` | data-loader on the host port | service token; secret from the environment or `.env` |
| `tests/integration/run_tests.py` (seeding) | data-loader on the host port | service token; secret from `.env` or the environment |
| compose healthchecks, Prometheus | `/health`, `/actuator/**`, `/metrics` | none (open paths) |

## Limitations

- **A captured identity token can be replayed for up to 65 seconds** at the backend it names,
  for any method, path and body: the token binds who is calling, not what is asked. There is no
  `jti` and no replay cache.
- **The service token is unchanged**: a constant bearer secret per tenant, without expiry or
  audience, computed from one secret that all six backends hold. Any backend, or anyone who
  reads `INTERNAL_GATEWAY_SECRET`, can act as a service for any tenant at any backend. Such a
  caller has no user and no platform role, so platform routes and user-owned data
  (conversations, preferences) are closed to it. Tenant routes are not, and they include writes
  a tenant user could not make through the gateway: admin-service tenant settings, model
  profiles, the tenant's user list and its cache; document-service `DELETE
  /internal/documents/all`; rag-service `DELETE /internal/conversations/tenant`. admin-service
  has no service callers today and accepts them all the same. Replacing the token with
  per-service signed tokens, so that each backend names the services it accepts, is the next
  change (ADR-0003, "Not decided here").
- **The private key sits in `.env` and in the gateway container's environment.** Anyone who can
  read either can sign any identity for any backend. A secret manager is a deployment decision
  outside this repository.
- **Public keys are distributed by configuration, not discovered.** Rotation restarts every
  backend twice (add the new key, later drop the old one).
- **A backend cannot revoke an identity.** A user whose role was lowered keeps the old role in
  tokens the gateway issues until their access token expires; the identity token only repeats
  what the access token says.
