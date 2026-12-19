# ADR-0004 — Each calling service signs with its own key, and each backend names its callers

- Status: accepted
- Date: 2026-12-16

## Context

ADR-0003 left service-to-service calls on the earlier token:
`HMAC-SHA256(":{tenant}:", INTERNAL_GATEWAY_SECRET)`, one secret held by all six backends. Its
properties were the ones ADR-0003 removed from the gateway's token:

| Property | Consequence |
|---|---|
| The key that verified also signed, and every backend held it | any backend, or any reader of one backend's environment, could act as "a service" for any tenant at every other backend |
| No caller name | a backend could not tell which service was calling, so it could not refuse one |
| No audience | a token sent to one backend was accepted by the other five |
| No expiry | the token for a tenant was a constant until the secret changed |
| Tenant in a header beside the token | the token covered `X-Tenant-Id` only by recomputation; nothing else about the call was signed |

admin-service has no service callers and accepted the token all the same; its tenant routes
(settings, model profiles, user list) were open to anything holding the secret.

The calls that exist:

| Caller | Callee |
|---|---|
| admin-service | document-service, rag-service, analytics-service-py |
| document-service | ingestion-service |
| ingestion-service, data-loader | document-service |
| an operator (`scripts/seed-data.sh`, `tests/integration`) | data-loader, on its host port |

## Decision

1. **The service token is a JWS with the identity token's rules** (`X-Internal-Service-Token`,
   ES256, 60 s, one audience), under its own type `docintel-service+jwt`. Claims: `iss` (the
   calling service), `aud` (the one backend called), `tenant` (optional), `iat`, `exp`. It carries
   no user, role, permission or clearance: a service caller still gets the lowest answer wherever
   a backend decides on one.
2. **One key pair per caller.** Five names sign: `admin-service`, `document-service`,
   `ingestion-service`, `data-loader`, `operator`. A caller's container holds its own private key
   and no other; rag-service and analytics-service-py call nobody and hold none; the operator's
   private key is given to no container.
3. **Trust is a list in the callee's configuration**: `INTERNAL_SERVICE_PUBLIC_KEYS` maps each
   accepted issuer to its public keys. A token is accepted only when one of a listed issuer's keys
   verifies it **and** its `iss` is that same issuer, so holding one service's key does not let its
   holder sign as another. An empty list accepts no service: admin-service's.
4. **The tenant is a claim.** `X-Tenant-Id` on a service call is not read.
5. **The verified caller carries the issuer.** A route written for one service checks it:
   rag-service `DELETE /internal/conversations/tenant` accepts admin-service only.
6. **`INTERNAL_GATEWAY_SECRET` and the HMAC are removed** from code, compose, setup and CI. There
   is no fallback and no period in which both forms are accepted: every caller and callee is in
   this repository and deploys together.
7. **Operator calls are signed by a script without dependencies** (`scripts/lib/service_token.py`:
   Python standard library plus the `openssl` CLI, key passed on an inherited pipe, never on a
   command line), one token per request.

## Alternatives considered

| Alternative | Why not |
|---|---|
| Mutual TLS between backends | authenticates the connection, not the tenant acted for; needs a CA, certificate issuance and rotation in compose, and a second mechanism for the tenant. A service mesh would provide it, which CLAUDE.md §5 excludes unless asked |
| One shared signing key for all services, issuer as a claim | the claim would be self-asserted: every holder could name any issuer |
| An HMAC secret per caller–callee pair | removes the audience and caller problems, but the callee can mint its caller's token, and seven pairs mean seven secrets to place by hand |
| OAuth2 client credentials from Zitadel | a network call and a token cache in every caller, and backend availability tied to the identity provider for calls that involve no user |
| Reuse the identity token type with `iss` = service | one type for two kinds of caller makes a verifier's issuer list decide the caller kind; a separate `typ` makes each token unusable as the other before any key is tried |

## Consequences

- **What a leaked key gives.** A caller's private key lets its holder call that service's callees
  as that service, for any tenant, and nothing else: document-service's key reaches
  ingestion-service; data-loader's and ingestion-service's reach document-service;
  admin-service's reaches document-service, rag-service and analytics-service-py. No service key
  reaches admin-service, and none yields a user or a role.
- **A captured token is good for at most 65 seconds at one backend**, as for the identity token.
- **The operator key is a credential for data-loader's host port** and lives in `.env`. Anyone who
  can read `.env` can load datasets into any tenant. The data-loader port is bound to loopback by
  default (`DATA_PLANE_BIND`).
- **Adding a caller is configuration, not code in the callee**: the callee's list in
  `docker-compose.yml`, and for a service that signs for the first time its key pair
  (`docs/dev/mental-model/recipes.md`). It is pinned by
  `tests/scripts/test_internal_identity_wiring.py`, which fails when a container holds a key the
  call graph does not give it.
- **One Kotlin copy** (amended: this ADR first recorded two, in document-service and
  admin-service). `ServiceToken.kt`, `SignedTokenChecks.kt` and `InternalIdentityVerifier.kt` live
  in `lib/docintel-identity-kotlin`, which both services include; the vectors file holds it and
  the Python implementation to one behaviour.
- **Rotation is per issuer**, with the same two-restart shape as the gateway key
  (`docs/dev/mental-model/gotchas-and-runbook.md`).
- **An existing `.env` gains the key pairs on the next `scripts/setup.sh` run.** Its
  `INTERNAL_GATEWAY_SECRET` line is no longer read and can be deleted.

## Not decided here

- **Where private keys live in production.** `.env` and container environment are the development
  answer; a secret manager or mounted files is a deployment decision.
- **Authorising service calls by operation.** A listed caller may call any route of the callee
  that does not need a user or a platform role. Narrowing each caller to the routes it uses is
  possible with the issuer now known, and is not done.
- **Binding the token to the request** (method, path, body digest), as in ADR-0003.
