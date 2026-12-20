# Contract — internal authentication (gateway and services → backends)

Backends do not validate user JWTs. A backend accepts a request from exactly two kinds of caller,
each proven by one header, and takes the caller's identity from what that header signs and from
nothing else. Decision records: [ADR-0003](../adr/0003-gateway-signed-identity.md) (the gateway's
token), [ADR-0004](../adr/0004-per-service-keys.md) (the services' token).

| Caller | Header | What is signed | Key |
|---|---|---|---|
| the API gateway, for a user | `X-Internal-Identity` | the whole identity, for one backend, for 60 seconds | EC P-256 private key held by the gateway only |
| another backend or an operator, for a tenant | `X-Internal-Service-Token` | the calling service and the tenant, for one backend, for 60 seconds | EC P-256 private key of that caller, held by it only |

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
| `tenant` | string | access-token claim `tenant_id`; a JWT without it gets 403 `TENANT_CLAIM_MISSING`, one whose value is not a [tenant id](tenant-id.md) 403 `TENANT_CLAIM_INVALID`, at the gateway | always |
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

Implementations: `InternalIdentityVerifier` in `lib/docintel-identity-kotlin`, used by document-service and admin-service (Nimbus JOSE);
`verify_identity_token` in `lib/docintel-common/docintel_common/internal_auth.py` (PyJWT). A
token is refused unless every row holds, checked in this order:

| Check | Refused when |
|---|---|
| size | longer than 8192 characters |
| shape | not a three-part compact JWS |
| `alg` | anything but `ES256` (so `none`, and HMAC keyed with the public key, never reach a key) |
| `typ` | anything but `docintel-identity+jwt`, compared exactly, case included (a user's access token is not an identity token) |
| `crit` | present, whatever its value |
| signature | matches none of the configured public keys |
| `iss` | not `docintel-gateway` |
| `aud` | not exactly this backend: a string equal to its name, or a one-element array holding it |
| header, payload | not a JSON object; a member name repeated; `NaN` or `Infinity` anywhere |
| `iat`, `exp` | missing or not an integer (whole epoch seconds; a fraction is refused, not rounded); negative or past 9999-12-31 (253402300799); `exp` ≤ now − 5 s; `iat` > now + 5 s; `exp` − `iat` > 300 s |
| `role` | missing or blank |
| types | `tenant`, `sub`, `role`, `clearance`, `email`, `name`, `rid` present and not a string; `roles` present and not an array of strings (`null` included) |

The table holds for both implementations: where a library is more lenient than a row (Nimbus
turns a numeric `sub` into a string and truncates a fractional time; `json.loads` keeps the last
of two members and reads `NaN`), the verifier checks the signed text itself: the header before any key is tried, the payload
after the signature. The payload row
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
expired, and the identity they carry; its `service` block holds the same for a service token
signed by the Kotlin signer and one signed by the Python signer. The gateway's signer test, both
Kotlin verifiers and the Python verifier run against a copy inside their module;
`scripts/check-identity-vector-copies.sh` (CI) fails when a copy differs.

## The service token (`X-Internal-Service-Token`)

A compact JWS signed with ES256 by the calling service, one per request. Signers:
`ServiceTokenSigner` (`ServiceToken.kt` in `lib/docintel-identity-kotlin`) for document-service and admin-service;
`sign_service_token` in `docintel_common.internal_auth`; `scripts/lib/service_token.py` for an
operator.

Header: `{"alg": "ES256", "typ": "docintel-service+jwt"}`. No `kid`.

| Claim | Type | Value | Present |
|---|---|---|---|
| `iss` | string | the calling service: `admin-service`, `document-service`, `ingestion-service`, `data-loader` or `operator` | always |
| `aud` | string | the one backend called (the names in Audiences above) | always |
| `iat`, `exp` | number (epoch seconds) | issue time; `iat` + 60 s | always |
| `tenant` | string | the tenant the call acts for | when the call has one |

The token carries no user, role, permission or clearance. `X-Tenant-Id` on a service call is not
read. A service caller may send `X-Request-Id` for tracing; nothing signs it.

### Keys and trust

| Variable | Format | Given to |
|---|---|---|
| `INTERNAL_SERVICE_PRIVATE_KEY` | base64 of the PKCS#8 DER private key, EC P-256 | each backend that calls another, its own key only |
| `INTERNAL_SERVICE_PUBLIC_KEYS` | `issuer=key[,key][;issuer=key[,key]]`, each key base64 of an SPKI DER public key, EC P-256 | each backend that is called, listing exactly its callers |

A backend accepts a service token only from an issuer in its list. Empty or unset, it accepts
none. Compose builds both variables from one pair per caller in `.env`
(`SERVICE_KEY_<NAME>`, `SERVICE_PUBKEYS_<NAME>`; `scripts/setup.sh`, `ensure_service_key_pairs`):

| Backend | Signs as | Accepts service tokens from |
|---|---|---|
| admin-service | `admin-service` | nobody |
| document-service | `document-service` | `admin-service`, `data-loader`, `ingestion-service` |
| ingestion-service | `ingestion-service` | `document-service` |
| data-loader | `data-loader` | `operator` |
| rag-service | — | `admin-service` |
| analytics-service-py | — | `admin-service` |
| api-gateway | — (it sends the identity token) | — |

`SERVICE_KEY_OPERATOR` is passed to no container. Every backend validates both variables at
startup and does not start with a malformed list, an issuer named twice, an issuer without a key, one key listed for two issuers,
or a key that is not EC P-256; a backend that calls another does not start without its private
key. `tests/scripts/test_internal_identity_wiring.py` holds compose to the table.

### Verification

Implementations: `ServiceTokenVerifier` in document-service and admin-service;
`verify_service_token` in `docintel_common.internal_auth`. The checks are those of the identity
token (same limits, same code: `SignedTokenChecks` in Kotlin; where two checks fail at once the
logged reason may differ between the implementations), with these rows
replaced:

| Check | Refused when |
|---|---|
| trust | the backend's list is empty |
| `typ` | anything but `docintel-service+jwt` (an identity token is not a service token, nor the reverse) |
| signature | matches no key of any listed issuer |
| `iss` | not the issuer whose key verified the signature: a service cannot sign as another |
| `tenant` | present and not a string |

`role`, `sub` and the other identity claims are not read. A token without `tenant` verifies and
yields an empty tenant, refused afterwards with `TENANT_IDENTITY_MISSING`.

## Authenticating a request

Every backend applies the same rule (`InternalAuthFilter` in Kotlin, `authenticate_request` in
Python):

1. `X-Internal-Identity` present → verify it as above. Valid: a **GATEWAY** caller. Invalid: 403,
   even when a valid service token is also present.
2. Otherwise `X-Internal-Service-Token` present and valid → a **SERVICE** caller, known by the
   name of the service that signed.
3. Otherwise 403.

| Value | GATEWAY caller | SERVICE caller |
|---|---|---|
| tenant | claim `tenant` | claim `tenant` |
| calling service | none | claim `iss` |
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
- **A SERVICE caller has a tenant, the name of its service, and nothing else**: wherever a
  backend decides on a role, a permission, a clearance or a user, it gets the lowest answer. In
  ingestion-service it cannot name another tenant in a path. It is not refused on tenant routes for its own tenant,
  whatever the operation: backends leave the question of which role may perform an operation to
  OPA at the gateway, which a service call does not pass (see Limitations). Some routes are written
  for one service: rag-service `DELETE /internal/conversations/tenant`, analytics-service-py
  `GET /internal/analytics/tenant/stats` and `DELETE /internal/analytics/tenant`, and
  document-service `DELETE /internal/tenant-data` (queues every document of the tenant for
  deletion, answers `{"tenant_id", "documents_remaining"}`, and at 0 has removed the tenant's
  data sources) accept only a
  SERVICE caller whose issuer is `admin-service` (403 `SERVICE_CALLER_REQUIRED`); they act on
  the tenant the token was signed for and take none from the path. rag-service's
  path-tenant and platform checks let a SERVICE caller through because the calling backend has
  already authorised the operation.
- **admin-service accepts no service caller.** Its list is empty, so a service token is refused
  with 403 `FORBIDDEN` on every route, whoever signed it.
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
  user. `GET /internal/analytics/tenant/stats` answers
  `{"totalQueries", "queriesLast24h", "cacheHitRate"}` for the token's tenant.
  `DELETE /internal/analytics/tenant` removes that tenant's rows from every table that has a
  `tenant_id` and answers `{"tenant_id", "removed": {table: rows}}` once no query reads them
  (ClickHouse drops the rewritten parts from disk some minutes later). It waits 8 seconds:
  a removal still running is 503 `TENANT_REMOVAL_PENDING`, a store failure 503
  `ANALYTICS_STORE_UNAVAILABLE`; either way the call can be repeated.
  Events of the tenant that arrive afterwards (still in the `analytics.query` stream, or sent
  with a token not yet expired) are stored again.
- **Logs carry tenant and user only once verified.** Until authentication succeeds the log
  context holds `-` for both, so a refused request never logs a claimed identity as fact.

## Rejection

No credentials, credentials that do not verify, or a service token at a backend that lists no
callers → `403` with a problem document ([errors](errors.md)):

```json
{"type": "urn:docintel:problem:forbidden", "title": "Forbidden", "status": 403, "detail": "Invalid X-Internal-Identity", "code": "FORBIDDEN", "request_id": "…"}
```

The `message` varies by cause and service and never says why a token failed; the reason
(`expired`, `audience is not rag-service`, …) is logged at WARN. Clients branch on the status
and `code` only.

## Callers

| Caller | Target | Credential |
|---|---|---|
| api-gateway | every routed backend | identity token for that backend |
| admin-service `DocumentServiceClient`, `AnalyticsServiceClient`, `RagServiceClient` | document-service, analytics-service-py, rag-service `DELETE /internal/conversations/tenant` | service token signed as `admin-service`, with `X-Request-Id` |
| document-service `VectorStoreClient` | ingestion-service | service token signed as `document-service`, with `X-Request-Id` when one is in the MDC |
| data-loader and ingestion-service `document_client.py` | document-service | service token signed as `data-loader` / `ingestion-service`, with `X-Request-Id` |
| `scripts/seed-data.sh` | data-loader on the host port | service token signed as `operator` by `scripts/lib/service_token.py`; `SERVICE_KEY_OPERATOR` from the environment or `.env` |
| `tests/integration/run_tests.py` (seeding) | data-loader on the host port | the same script and key |
| compose healthchecks, Prometheus | `/health`, `/actuator/**`, `/metrics` | none (open paths) |

## Limitations

- **A captured identity token can be replayed for up to 65 seconds** at the backend it names,
  for any method, path and body: the token binds who is calling, not what is asked. There is no
  `jti` and no replay cache.
- **A captured service token can be replayed for up to 65 seconds** at the backend it names, as
  that service and tenant, for any method, path and body.
- **A listed caller may call every route of the callee that needs no user and no platform
  role**, for any tenant: a backend checks who calls, not which operation that caller needs.
  The private key of `data-loader` or `ingestion-service` therefore reaches document-service
  `DELETE /internal/documents/all`, which only admin-service uses. Narrowing each caller to its
  routes is not done (ADR-0004, "Not decided here").
- **The operator key is a credential for data-loader** and sits in `.env`: whoever reads it can
  load datasets into any tenant through data-loader's host port (loopback by default).
- **Private keys sit in `.env` and in their container's environment.** Anyone who can read the
  gateway's can sign any identity for any backend; anyone who can read a service's can call that
  service's callees as it. A secret manager is a deployment decision
  outside this repository.
- **Public keys are distributed by configuration, not discovered.** Rotation restarts every
  backend twice (add the new key, later drop the old one).
- **A backend cannot revoke an identity.** A user whose role was lowered keeps the old role in
  tokens the gateway issues until their access token expires; the identity token only repeats
  what the access token says.
