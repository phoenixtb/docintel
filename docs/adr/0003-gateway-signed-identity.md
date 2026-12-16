# ADR-0003 — The gateway signs the whole identity, per backend, with a key only it holds

- Status: accepted
- Date: 2026-12-16

## Context

Backends do not validate user JWTs; they act on the identity the gateway forwards. Until this
decision the gateway proved that identity with `HMAC-SHA256("{request id}:{tenant}:{user}")`
under one secret that the gateway and all six backends held
(`docs/contracts/internal-auth.md`, earlier revision). Four properties of that token were
defects, each exploitable by anything that could reach a backend port with one valid token or
with the secret:

| Property | Consequence |
|---|---|
| Role, permissions and clearance travelled as plain headers | one valid token plus `X-User-Role: platform_admin` bypassed row-level security and tenant scope |
| The key that verified also signed | any backend, or any reader of one backend's environment, could mint a gateway token for any user of any tenant |
| No expiry | a token copied from a log or a trace stayed valid until the secret changed |
| No audience | a token sent to one backend was accepted by the other five |

## Decision

1. **The gateway signs a JWS per forwarded request** (`X-Internal-Identity`, ES256) that carries
   everything a backend may decide on: tenant, user, coarse role, permissions, clearance, email,
   name and request id.
2. **Asymmetric key, private half at the gateway only.** Backends hold public keys, which verify
   and cannot sign. Compose passes `INTERNAL_IDENTITY_PRIVATE_KEY` to the gateway container alone
   (`tests/scripts/test_internal_identity_wiring.py`).
3. **One audience per token.** Each gateway route names the backend it forwards to; the token's
   `aud` is that name and a backend accepts only its own, as a single value.
4. **Sixty-second lifetime**, at most five minutes accepted from any key, five seconds of clock
   skew.
5. **Backends take identity from the verified token and from nowhere else.** document-service
   and admin-service wrap the request so identity header names answer from the token; the Python
   services read a `VerifiedCaller`. Identity headers on the request are not read.
6. **A service-to-service caller carries a tenant and nothing else**: no user, role
   `tenant_user`, no permissions, so every backend decision on a role, a permission, a clearance
   or a user gives it the lowest answer. It is not confined beyond that: which operations a role
   may perform on a tenant route is decided by OPA at the gateway, which a service call does not
   pass, so a backend's tenant routes are open to it for the tenant it signed. Its token (the
   HMAC over the tenant) is unchanged in this decision.
7. **The gateway-form HMAC is removed**, not kept as a fallback, and the gateway no longer holds
   the shared secret.
8. **Signer and verifiers are tied by committed test vectors**, since the signer is Kotlin
   (Nimbus JOSE) and four verifiers are Python (PyJWT).

## Alternatives considered

| Alternative | Why not |
|---|---|
| Extend the HMAC to cover role, permissions and expiry | keeps the defect that every verifier can sign; the message format would need length-prefixing or a second ad-hoc encoding |
| Forward the user's access token and validate it in every backend | six JWKS clients and caches, six copies of claim mapping and of the audience rule; a backend outage of the identity provider's JWKS endpoint becomes six outages; the token is valid for an hour and for every backend |
| Mutual TLS between gateway and backends | authenticates the gateway, not the user's identity; the claims would still be plain headers, trusted because of the channel. Certificate issuance and rotation for seven containers is a larger operational change than one key pair |
| A service mesh | CLAUDE.md rules out meshes unless asked; same objection as mutual TLS for the claims |
| EdDSA (Ed25519) instead of ES256 | not available in the JDK 21 + Nimbus combination the gateway already ships without adding Tink or BouncyCastle; ES256 is in both libraries with no extra dependency |
| RS256 | a 2048-bit signature is 256 bytes against 64, about 250 more header bytes per forwarded request, and signing is slower; no benefit here |
| `kid` header and a JWKS endpoint on the gateway | backends would fetch keys from the component they are verifying, over the network they do not trust, and need a cache and a refresh policy. With one or two keys, trying each is cheaper and has no failure mode |
| A `jti` replay cache | needs shared state (Redis) on every request path of every backend; the sixty-second lifetime and the audience bound the replay window instead |

## Consequences

- **A forged or altered role, permission, clearance, tenant or user header has no effect**, at
  any backend, from any caller.
- **A compromised backend can no longer impersonate users.** It can still send the service
  token, which yields no user, no permission and no platform role, but still every tenant
  route of every backend for any tenant it names (contract, "Limitations").
- **New required configuration.** `INTERNAL_IDENTITY_PRIVATE_KEY` (gateway) and
  `INTERNAL_IDENTITY_PUBLIC_KEYS` (backends); `scripts/setup.sh` generates both, and neither the
  gateway nor a backend starts without its key.
- **New dependencies**: `com.nimbusds:nimbus-jose-jwt` in document-service and admin-service
  (the gateway already has it through Spring Security), `pyjwt[crypto]` in `docintel-common`.
  Both replace code that would otherwise parse JWS and convert ECDSA signatures by hand.
- **Cost per request**: one P-256 signature at the gateway, one verification at the backend
  (neither benchmarked here), and roughly 500 bytes of header.
- **Clock dependence.** Gateway and backends must agree on time within five seconds. Containers
  on one host share a clock; a multi-host deployment needs NTP, as TLS already does.
- **Key rotation is a procedure** with two backend restarts
  (`docs/dev/mental-model/gotchas-and-runbook.md`).
- **Behaviour changes for callers**: a service caller on admin-service
  `/internal/users/me/preferences` gets 403 `USER_IDENTITY_MISSING` (it previously acted as
  whatever `X-User-Id` it sent, or got 500 without one), and a service caller that sent
  `X-User-Role` to gain a role no longer gains it. No caller in this repository relied on either.

## Not decided here

- **Per-service keys for service-to-service calls.** The shared-secret service token keeps its
  limits (no expiry, no audience, every backend can mint it). The intended replacement is the
  same token format with `iss` naming the calling service and a key pair per service; it is its
  own change.
- **Where the private key lives in production.** `.env` and container environment are the
  development answer; a secret manager or mounted file is a deployment decision.
- **Binding the token to the request** (method, path, body digest). Not done: the window is
  sixty seconds and the attacker must already be on the backend network.
