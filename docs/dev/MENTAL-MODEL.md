# DocIntel — maintainer mental model

What a developer or agent joining today needs in order to work on the repo without asking. README
is for users. This file is for maintainers. Coverage grows capability by capability: sections cover
what has been documented so far, and §8 lists the gaps.

## 1. Start here

DocIntel is a multi-tenant document Q&A system.
- Documents go in through document-service, either uploaded by users or loaded by data-loader.
  Their bytes land in an S3-compatible object store.
- ingestion-service parses, chunks and embeds them into Qdrant.
- rag-service answers questions with hybrid retrieval and an LLM served by LMForge on the host.
- Kotlin services own the HTTP edge and document records. Python services own ML work.
- Redis Streams connect the pipeline stages. PostgreSQL row-level security isolates tenants.

Reading order: this file §2 → [ADR index](#8-decisions-index) → [contracts](../contracts/) →
the flow in §4 for the capability being changed.

Run and demo (5 minutes once images exist):

```bash
./scripts/setup-lmforge.sh  # once, and after pulls that add .env keys: backfills .env from .env.example (Ollama: ./scripts/setup.sh)
./scripts/start.sh --build  # whole stack; refuses to start if object-store keys are missing
open http://localhost:3001  # log in, upload a PDF on Documents, ask about it in Chat
open http://localhost:19001 # object store WebUI: the file under docintel-<tenant>/docs/<hash>/
```

When something fails: `./scripts/logs.sh debug` (gateway + rag), `docker compose logs <service>`,
`docker compose ps` for health, the bootstrap logs in `logs/bootstrap/`, and §9.

## 2. System map

```mermaid
flowchart LR
  UI[web-ui :3001] -->|REST/SSE| GW[api-gateway :8080]
  GW -->|REST + HMAC| DOC[document-service]
  GW -->|REST/SSE| RAG[rag-service]
  GW -->|REST| DL[data-loader :8002]
  GW -->|REST| ADM[admin-service]
  DL -->|S3| OS[(object-store<br/>VersityGW)]
  DOC -->|S3| OS
  ADM -->|S3 buckets| OS
  ING[ingestion-service :8001] -->|S3 GET| OS
  DL -- files.available --> R[(Redis Streams)]
  R -- files.available --> DOC
  DOC -- documents.ready --> R
  R -- documents.ready --> ING
  ING -- ingestion.complete --> R
  R -- ingestion.complete --> DOC
  ING --> Q[(Qdrant)]
  RAG --> Q
  DOC --> PG[(PostgreSQL)]
  ADM --> PG
  ING -->|embed| LMF[LMForge on host]
  RAG -->|LLM| LMF
  LF[Langfuse] -->|S3| OS
```

Rule of thumb: **REST for questions and commands that need an answer now; streams for facts that
later stages react to.** Every hop into an object (upload, ingest, delete) carries the
`{bucket, objectPath}` pair defined in [contracts/object-storage.md](../contracts/object-storage.md).

| Folder | Holds |
|---|---|
| `services/` | one directory per deployable: Kotlin (`api-gateway`, `document-service`, `admin-service`), Python (`rag-service`, `ingestion-service`, `data-loader`, `analytics-service-py`), `web-ui` (SvelteKit) |
| `lib/docintel-common/` | shared Python mechanisms: messaging, errors, tracing, internal auth, object store |
| `config/` | Postgres init, Zitadel blueprints, OPA policies, Prometheus/Grafana |
| `scripts/` | setup/start/stop/cleanup/backup; `scripts/lib/` holds the sourced helpers |
| `terraform/` | OpenTofu stacks run by `start.sh`: `infra` (Qdrant collections), `identity` (Zitadel) |
| `tests/` | cross-service contract, e2e, integration and script (bats) tests |
| `docs/` | ADRs, contracts, versions, this file |

## 3. Cross-cutting mechanisms

### Object storage

The idea to own: **the S3 API is the contract; the server is configuration**
([ADR-0001](../adr/0001-object-storage-versitygw.md)).
- Locally the `object-store` compose service runs VersityGW. It stores each object as a plain file
  under `/data/<bucket>/<key>`, with `Content-Type`/`ETag` in xattrs.
- Pointing `OBJECT_STORE_ENDPOINT` at AWS S3, R2 or Ceph RGW replaces it; nothing else changes.

| File | Role |
|---|---|
| `services/document-service/.../config/ObjectStoreProperties.kt` | validated `object-store.*` settings; startup fails on a blank key or a non-http endpoint |
| `services/document-service/.../config/ObjectStoreConfig.kt` | `S3Client`: endpoint override, path style, Apache HTTP client timeouts, SDK `STANDARD` retries |
| `services/document-service/.../service/StorageService.kt` | bucket naming, content-addressable keys, ensure-bucket, upload, prefix delete in 1000-key batches |
| `services/admin-service/.../service/ProvisioningService.kt` | best-effort tenant bucket create/delete with error-code mapping |
| `lib/docintel-common/docintel_common/object_store.py` | Python adapter: `ObjectStoreConfig.from_env`, `ObjectStore`, `ObjectNotFoundError` / `ObjectStoreError` |
| `services/data-loader/src/storage.py` | hash, key and upload for sample datasets |
| `services/ingestion-service/src/adapters/object_store_adapter.py` | download one object to a temp file; cleans up on failure |
| `docker-compose.yml` (`object-store`, `object-store-init`) | server, healthcheck, Langfuse bucket bootstrap |
| `scripts/check-image-pins.sh` | keeps each image tag (VersityGW, Qdrant) identical in compose and the tests that start their own container |

Errors are typed at the edge:
- Python callers see `ObjectNotFoundError` (missing bucket or key: terminal) or `ObjectStoreError`
  (retryable from the caller's point of view).
- Kotlin callers see the SDK's `NoSuchKeyException`, `NoSuchBucketException` and `S3Exception`.

Timeouts: connect 5 s, socket/read 60 s; a Kotlin call is capped at 5 min including retries in document-service (uploads) and 30 s in admin-service.

### Messaging

Redis Streams with consumer groups. Topic names live in `docintel_common.messaging` and Kotlin
`StreamTopics`. A consumer acks only on terminal outcomes; unacked entries are reclaimed
(`XAUTOCLAIM`) and retried up to a delivery limit. Payload contracts:
[contracts/events.md](../contracts/events.md).

### Config and secrets

Settings come from the environment. `.env.example` holds labelled dev defaults, and `setup.sh` /
`setup-lmforge.sh` backfill any key missing from `.env` (`setup_common_env` in
`scripts/lib/setup-common.sh`). Object-store credentials have no in-code defaults: services and
`start.sh` refuse to start without them.

Zitadel values are not in `.env`: `start.sh` Phase 6 writes them from the identity stack's outputs
into one file per secret holder, because a container that loads a file gets every secret in it.

| File (`config/zitadel/`) | Holds | Loaded by (`env_file`) |
|---|---|---|
| `generated.env` | `ZITADEL_CLIENT_ID`, `ZITADEL_PROJECT_ID`, e2e settings; no secret | api-gateway, web-ui, admin-service; read by `tests/integration/run_tests.py` |
| `actions.env` | `ZITADEL_SERVICE_ACCOUNT_PAT` of `docintel-admin-sa` (`IAM_OWNER_VIEWER`), `ZITADEL_ACTIONS_SIGNING_KEY`, `ZITADEL_PROJECT_ID` | docintel-actions |
| `admin-service.env` | `ZITADEL_SERVICE_ACCOUNT_PAT` of `docintel-admin-writer` (`IAM_ORG_MANAGER`) | admin-service |

- All three are gitignored and written by `write_private_file` (`scripts/lib/zitadel_env.sh`):
  a temp file, mode 600, then `mv`, the temp file removed if either step fails. Mode 600 keeps
  other local users (root excepted) from reading a file on disk. It does not protect the values
  once loaded: they are environment variables of the container, readable by anyone who can
  `docker inspect` or `docker exec` it. `config/zitadel/actions-signing-key` is written the same
  way. Both PATs keep the variable name the services already read; no container loads both files.
- The PATs also sit in the identity stack's OpenTofu state, and Zitadel writes its IAM_OWNER
  token to `config/zitadel/bootstrap/admin.pat`. OpenTofu creates state with the process umask and
  keeps the mode of an existing file, so every tofu call in `start_helpers.sh` goes through
  `_tofu` (umask 077), and Phase 4 runs `restrict_secret_files`: every stack's
  `terraform.tfstate*` and `admin.pat` to mode 600. chmod works only for the file's owner; on a
  Linux host `admin.pat` belongs to the uid zitadel-api wrote it as, and a file start.sh's user
  does not own is reported and left as is. `login-client.pat` stays 644: zitadel-login reads it
  through the bind mount as its own uid, which on Linux differs from the writer's.
- `validate_identity_outputs` (`scripts/lib/start_helpers.sh`) stops Phase 6 before writing when
  a value is missing or holds a character Zitadel does not emit for it (ids numeric or
  `id@project`, PATs base64url, signing key alphanumeric). Compose interpolates `$VAR` and strips
  quotes and comments in `env_file` values, so any other character would reach the container
  altered. The value itself is never printed.
- Compose refuses to load a project whose `env_file` is missing, so every shell script that runs
  compose (`start`, `stop`, `logs`, `build`, `cleanup`, `backup`, and `setup-common.sh`) calls
  `ensure_zitadel_env_files` first. It stubs missing files and strips the PAT and signing key
  from a `generated.env` written before the split. `scripts/generate-openapi.py` and
  `tests/integration/run_tests.py` only `exec` into a stack that `start.sh` has brought up, so
  the files exist. `cleanup.sh` resets all three to stubs after a data wipe
  (`reset_zitadel_env_files`).
- A container's environment is fixed at creation. `docker compose restart` keeps the old values;
  `up -d` recreates a service whose env-file contents changed, because they are part of the
  config hash it compares. Phase 6 therefore recreates docintel-actions with `up -d --no-deps`,
  and Phase 7's `up -d` recreates the rest.
- `tests/scripts/test_compose_env_files.py` pins which service loads which file.

### Tenancy and internal auth

The idea to own: **identity is decided once, at the gateway, from the validated JWT; a backend
trusts identity headers only on a request that carries a valid internal token.**

Gateway filter chain for a routed request (order values in brackets):
1. `RequestCorrelationFilter` [WebFilter, `HIGHEST_PRECEDENCE`, ahead of the security chain's
   -100] keeps a client `X-Request-Id` only if it is 1–64 characters of `[A-Za-z0-9._-]`, else
   sets a UUID: the id is signed (step 4), and a `:` in it would shift the signed fields. It runs
   first so that every error, a 401 from security included, carries the same id: it is stored in
   the exchange attribute `REQUEST_ID_ATTRIBUTE`, which `writeErrorEnvelope` reads, and set as the
   response header at commit.
2. Spring Security verifies the bearer JWT: signature against the IdP's JWKS
   (`ZITADEL_JWK_SET_URI`, the in-network address), `exp` (required)/`nbf`, `iss` equal to
   `ZITADEL_ISSUER_URI` (the public URL, `http://localhost:9095` in compose) and
   `ZITADEL_PROJECT_ID` among the `aud` values. None or invalid → 401 `UNAUTHORIZED`; JWKS
   unreachable for a key not yet cached → 503 `SERVICE_UNAVAILABLE`, since the token was never
   checked. A blank issuer, audience or key-set URI stops the gateway at startup
   (`JwtProperties`): a blank value would switch its check off. A verified token is cached by hash
   and served from the cache only while its `exp` is after the injected `Clock`. There is one
   security chain for every profile.
3. `TenantFilter` [-100] removes every inbound header named `X-User-*`, `X-Tenant-*`, `X-Org-*`
   or `X-Internal-*` (any case), then sets `X-Tenant-Id`, `X-User-Id/-Email/-Name`,
   `X-User-Role`, `X-User-Roles` and `X-User-Clearance` from the claims. Prefix stripping, not a
   list, because backends read headers the gateway never sets (`X-User-Department`, `X-Org-Id`);
   a named list would let a client supply them. `X-User-Role` is the action's `role` claim when it is
   `platform_admin`, `tenant_admin` or `tenant_user`, else `tenant_user` (`CoarseRole`). A JWT
   without a non-blank `tenant_id` gets 403 `TENANT_CLAIM_MISSING`: a fallback tenant would pool
   every such caller into one tenant's data.
4. `InternalAuthFilter` [-99] adds `X-Internal-Service-Token` = HMAC-SHA256 of
   `{requestId}:{tenantId}:{userId}` keyed with `INTERNAL_GATEWAY_SECRET`; without the secret
   every request gets 503 (fail-secure).
5. `OpaAuthorizationFilter` [-98] asks OPA whether the caller's permissions (`X-User-Roles`)
   open the method and path, and whether a tenant path (`/api/v1/tenants/{tenant}/...`,
   `/api/v1/admin/cache/clear/{tenant}`) names the caller's own tenant. Decisions are cached
   60 s by method, path with id segments replaced by `*` (the tenant segment kept verbatim),
   permissions and tenant. A denial or an OPA outage → 403 `FORBIDDEN`. OPA reads the raw path;
   it can, because Spring Security's firewall has already answered 400 to `//`, `/./`, `/../`,
   `;` and encoded `/` or `.`.
6. `QuotaEnforcementFilter` [-97] checks Redis quotas on uploads and queries → 429.
7. Route filters (rate limiter), then `UpstreamCallFilter` [10001] and the proxied call
   ([Gateway edge](#gateway-edge-timeouts-breakers-actuator)).

Service-to-service calls sign the tenant alone: HMAC of `:{tenantId}:`. Every backend accepts
either form (`verify_request_token` in Python, the same pair of checks in the Kotlin
`InternalAuthFilter`); anything else is 403 `FORBIDDEN`. Only health, metrics and API docs are
open, plus rag-service's `/` and `/models`. That closes the network, not just the gateway: a
container on the compose network can no longer act as a tenant by naming a user in a header.
Every verifier refuses a `:` in the request id, tenant id or user id, because the fields are
joined by an unescaped `:`; Zitadel user ids are numeric, and a tenant id with `:` fails closed.
The token signs neither the role nor the other headers and never expires; header set, forms, open
paths and limitations are in [contracts/internal-auth.md](../contracts/internal-auth.md).

`X-User-Role` decides how far a request reaches:

| `X-User-Role` | Postgres (RLS via `TenantContextFilter` → `app.user_role`) | analytics `/analytics/*` reads |
|---|---|---|
| `platform_admin` | every policy lets it through: all tenants' rows | global aggregates |
| anything else, or absent (service calls) | the `X-Tenant-Id` tenant only | the `X-Tenant-Id` tenant; none → 403 |

Because the gateway forwards the `role` claim, platform admins see global admin-service stats, the
full tenant list and global analytics, not only their own tenant's. `default` is an ordinary tenant
id everywhere. data-loader and analytics take the
tenant of a write only from the verified `X-Tenant-Id`; a body `tenant_id` is ignored.

Per-tenant isolation behind the gateway:
- PostgreSQL row-level security, with session variables set by `TenantAwareDataSource`;
- per-tenant Qdrant collections (`documents_{tenant}`);
- per-tenant buckets.

Admin authorisation answers two separate questions
([contracts/admin-authorisation.md](../contracts/admin-authorisation.md)):
- **Which tenant may a request name?** Its own, unless the caller is a platform admin
  (`admin:rw`). OPA checks the path (`tenant_scope_satisfied`). admin-service checks again in
  `TenantScopeInterceptor` for every handler with a `{tenantId}` path variable → 403
  `TENANT_SCOPE_VIOLATION`. The three tenant routes that go to rag-service
  (`settings/invalidate-cache`, `model-profiles-cache`, `model-profiles/resolve`) have the OPA
  check only.
- **Which role may a caller grant?** OPA sees neither the body nor the target user, so
  admin-service decides with `RoleAssignmentPolicy`: platform admins any role in any tenant,
  tenant admins `tenant_admin`/`tenant_user` in their own tenant and never on a user who is
  currently a platform admin, tenant users nothing → 403 `ROLE_ASSIGNMENT_FORBIDDEN`. The rules
  that need no lookup run first; then `ZitadelService.findRoleGrantTarget` reads the tenant's
  organisation, checks the user belongs to it (else 404 `TENANT_USER_NOT_FOUND`) and reads the
  current grant; the full rule runs; only then `writeRoleGrant`. Any failed Zitadel call → 502
  `IDENTITY_PROVIDER_ERROR`.
- **What does a deactivated grant mean?** A revoke: an operator deactivates a user grant in
  Zitadel to take a user's access away. The webhook payload carries active grants only, and the
  Management API search returns every state, so the claims action counts a searched grant only
  when its `state` is `USER_GRANT_STATE_ACTIVE`. `writeRoleGrant` refuses a grant that is not
  active with 409 `ROLE_GRANT_INACTIVE` instead of rewriting it (200 with no access) or
  reactivating it (undoing the revoke). The user list shows `role` `""` for a user without an
  active DocIntel grant naming a known role: their token carries `tenant_user` with no
  permissions, so `tenant_user` would overstate their access.

admin-service reaches Zitadel as `docintel-admin-writer`, an instance member with
`IAM_ORG_MANAGER`: the narrowest built-in role with `org.write`, which Zitadel checks to create and
to deactivate an organisation. Tenant orgs are created at runtime, so no org-level membership could
cover them. The role reaches much further than admin-service's calls: instance-wide it also holds
`user.write`, `user.credential.write`, `user.delete`, `user.grant.write`, `org.member.write`,
`org.delete`, `org.idp.write`, `policy.write`, `project.write`, `project.app.write` and
`session.read/delete`. Whoever reads `admin-service.env` or admin-service's environment can
therefore take over any user or org of the instance. A narrower custom role is an open decision
(§8). The claims webhook keeps the read-only `docintel-admin-sa`, which holds no DocIntel role.

**Which org belongs to a tenant.** Zitadel keeps org names unique per instance, ignoring case, so a
tenant's name finds at most one org. A name match alone does not make that org the tenant's: anyone
able to create an org named after a future tenant would get it granted the DocIntel project.
admin-service therefore reserves a random org id per tenant in `admin.tenant_zitadel_orgs` (V7),
committed on its own before any remote call, and creates the org with that id
(`organizationId` of v2 AddOrganization). An existing org is used only when its id is the reserved
one: no one else can know that id before admin-service creates the org. Org metadata would not do,
because an org owner can write it. Public org registration and user self-registration are off
(`zitadel_instance_restrictions`, `zitadel_default_login_policy` in
`terraform/modules/zitadel/project/main.tf`). Tenants that exist already (`default`, `alpha`,
`beta`, `e2e`) have a row, so creating them again is refused before Zitadel is called; their orgs
come from Terraform and are found by name for role changes, user lists and deletion.

Tenant create, tenant delete and the user list hold to the role-change rule, never success on a
Zitadel failure:

| Request | Steps (`TenantManagementService`, `ZitadelService`) | Refused with | A Zitadel failure leaves |
|---|---|---|---|
| create tenant | row exists? → reserve org id (none for a retired id) → `ensureTenantOrganisation`: find the org by name or create it with the reserved id; grant it the project unless it holds the grant → one transaction: tenant row + model profiles → Qdrant, bucket (best-effort) | 409 `TENANT_ALREADY_EXISTS` (row exists), 409 `TENANT_ID_RETIRED` (a deleted tenant's id), both before any remote call; 409 `TENANT_ORG_CONFLICT` (an org of that name with another id, or deactivated; never granted) | 502; no tenant row; an org created before a failed grant stays and a retry, reusing the reserved id, finds it and adds only the grant |
| delete tenant | `default`? row exists? → `deactivateTenantOrganisation` (skipped if no org or already inactive) → data deletion → one transaction: row deleted, id retired | 409 `TENANT_PROTECTED` (`default`); 404 `TENANT_NOT_FOUND`; 409 `TENANT_ORG_PROTECTED` (the org owns the DocIntel project, read as the project's `resourceOwner`, or holds no grant of it) | 502; nothing deleted |
| list users | org lookup, user search paged 100 at a time until a page holds fewer (`totalResult` is not read), one grant search per user | — | 502; never `[]` or a guessed role |

**Tenant ids are never reused.** Tokens issued before a deletion stay valid for up to 15 minutes
and can write rows under the dead tenant id after its data is deleted. A new tenant given that id
would see them, so deletion keeps the reservation as a tombstone (`deleted_at`, V8), set in the
transaction that deletes the tenant row, and creation refuses a retired id with 409
`TENANT_ID_RETIRED` before any remote call. A tenant without a reservation (created before V7)
gets a tombstone with a placeholder org id. The runtime role can set `deleted_at` but cannot
delete a row or change `zitadel_org_id`. Reusing an id is the manual procedure in §9.

No database transaction spans a remote call in `createTenant`. A concurrent creation of the same
tenant reads the same reserved id; Zitadel answers the second AddOrganization with 409, the org
found afterwards has the reserved id and is followed; the second request then ends in 409
`TENANT_ALREADY_EXISTS`, or in 502 if its project grant collides with the first one's.
Deactivating an org stops new sign-ins; an access token already issued stays valid until it
expires (15 minutes), because the gateway validates JWTs locally and never asks Zitadel.

Which endpoints a role may call at all is decided by OPA only. admin-service does not repeat that
check: a tenant user's request for their own tenant passes its guard, except role assignment, and
platform-only handlers (`POST /tenants`, `PUT,DELETE /tenants/{id}`, platform settings,
`/admin/model-profiles/{id}`, the all-tenants cache clear) rely on OPA's `admin:rw` alone. The
per-route list is in the contract.

Qdrant (no API key) and data-loader publish their host ports on `DATA_PLANE_BIND`, loopback by
default (`docker-compose.yml`, `docker-compose.override.yml`).

| File | Role |
|---|---|
| `services/api-gateway/.../config/SecurityConfig.kt` | the one security chain: JWT everywhere on 8080 but `/health` and `/openapi.json`; actuator only on the management port; 401/403 envelopes, 503 when the JWKS is unreachable; CORS |
| `services/api-gateway/.../config/JwtDecoderConfig.kt` | the one `ReactiveJwtDecoder`: Nimbus with `exp`-required, timestamp, issuer and audience validators; JWKS fetch failure → `KeySetUnavailableException` |
| `services/api-gateway/.../config/JwtProperties.kt` | `docintel.security.jwt.{issuer,audience,jwk-set-uri}`; blank → startup failure |
| `services/api-gateway/.../config/CachingReactiveJwtDecoder.kt` | Caffeine cache of verified tokens keyed by hash; never serves one past `exp` |
| `services/api-gateway/.../filter/RequestCorrelationFilter.kt` | `X-Request-Id` shape check or a fresh UUID; the one id for forwarding, signing, response header and envelopes |
| `services/api-gateway/.../filter/TenantFilter.kt` | header stripping by prefix; claims → identity headers; `TENANT_CLAIM_MISSING` |
| `services/api-gateway/.../filter/CoarseRole.kt` | `role` claim → the three values forwarded as `X-User-Role` |
| `services/api-gateway/.../filter/InternalAuthFilter.kt` | gateway-style token |
| `services/api-gateway/.../error/ErrorEnvelope.kt` | `{"error":{"code","message","request_id"}}` for every gateway-emitted error |
| `services/{document,admin}-service/.../filter/InternalAuthFilter.kt` | token required on every non-actuator, non-docs path |
| `services/{document,admin}-service/.../tenant/TenantContextFilter.kt` | `X-Tenant-Id`, `X-User-Role`, `X-User-Id` → RLS session variables |
| `services/data-loader/src/api/main.py`, `services/analytics-service-py/src/main.py`, `services/ingestion-service/src/api/main.py`, `services/rag-service/src/api/dependencies.py` | `require_internal_token`, a thin dependency over `verify_request_token` |
| `services/analytics-service-py/src/main.py` `_resolve_tenant` | tenant scope of aggregate reads |
| `services/api-gateway/.../filter/OpaAuthorizationFilter.kt` | OPA call behind a circuit breaker; decision cache and its key |
| `config/opa/policies/docintel.rego` | route → permission rules, internal-only backstop, `tenant_scope_satisfied` |
| `config/opa/tests/*.rego` | `opa test` suites; CI job `opa-policies` runs them with the compose OPA image |
| `services/admin-service/.../domain/TenantScopePolicy.kt`, `RoleAssignmentPolicy.kt` | the two admin rules as plain Kotlin, typed results |
| `services/admin-service/.../tenant/TenantScopeInterceptor.kt` | applies `TenantScopePolicy` to any handler with a `{tenantId}` path variable |
| `services/admin-service/.../service/ZitadelService.kt` | tenant org provisioning (reserved id only) and deactivation (tenant orgs only), paged user list, grant lookups and writes; every call fails loudly (`remote`) |
| `services/admin-service/.../service/TenantManagementService.kt` | tenant create/delete order; no transaction across a remote call; `default` never deleted |
| `services/admin-service/.../repository/TenantOrganisationRepository.kt`, `db/migration/V7__tenant_zitadel_orgs.sql`, `V8__retire_deleted_tenant_ids.sql` | the org id reserved per tenant, committed before the Zitadel call; the tombstone that retires a deleted tenant's id |
| `terraform/modules/zitadel/users/main.tf` | the two machine accounts, their PATs and instance roles |
| `terraform/modules/zitadel/project/main.tf` | the DocIntel project (`project_role_check`), its grants to the seeded tenant orgs, instance restrictions and default login policy (no public sign-up) |
| `scripts/lib/zitadel_env.sh` | writes, stubs and resets the per-container Zitadel env files |
| `services/admin-service/.../error/GlobalExceptionHandler.kt` | maps the typed denials and failures to 403/400/404/502 codes |
| `lib/docintel-common/docintel_common/internal_auth.py` | Python token compute; one-form and either-form verify; the `:` rule |
| `config/zitadel/actions-v2/main.py` | Zitadel action that puts `tenant_id`, `role`, `roles`, `clearance` into every token from the user's active grants on the DocIntel project only (`ZITADEL_PROJECT_ID`; none configured → no permissions); `GROUP_ROLES` maps roles to permissions |

### Gateway edge: timeouts, breakers, actuator

The idea to own: **a slow or dead backend costs the caller a bounded wait and a stable error
code, never a hang, and a backend that keeps failing is not called at all until it recovers.**

A proxied call, after the filters above:
1. `UpstreamCallFilter` [10001] wraps what follows it, the routing filters and nothing else. It
   takes the breaker named after the route URI's `host:port` (`document-service:8081`, …): all
   routes to one backend share it, and it cannot collide with the `opa` breaker. Open →
   `CallNotPermittedException`, nothing is sent. SSE routes (metadata `response-timeout: -1`)
   skip the breaker.
2. `NettyRoutingFilter` connects (2 s) and waits for the response headers (60 s by default;
   400 s for `POST /api/v1/query`, 300 s for uploads, delete-all and tenant creation/deletion;
   no bound for SSE). The wait starts with the request, so it includes the upload body; once
   the headers arrive, neither the timeout nor the breaker limits the body.
3. `UpstreamCallFilter` classifies an error of that call (`UpstreamFailure`) and rethrows it as
   `UpstreamCallException`, on SSE routes too. A connection failure counts against the breaker
   for every method; a response timeout only for GET, HEAD, DELETE and OPTIONS, because for a
   request with a body it also measures the client's upload. A backend's own 4xx/5xx never
   counts. Nothing is retried.
4. `UpstreamErrorHandler` (a `WebExceptionHandler` ahead of Boot's) answers only an
   `UpstreamCallException`: 504 `UPSTREAM_TIMEOUT`, or 503 `UPSTREAM_UNAVAILABLE` for a refused or
   unresolvable backend or an open breaker. A failure raised before routing (Redis in the quota
   filter, OPA) never passes through `UpstreamCallFilter`, so it keeps Boot's 500 even when it is
   a refused connection; so does a connection reset mid-call.

Accepted trade-off: the breaker is per backend, not per tenant. One tenant's bodiless requests
that stall a backend open its breaker for every tenant for 15 s; slow uploads cannot.

Codes, values and the responses outside the envelope:
[contracts/gateway-errors.md](../contracts/gateway-errors.md).

Actuator is on the management port 9080, which compose does not publish: Prometheus scrapes
`api-gateway:9080/actuator/prometheus`, the image healthcheck polls `localhost:9080/actuator/health`.
The public health check is `GET /health` on 8080 (OPA and Redis status, no token); `start.sh`,
`test.sh`, the integration harness and `integration-tests.yml` poll it.

| File | Role |
|---|---|
| `services/api-gateway/src/main/resources/application.yml` | the one route table (every profile), timeouts, `resilience4j.circuitbreaker.configs.upstream`, management port |
| `services/api-gateway/.../filter/UpstreamCallFilter.kt` | marks errors of the proxied call; per-backend breaker around it (SSE routes excluded); breaker name |
| `services/api-gateway/.../error/UpstreamFailure.kt` | which error is a timeout, an unreachable backend, a lost connection or an open breaker; which counts against the breaker, by method; `UpstreamCallException` |
| `services/api-gateway/.../error/UpstreamErrorHandler.kt` | 504/503 envelopes for `UpstreamCallException` only |
| `services/api-gateway/Dockerfile`, `config/prometheus/prometheus.yml` | healthcheck and scrape on 9080 |

## 4. Flows

### Document upload and ingestion

Trigger: `POST /internal/documents` (multipart, via the gateway), or data-loader publishing
`files.available`.

```mermaid
sequenceDiagram
  participant GW as api-gateway
  participant DOC as document-service
  participant OS as object-store
  participant R as Redis Streams
  participant ING as ingestion-service
  GW->>DOC: POST /internal/documents
  DOC->>OS: HEAD/CREATE docintel-{tenant}; PUT docs/{hash}/original.ext
  DOC->>DOC: insert document PENDING
  DOC->>R: documents.ready {bucket, objectPath}
  R->>ING: documents.ready
  ING->>OS: GET object → temp file
  ING->>ING: parse, chunk, embed, write Qdrant
  ING->>DOC: persist chunks (REST)
  ING->>R: ingestion.complete
  R->>DOC: ingestion.complete → COMPLETED / FAILED
```

1. document-service hashes tenant id + bytes. A known hash returns the existing document
   (dedup); FAILED or DELETING ones are re-processed.
2. `StorageService.storeFile` ensures the tenant bucket and PUTs at the content-addressable key.
3. The document row is saved PENDING. `processDocument` publishes `documents.ready`.
4. The data-loader path is the same from step 3:
   - data-loader uploads with `docintel_common.object_store`, then publishes `files.available`;
   - `FilesAvailableConsumer` registers the document and publishes `documents.ready`.
5. ingestion-service downloads through `ObjectStoreAdapter`, runs the pipeline, persists chunks
   and publishes `ingestion.complete`.

| When things go wrong | Effect |
|---|---|
| object store down during upload | upload request fails (5xx); nothing registered |
| object missing at ingest | `FAILED` + ack, no retry (`ObjectNotFoundError`) |
| other object-store / pipeline error at ingest | `FAILED`, not acked → redelivered up to the limit |
| `files.available` without `objectPath` | logged, acked, skipped |

Demo: upload in the UI, then find the object in the WebUI at `http://localhost:19001`.

### Document deletion

Trigger: `DELETE /internal/documents/{id}`, which returns 202.

1. `markForDeletion` sets the document to `DELETING` and inserts a `deletion_tasks` row (outbox) in
   one transaction.
2. `DeletionTaskWorker` polls every 30 s:
   - deletes the Qdrant vectors (`qdrant_done`);
   - calls `StorageService.deleteDocumentFiles`, which lists `docs/{hash}/` and runs batched
     `DeleteObjects` (`object_store_done`);
   - when both flags are set, deletes the chunk and document rows.
3. A failed step retries with exponential backoff (2^attempts min, capped at 60). After 10
   attempts the task is `DEAD`.
4. A missing tenant bucket counts as deleted. A per-key failure throws `ObjectDeletionException`
   and is retried.

### Tenant bucket lifecycle

- Tenant creation calls `ProvisioningService.createTenantBucket`.
  - It is best-effort: document-service creates the bucket lazily anyway.
- Tenant deletion calls `deleteTenantBucket` after queueing document deletion.
  - S3 refuses to delete a non-empty bucket. That is logged as `BucketNotEmpty`, and the bucket
    stays for an operator (see §8).

## 5. Data and contracts

- [contracts/object-storage.md](../contracts/object-storage.md): buckets, keys, hash, client
  settings, relied-on S3 semantics.
- [contracts/reranker.md](../contracts/reranker.md): what rag-service needs from LMForge
  `/v1/rerank`, the error codes, degraded behaviour and calibration.
- [contracts/events.md](../contracts/events.md): `files.available`, `documents.ready`,
  `ingestion.complete`.
- [contracts/admin-authorisation.md](../contracts/admin-authorisation.md): tenant scope,
  which check guards which admin route, role-assignment table, admin authorisation error codes.
- [contracts/internal-auth.md](../contracts/internal-auth.md): identity headers, the internal
  token's two forms, open paths, rejection, limitations.
- [contracts/gateway-errors.md](../contracts/gateway-errors.md): every code the gateway's error
  envelope carries, timeouts and breakers, responses outside the envelope.
- REST: `docs/api/openapi.json` (generated by `scripts/generate-openapi.py`).
- document-service schema: Flyway `services/document-service/src/main/resources/db/migration/`.
  - `deletion_tasks.object_store_done` comes from V6.
- admin-service schema: `config/postgres/init.sql` up to V6, Flyway
  `services/admin-service/src/main/resources/db/migration/` from V7.
  - `AdminSchemaMigration` runs on every start in every profile, as the DDL user, before the
    runtime data source exists; `spring.flyway.enabled=false` only keeps Boot's own Flyway off.
  - init.sql's admin schema is frozen at V6. A schema with tables and no history is baselined
    at 6 (fresh volumes and every volume created before this rule); later starts continue from
    `admin.flyway_schema_history`.
  - V1–V6 never run. They predate the per-service schemas: replayed, V1 creates
    `admin.documents/chunks/conversations/messages` and they lack `admin.users`,
    `model_profiles.kind` and the per-role grants and policies init.sql has. An admin schema
    with neither history nor `admin.tenants` therefore stops startup instead of migrating.
  - `config/postgres/migrations/*.sql` are hand-run catch-ups that bring volumes created before
    init.sql absorbed them up to the V6 baseline. They take no new files.
  - `admin.tenant_zitadel_orgs` (V7): one reserved Zitadel org id per tenant, unique; no foreign
    key to `admin.tenants`, because it is written before the tenant row exists. V7 revokes the
    privileges init.sql's default privileges hand out and grants `docintel_admin` SELECT, INSERT,
    DELETE. V8 adds `deleted_at` (a retired tenant id), revokes DELETE and grants UPDATE on
    `deleted_at` only, so the runtime role can retire an id but never free it or change an org id.
  - Both services keep Flyway history in their own schema (`admin.`/`documents.flyway_schema_history`);
    Flyway's PostgreSQL advisory lock is keyed on that table name, so the two runs never wait on
    each other and replicas of one service serialise.

## 6. Recipes

**Add an object-store operation (Kotlin):**
1. Add a method to `StorageService` (or `ProvisioningService`) using the injected `S3Client`.
2. Map the specific SDK exceptions it can raise; never `catch (Exception)`.
3. Add a test in `StorageServiceTest` (real VersityGW through `BaseIntegrationTest`).

**Add an object-store operation (Python):**
1. Add a method to `ObjectStore` in `docintel_common/object_store.py` that translates
   `ClientError` codes through `_translate`.
2. Add a Stubber test in `tests/test_object_store.py` and a container test in
   `tests/test_object_store_integration.py`.

**Add a bucket a third-party service needs:** append its name to the `for bucket in …` list in
`object-store-init` (`docker-compose.yml`).

**Run against managed S3:**
- Set `OBJECT_STORE_ENDPOINT`, `OBJECT_STORE_REGION` and the keys in `.env`.
- Set `OBJECT_STORE_FORCE_PATH_STYLE=false` only if the provider rejects path style.
- The `object-store` service can then be removed from the deployment's compose chain.

**Add or upgrade a Python dependency:**
1. Edit `pyproject.toml` in the service, or use `uv lock --upgrade-package <name>`.
2. Run `uv lock` there and commit `uv.lock`.
3. Rebuild the image.

A stale lock fails the image build (`uv export --locked`) and the CI job `python-locks`.

**Add an interactive menu to a script:** source `scripts/lib/menu.sh` and call
`menu_select <var> <title> KEYS LABELS [preselect] [--cancel]` or
`menu_multiselect <array> <title> KEYS LABELS`. Do not hand-roll key loops. Add a pty case to
`tests/scripts/test_menus.py`.

**Write an integration test that needs S3:** start `versity/versitygw:<pinned tag>` with
`--port :7070 --health /health --quiet posix /tmp`, then wait for HTTP 200 on `/health`:
- Kotlin: `BaseIntegrationTest`;
- Python: `lib/docintel-common/tests/test_object_store_integration.py`.

Use the tag from compose; CI fails otherwise.

**Write a rag-service test that needs Qdrant:** take the `qdrant_settings` fixture
(`services/rag-service/tests/conftest.py`). It points `Settings` at a session-wide Testcontainers
Qdrant and clears the per-tenant retriever cache. Size vectors with
`qdrant_settings.qdrant_embedding_dim`. Example: `TestSecureRetriever` in `tests/test_components.py`.

**Write an api-gateway integration test:** annotate `@SpringBootTest(RANDOM_PORT)`,
`@ActiveProfiles("test")`, and call `GatewayTestInfra.registerProperties` from a
`@DynamicPropertySource`. Then:
- sign tokens with `GatewayTestInfra.token(tenantId = …)`; its defaults carry the test profile's
  issuer and audience, and `issuer`, `audience`, `issuedAt`, `lifetime` override them (`null`
  leaves the claim out);
- stub the backend path on `GatewayTestInfra.wireMock`, which also serves the JWKS and OPA;
  analytics routes point at a closed port (`closedPort`); `publishKeys`, `failKeySet` and
  `rotatedKey` simulate key rotation and an IdP outage;
- check an error envelope with `assertEnvelopeRequestIdMatchesHeader(response, code)`;
- call `resetStubs()` in `@BeforeEach`, and `resetCircuitBreakers(registry)` if the test makes
  backends fail;
- to move time, `@Import(MutableClock.Config::class)` and inject `MutableClock`;
- reach the management port over real HTTP (`WebTestClient.bindToServer()` with
  `@LocalManagementPort`), never through `@AutoConfigureWebTestClient`.

The routes are the real ones from `application.yml`; the test profile shortens the response
timeout to 2 s and opens a breaker after 3 failures; every WireMock-backed route shares one
breaker (`localhost:<port>`). A test that needs a dependency down overrides its property after
`registerProperties` (`UpstreamFailureAttributionTest`). Examples: `GatewayIntegrationTest`,
`UpstreamResilienceTest`, `JwtValidationTest`.

**Add a gateway route:** add it to the one table in `application.yml`, before any glob route that
would also match it. A synchronous call that can outlast 60 s (large upload, LLM generation,
tenant provisioning) gets metadata `response-timeout: <ms>`; to give one method of a catch-all a
longer timeout, add a route ahead of it with the same URI and rewrite (`admin-tenants-lifecycle`).
An SSE stream gets `response-timeout: -1` (no bound on the wait for its headers), which also
keeps it out of the circuit breaker. Add the path's rule to `docintel.rego`.

**Add a tenant-scoped admin endpoint:**
1. Name the path variable `tenantId` in `AdminController`; `TenantScopeInterceptor` then guards
   it with no further code.
2. Add it to `TenantEndpoint` and a row to `matrix()` in `TenantAuthorisationMatrixTest`; the
   test "the matrix covers every handler that has a tenantId path variable" fails until you do.
3. Add the gateway route rule to `docintel.rego`; `tenant_scope_satisfied` applies to every
   path under `tenant_path_prefixes` by itself. Add the route to `tenant_admin_routes` or
   `platform_only_routes` in `config/opa/tests/docintel_tenant_scope_test.rego`.
4. A tenant path outside `/api/v1/tenants/` needs its prefix in both `tenant_path_prefixes`
   (`docintel.rego`) and `TENANT_PATH_PREFIXES` (`OpaAuthorizationFilter.kt`), plus a test in
   `OpaAuthorizationFilterTest` that a numeric tenant's decision is not reused for another.

**Write a web-ui e2e test:** import `test`/`expect` from `tests/support/fixtures.ts`. Then:
- `await signIn('/path')` drives the real OIDC login against the fake IdP;
- `api.on(method, path, handler)` overrides a gateway response, and `api.requestsTo(...)`
  returns what the UI sent;
- end the page test with `expectNoA11yViolations(page)`;
- `test.use({ user: userWithRole('platform_admin') })` switches role.

Examples: `tests/chat.spec.ts`, `tests/auth.spec.ts`.

**Add an admin-schema migration:**
1. Add `services/admin-service/src/main/resources/db/migration/V<next>__<name>.sql` with
   schema-qualified names (`admin.<table>`). Never edit init.sql's admin tables or add a file to
   `config/postgres/migrations/`; fresh and existing volumes must take the same path.
2. A new table inherits init.sql's default privileges (`docintel_admin` ALL, `docintel_app`
   read/write). Revoke and grant exactly what the runtime role needs, as V7 does.
3. Leave `src/test/resources/schema.sql` alone: it stands for init.sql (V6) in
   `BaseIntegrationTest`, and the context start applies V7 onwards to it.
4. Add assertions to `AdminSchemaMigrationTest`, which migrates a database built by the real
   init scripts with the compose roles.

**Change or add a `config/postgres` init file (`*.sh`, `*.sql`):** copy it to
`services/admin-service/src/test/resources/postgres-init/`; CI job `postgres-init-copies`
(`scripts/check-postgres-init-copies.sh`) compares the two directories' top-level `*.sh`/`*.sql`
files and fails on any difference, and `AdminSchemaMigrationTest` loads the whole directory. An existing volume never sees the
change: a change to a service schema belongs in that service's Flyway migrations.

**Keep rag-service CI green locally** (CI runs exactly these):
`uv run ruff check src/ && uv run ruff format --check src/ && uv run mypy src/ --ignore-missing-imports && uv run pytest tests/`.

## 7. What proves what

| Claim | Test |
|---|---|
| Uploads round-trip and are tenant-isolated by bucket | `StorageServiceTest` "should store and retrieve text file", "should isolate files by tenant" |
| Document deletion removes every key under the prefix, spares siblings, crosses the 1000-key batch boundary, tolerates a missing bucket, is idempotent | `StorageServiceTest` "deleteDocumentFiles …" (five tests) |
| Startup fails on missing/invalid object-store settings; secrets are not printed | `ObjectStoreConfigTest` |
| Flyway V6 renamed `minio_done` | `DeletionTaskMigrationTest` |
| Tenant bucket create is idempotent; delete keeps non-empty buckets and tolerates missing ones; an unreachable store does not fail tenant creation | `ProvisioningServiceObjectStoreTest` |
| Python adapter maps S3 codes to typed errors and works against a real server | `lib/docintel-common/tests/test_object_store.py`, `test_object_store_integration.py` |
| Missing source object is terminal; outages are retried | `test_missing_source_object_fails_document_and_acks_without_retry`, `test_object_store_outage_fails_document_but_leaves_message_for_redelivery` |
| `files.available` carries `objectPath` end to end | `test_publishes_object_path_of_the_uploaded_file`; `StreamConsumerTest` "FilesAvailableConsumer should carry the data-loader objectPath …" |
| Retired MinIO entries are dropped from OpenTofu state, nothing else | `tests/scripts/test_start_helpers_minio_state.bats` |
| Every long-running service has a memory limit, reservations stay below limits (with the GPU overlay), JVM heaps follow the limit | `tests/scripts/test_compose_memory_limits.py` |
| ClickHouse mounts the config that bounds its system log tables | `test_clickhouse_bounds_its_own_system_logs` in `tests/scripts/test_compose_memory_limits.py` |
| The gateway verifies JWT signatures against the JWKS; no token or a forged one gets 401 | `GatewayIntegrationTest` "rejects a request without a bearer token with 401", "rejects a token whose signature does not match the published key with 401" |
| The gateway accepts only unexpired tokens from the configured issuer that name the project in `aud` | `JwtValidationTest` "accepts a token with the configured issuer and the project id among its audiences", "refuses a token from another issuer with 401", "refuses a token whose audience does not include the project id with 401", "refuses a token without an audience with 401", "refuses an expired token with 401" |
| The verification cache never serves a token past its `exp` | `JwtValidationTest` "refuses a token the cache has already verified once it has expired"; `CachingReactiveJwtDecoderTest` "verifies a cached token again once the clock passes its expiry" |
| A verified token is checked once, then served from the cache; a refused one is never cached | `CachingReactiveJwtDecoderTest` "verifies a token once and serves it from the cache afterwards", "never caches a refused token", "keys the cache by the whole token" |
| A token without `exp` gets 401 | `JwtValidationTest` "refuses a token without an expiry with 401" |
| An unreachable JWKS answers 503 `SERVICE_UNAVAILABLE`, not 500, and recovers when the JWKS does; an unknown key with a reachable JWKS stays 401 | `JwtValidationTest` "answers 503 SERVICE_UNAVAILABLE while the signing keys cannot be fetched, then accepts the token once they can", "still refuses an unknown signing key with 401 when the signing keys can be fetched" |
| Every gateway error envelope carries the response's `X-Request-Id`, which is the id forwarded and signed for the backend | `GatewayIntegrationTest` "writes the request id it returns into the 401 envelope of a request without a token", "writes the request id it returns into the 401 envelope of a refused token", "keeps a well-formed client request id in a 401 envelope and replaces a malformed one"; `UpstreamResilienceTest` "writes into a 504 envelope the request id it forwarded and signed for the backend", "writes the request id it returns into a 503 envelope"; `RequestCorrelationFilterTest` "exposes the forwarded id to error handlers and the response header" |
| A blank issuer, audience or key-set URI stops the gateway at startup | `JwtPropertiesStartupTest` "fails to start when a JWT check is not configured" (five cases), "fails to start when the JWT properties are absent" |
| The `dev` profile opens nothing; a routed request without a JWT is never given a default tenant | `DevProfileSecurityTest` "still refuses an unauthenticated request with 401 when the dev profile is active"; `TenantFilterTest` "refuses a request without a security context with 401 instead of routing it under a default tenant" |
| A stalled backend answers 504 `UPSTREAM_TIMEOUT` at the timeout, not later; SSE is not cut | `UpstreamResilienceTest` "answers 504 UPSTREAM_TIMEOUT when a backend stalls beyond the response timeout", "does not cut a server-sent event stream that outlasts the global response timeout" |
| A refused connection or an open breaker answers 503 `UPSTREAM_UNAVAILABLE`; an open breaker sends nothing; backend 5xx answers do not open it; SSE routes bypass it | `UpstreamResilienceTest` "answers 503 UPSTREAM_UNAVAILABLE when a backend refuses the connection", "opens the breaker after repeated connection failures and answers 503 without calling the backend", "does not count a backend's own error responses against its breaker", "keeps streaming routes out of the breaker" |
| Timed-out POSTs never open a breaker (each is sent); timed-out GETs do; connection failures count for every method | `UpstreamResilienceTest` "never counts a timed-out POST against the backend's breaker, so it sends every one", "opens the breaker after repeated GET timeouts and answers 503 without calling the backend", "counts refused connections against the breaker whatever the method"; `UpstreamFailureTest` |
| Only the proxied call's failures get `UPSTREAM_*`: Redis down before routing is Boot's 500 with no backend call; an unreachable SSE backend gets the envelope | `UpstreamFailureAttributionTest` "answers a Redis outage in the quota filter with Boot's 500, not UPSTREAM_UNAVAILABLE, and calls no backend", "answers an unreachable streaming backend with the 503 UPSTREAM_UNAVAILABLE envelope" |
| A backend's breaker is named `host:port` and can never be the `opa` breaker | `UpstreamCallFilterTest` "names a backend's breaker after the host and port of its route URI"; `UpstreamResilienceTest` "names each backend's breaker after the host and port of its route URI" |
| Tenant creation and deletion reach admin-service's usual paths under the 300 s timeout | `GatewayIntegrationTest` "routes tenant deletion to admin-service's tenant path without the global response timeout", "routes tenant creation to admin-service's tenant path without the global response timeout" (both public paths each) |
| Metrics and actuator are only on the management port, which routes no API request; `/health` is public on 8080 | `HealthControllerTest` "does not serve actuator endpoints on the application port", "serves prometheus metrics and actuator health on the management port without a token", "refuses API requests on the management port even with a valid token", "serves health on the application port without a token" |
| The harness's service-account token asks for the project audience | `tests/integration/test_harness.py` `test_service_account_token_request_asks_for_the_project_audience` |
| A JWT without `tenant_id` never reaches a backend | `GatewayIntegrationTest` "rejects a token without a tenant_id claim with 403 before reaching any backend"; `TenantFilterTest` "rejects a JWT …" (two) |
| Client-supplied identity headers never reach a backend | `TenantFilterTest` "overwrites a client-supplied X-Tenant-Id …", "drops client-supplied identity headers …", "replaces every client-supplied identity header …", "removes every inbound X-User, X-Tenant, X-Org and X-Internal header whatever its case"; `GatewayIntegrationTest` "does not forward a client-supplied X-User-Email …", "never forwards client-supplied role, department, org or internal-token headers" |
| The backend receives the token's coarse role, never the client's | `GatewayIntegrationTest` "forwards the role claim of the token as X-User-Role" (all three roles); `TenantFilterTest` "sets X-User-Role …" (two); `CoarseRoleTest` |
| Backends can verify the gateway's HMAC | `GatewayIntegrationTest` "signs forwarded requests with an HMAC …"; api-gateway `InternalAuthFilterTest` |
| A client request id cannot shift the signed fields | `RequestCorrelationFilterTest`; `GatewayIntegrationTest` "replaces a client request id containing a colon before signing"; `InternalAuthFilterTest` "rejects a token whose signed fields are shifted across a colon" (each service); `lib/docintel-common/tests/test_internal_auth.py` `test_a_token_over_a_colon_request_id_cannot_be_replayed_with_shifted_fields` |
| document- and admin-service refuse a bare `X-User-Id` and tampered, replayed or unsigned tokens, accept both token forms, keep actuator open | `InternalAuthFilterTest` in each service |
| The filter is registered in front of real controllers | document-service `InternalAuthFilterRegistrationTest`; admin-service `AdminControllerTest` "refuses a controller request that carries no internal token" |
| ingestion accepts document-service's service token for vector deletion | `services/ingestion-service/tests/test_internal_token.py` `test_deletes_tenant_vectors_for_document_service` |
| Every rag-service `/internal/*` route needs the token; admin-service's conversation purge is accepted and the raw secret is not | `services/rag-service/tests/test_internal_routes_auth.py` |
| A non-ASCII token is a 403, not a 500 | `test_internal_auth.py` `test_non_ascii_token_is_a_refusal_not_an_exception`; ingestion `test_refuses_a_non_ascii_token_with_403_not_500` |
| data-loader requires the token on every route but `/health` and `/metrics`, and takes the tenant only from the verified header | `services/data-loader/tests/test_api.py` `test_rejects_a_forged_user_id_without_a_token`, `test_start_load_uses_the_verified_tenant_and_ignores_a_body_tenant_id`, `test_start_load_without_a_tenant_header_is_refused_even_with_a_body_tenant_id` |
| analytics requires the token on every route but `/health` and `/metrics`, and records events under the verified tenant | `services/analytics-service-py/tests/test_main.py` `TestInternalToken`, `TestEventTenant` |
| Only `platform_admin` reads unfiltered analytics; a read without a tenant is 403; `default` is scoped like any tenant | `test_main.py` `TestRoleAwareTenantScoping` |
| OPA denial blocks the request | `GatewayIntegrationTest` "returns 403 when OPA denies the request" |
| OPA denies a tenant admin every route of another tenant, and a tenant user every tenant route; a platform admin reaches every tenant | `config/opa/tests/docintel_tenant_scope_test.rego` `test_tenant_admin_is_denied_every_route_of_another_tenant`, `test_tenant_user_is_denied_every_tenant_route_of_their_own_tenant`, `test_platform_admin_is_allowed_every_tenant_route_of_any_tenant`, `test_tenant_admin_is_allowed_every_admin_route_of_their_own_tenant` |
| `;`, `%2F`, `%2E`, `//`, `/./` and `/../` in a tenant path never reach OPA or a backend (Spring Security firewall, 400) | `GatewayIntegrationTest` "rejects a non-normalised tenant path before OPA or any backend" (nine paths), control "routes a well-formed tenant path to admin-service" |
| Paths that do reach OPA cannot shift the tenant segment through the route globs | `test_route_globs_do_not_match_a_dot_dot_path_into_another_tenant`, `test_a_double_slash_before_the_tenant_names_no_tenant` |
| Only a platform admin clears every tenant's cache; a tenant admin clears only their own | `docintel_tenant_scope_test.rego` `test_tenant_admin_cannot_clear_every_tenants_cache`, `test_tenant_admin_clears_their_own_tenants_cache`, `test_tenant_admin_cannot_clear_another_tenants_cache`, `test_tenant_admin_cannot_clear_another_numeric_tenants_cache`, `test_platform_admin_clears_every_tenants_cache` |
| The OPA decision cache never answers for another tenant's path | `OpaAuthorizationFilterTest` "a decision for one numeric tenant is not reused for another numeric tenant", "a decision for one UUID-shaped tenant is not reused for another", "a cache-clear decision for one numeric tenant is not reused for another" |
| admin-service refuses every `{tenantId}` endpoint to another tenant's admin without touching a collaborator, and the matrix covers every such endpoint | `TenantAuthorisationMatrixTest` "tenant-scoped endpoints enforce the authorisation matrix", "the matrix covers every handler that has a tenantId path variable" |
| A tenant admin cannot grant `platform_admin`, grant in another tenant, or change a current platform admin; a refused grant never writes to Zitadel | `RoleAssignmentPolicyTest`; `TenantAuthorisationMatrixTest` "tenant admin cannot make a user of their own tenant a platform admin and Zitadel is never called", "tenant admin cannot assign any role in another tenant and Zitadel is never called"; `RoleAssignmentZitadelTest` "tenant admin cannot change the role of a user who currently is a platform admin" |
| A role change against Zitadel replaces an existing grant or creates one through the tenant's project grant; the org is matched ignoring case | `RoleAssignmentZitadelTest` (WireMock as Zitadel) "tenant admin demotes a tenant admin of their own tenant by replacing the existing grant", "a user without a grant in a tenant org gets one through the tenant's project grant", "the tenant org is found when its name differs from the tenant id only in case, …" |
| A user outside the tenant's org is 404 whether or not it exists elsewhere; a tenant with no org is 404 | `RoleAssignmentZitadelTest` "a user of another tenant is not found in this tenant and nothing is written", "a user whose resource owner is another org is not found in this tenant", "a tenant without a Zitadel organisation is 404 TENANT_ORG_NOT_FOUND" |
| A failed, slow, dropped or unconfigured Zitadel call is 502, never success | `RoleAssignmentZitadelTest` "a Zitadel 5xx on the organisation lookup is 502 …", "a Zitadel timeout is 502 …", "a dropped connection is 502 …", "a failed grant lookup is 502 …", "a rejected grant write is 502, not success"; `ZitadelServiceTest` "without a PAT tenant provisioning, deactivation and user listing fail and Zitadel is not called" |
| Tenant creation creates the org with the reserved id and grants it the project; an own org that holds the grant needs no write | `TenantLifecycleZitadelTest` "creating a tenant reserves an organisation id, creates the organisation with it and grants it the project", "an own organisation that already holds the project grant needs no Zitadel write" |
| An org of the tenant's name that admin-service did not create, or a deactivated one, is 409 `TENANT_ORG_CONFLICT`, never granted the project, and no tenant row is written | `TenantLifecycleZitadelTest` "an active organisation of the tenant's name that admin-service did not create is 409 and is never granted the project", "a deactivated organisation of the tenant's name is 409 even when admin-service created it", "an organisation of the tenant's name created by someone else between lookup and creation is 409, not adopted" |
| A retry after a partial failure, or a concurrent creation, converges on the same org | `TenantLifecycleZitadelTest` "a retry after a failed project grant finds its own organisation and adds only the grant", "a concurrent creation of the same tenant that won the race is followed, not refused" |
| An existing tenant id is 409 before any Zitadel call; a Zitadel failure is 502 and leaves no tenant row | `TenantLifecycleZitadelTest` "an existing tenant id is 409 before any Zitadel call", "a failed organisation creation is 502 and no tenant row is written", "an organisation creation answer without the requested id is 502, not success" |
| With the docker profile's `spring.flyway.enabled=false`, a volume built by the real init files is baselined at V6 and migrated to V8 on start, V1–V6 are not replayed, and a second start applies nothing; Boot's own Flyway stays off | `AdminSchemaMigrationTest` "a database initialised by init_sql is baselined at V6 and migrated to the latest version on start", "migrating replays none of V1 to V6 into the admin schema", "a second start applies nothing", "the docker profile keeps Boot's own Flyway off" |
| An admin schema init.sql never created stops startup and is left untouched | `AdminSchemaMigrationGuardTest` "refuses to migrate an admin schema that init_sql did not create" |
| The test database (`schema.sql`) gets V7 from the same migration path | every `TenantLifecycleZitadelTest` test that reads `admin.tenant_zitadel_orgs`, e.g. "creating a tenant reserves an organisation id, creates the organisation with it and grants it the project" |
| A tenant can reserve one org id, two tenants never share one; `docintel_admin` reads, inserts and sets `deleted_at` but cannot change an org id or delete a reservation, and its retire statement works for a tenant with or without a reservation; `docintel_app` gets nothing, despite init.sql's default privileges | `AdminSchemaMigrationTest` "a tenant can reserve only one organisation id", "two tenants cannot reserve the same organisation id", "the runtime role reads, inserts and retires reservations but cannot rewrite or delete them", "the runtime role can retire a tenant id that has no reservation in one statement", "the legacy docintel_app role gets nothing on reservations" |
| The module's copies hold exactly the top-level init files of `config/postgres`, unchanged | CI job `postgres-init-copies` (`scripts/check-postgres-init-copies.sh`) |
| A deleted tenant's id is retired (also one created before reservations, keeping the first deletion time) and refused on creation with 409 `TENANT_ID_RETIRED` before any Zitadel call | `TenantLifecycleZitadelTest` "a deleted tenant's id is refused with 409 TENANT_ID_RETIRED before any Zitadel call", "deleting a tenant created before reservations existed retires its id too", "retiring an id twice keeps the first deletion time" |
| Tenant deletion deactivates the org before deleting data and retires the id; a Zitadel failure is 502 with nothing deleted; an absent or inactive org needs no write | `TenantLifecycleZitadelTest` "deleting a tenant deactivates its organisation, deletes its data and retires the tenant id", "a failed deactivation is 502 and no tenant data is deleted", "a failed organisation lookup on delete is 502 and no tenant data is deleted", "an organisation that is already inactive is not deactivated again and deletion proceeds", "a tenant without an organisation is deleted without a Zitadel write" |
| Deletion refuses `default` and an unknown tenant before any Zitadel call, and never deactivates the project's owner org or an org without the project grant | `TenantLifecycleZitadelTest` "the default tenant is never deleted", "deleting an unknown tenant is 404 before any Zitadel call", "the organisation that owns the DocIntel project is never deactivated", "an organisation that holds no grant of the DocIntel project is never deactivated" |
| A user without an active DocIntel grant naming a known role (deactivated, other project, unknown key) is listed with `role` `""` | `TenantLifecycleZitadelTest` "a user whose DocIntel grant is deactivated, or who has none, is listed without a role" |
| A role change on a grant that is not active is 409 `ROLE_GRANT_INACTIVE`, with no Zitadel write | `RoleAssignmentZitadelTest` "a role change on a deactivated grant is 409 ROLE_GRANT_INACTIVE and the grant is neither rewritten nor reactivated", "a grant without a known state is treated as not active" |
| The user list reads every page, without relying on `totalResult`, and is 502 on any Zitadel failure, never `[]` or a guessed role | `TenantLifecycleZitadelTest` "listing users reads every page of the user search", "listing users pages on until a short page when Zitadel omits the total", "listing users ends on an empty page after an exactly full one", "a failed organisation lookup on the user list is 502, not an empty list", "a failed user search is 502, not an empty list", "a failed grant lookup for one user is 502, not that user listed with the lowest role" |
| The claims webhook counts only grants on the DocIntel project, in the payload and from the API; with no project id nothing counts | `tests/scripts/test_actions_project_filter.py` `test_a_payload_grant_on_another_project_is_ignored`, `test_an_api_grant_on_another_project_is_ignored`, `test_without_a_project_id_no_grant_counts_in_either_path` |
| A grant from the Management API counts only when `USER_GRANT_STATE_ACTIVE`; deactivated, missing or unknown states give no role | `test_actions_project_filter.py` `test_a_deactivated_api_grant_gives_no_role`, `test_an_api_grant_without_the_active_state_does_not_count` (four cases), `test_an_active_grant_counts_beside_a_deactivated_one` |
| Tofu state is created mode 600; existing state, its backups and `admin.pat` are narrowed to 600; `login-client.pat` is left readable | `tests/scripts/test_secret_file_modes.bats` (five tests) |
| A failing grant search (reset, truncated body, timeout) gives no roles and is not cached; expired cache entries are dropped | `tests/scripts/test_actions_grant_cache.py` `test_a_failing_grant_search_is_a_failed_lookup_not_a_crash` (four cases), `test_a_failed_lookup_gives_no_roles_and_is_not_cached`, `test_expired_entries_are_dropped_when_a_new_one_is_stored` |
| Each Zitadel secret reaches only its container: api-gateway and web-ui load neither PAT nor the signing key | `tests/scripts/test_compose_env_files.py` (seven tests) |
| `start.sh` writes each secret only to its own file, mode 600, atomically, leaving no temp file even when the move fails; an old `generated.env` loses its secrets on upgrade | `tests/scripts/test_zitadel_env_files.bats` "write_zitadel_env_files puts each secret only in its own file", "generated.env holds the ids and no PAT or signing key", "every written file is mode 600 and no temp file is left behind", "write_private_file removes its temp file and fails when the final move fails", "ensure_zitadel_env_files strips the secrets of a generated.env written before the split and keeps its ids" |
| A value compose would misread stops `start.sh` before any env file is written, without being printed | `tests/scripts/test_zitadel_env_files.bats` "validate_identity_outputs refuses a PAT docker compose would interpolate, without printing it", "validate_identity_outputs refuses an id or signing key with a space, quote or comment sign", "validate_identity_outputs accepts values shaped like Zitadel's" |
| An unknown role is 400 before Zitadel is called | `TenantAuthorisationMatrixTest` "an unknown role is rejected with 400 UNKNOWN_ROLE before reaching Zitadel" |
| The web UI logs in with PKCE (S256 verifier checked by the fake IdP) and sends the token and tenant | `tests/auth.spec.ts` "sends a visitor to a protected page …", "returns the user to the page they asked for …", "sends the access token and tenant on API calls" |
| Role guards hide and block admin pages | `tests/auth.spec.ts` "Role guards" |
| Chat streams an answer with cited sources from the SSE wire format rag-service emits | `tests/chat.spec.ts` "streams an answer with its cited source" |
| Pages meet WCAG 2.1 AA except colour contrast | `expectNoA11yViolations` in `tests/chat.spec.ts`, `tests/documents.spec.ts` |
| Tenant retrieval works against a real Qdrant at the configured dimension | `test_components.py::TestSecureRetriever*` |
| Every rag-service module imports (no runtime-evaluated `TYPE_CHECKING` names) | `tests/test_imports.py` |
| Menus survive ↑/↓/Esc at both ends on bash 3.2 and 5, cancel with q/Esc, restore the terminal; docintel.sh returns to its menu after in-process actions | `tests/scripts/test_menus.py` |
| "Clear logs" recreates only running app services, with the full compose chain | `test_logs_clear_recreates_only_running_app_services_with_the_full_compose_chain` |
| A reranker outage, error code, unknown score scale or `use_reranking: false` never turns answers into abstentions; tau applies only to reranker probabilities | `tests/test_reranker.py`; `test_degraded_reranker_answers_from_retrieval_order_without_tau`, `test_reranker_exception_also_answers_from_retrieval_order`, `test_reranking_disabled_does_not_apply_tau_to_fused_scores` |
| An answerable query keeps its supporting chunks down to the context floor; a weak top chunk abstains even when others clear the floor | `test_answerable_query_keeps_supporting_chunks_down_to_the_context_floor`, `test_query_abstains_when_the_top_chunk_is_below_tau_even_above_the_floor` |
| The generation prompt asks for a partial answer before refusing | `test_system_prompt_asks_for_partial_answers_before_abstaining` |
| A refusal appended to a streamed answer is not sent; a bare refusal is | `tests/test_answer_guard.py`; `test_refusal_appended_to_a_streamed_answer_is_not_sent`, `test_a_bare_refusal_from_the_model_is_still_sent` |
| The harness scores partial answers as answers and opening statements of absence as abstentions | `tests/integration/test_harness.py` `test_partial_answer_with_a_closing_not_covered_note_is_not_an_abstention`, `test_opening_statement_of_absence_is_an_abstention` |

## 8. Decisions index

| Decision | Record |
|---|---|
| S3 API as the storage contract; VersityGW bundled; vendor names out of contracts | [ADR-0001](../adr/0001-object-storage-versitygw.md) |
| Python images install exactly `uv.lock`; torch family from the hardware index | [ADR-0002](../adr/0002-python-images-from-lockfiles.md) |
| admin-service writes to Zitadel with its own account (`IAM_ORG_MANAGER`); docintel-actions keeps the read-only one; each container loads only its env file | [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#identity-provider-accounts), §3 Config and secrets |
| A tenant's org is the one created with the org id admin-service reserved for it; any other org of that name is refused; public org and user sign-up are off | [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#tenant-lifecycle-and-user-list), §3 Tenancy and internal auth |
| Token roles come only from active grants on the DocIntel project; a role change on a deactivated grant is refused, not reactivated | `config/zitadel/actions-v2/main.py` docstring, [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#token-roles), §3 Tenancy and internal auth |
| A deleted tenant's id is retired, never reused | [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#tenant-lifecycle-and-user-list), `V8__retire_deleted_tenant_ids.sql`, §3 Tenancy and internal auth |

Open decisions:
- **Upload transaction.** `DocumentService.uploadDocument` is `@Transactional` and performs the
  S3 PUT inside it, holding a DB transaction across a remote call. Moving the PUT before the
  transaction, or using an outbox, is undecided.
- **Tenant deletion leaks buckets.** `deleteTenantBucket` runs before asynchronous document
  deletion finishes, so the bucket is usually non-empty and is kept. The options are a final
  sweep, a prefix purge, or a deletion task per tenant.
- **Delete racing a fresh upload.** Upload launches `processDocument` in a background coroutine.
  Its `markDocumentProcessing` can overwrite a `DELETING` set by an immediate DELETE with
  `PROCESSING`. `DeletionTaskWorker` then treats the document as resurrected and cancels the task,
  so the document survives. A guarded status transition (only `PENDING → PROCESSING`) would fix it.
- **Shared Kotlin config.** `ObjectStoreProperties`/`ObjectStoreConfig` are duplicated in
  document-service and admin-service because there is no shared Kotlin module yet.
- **Web UI tokens in `localStorage`.** `auth.ts` stores OIDC tokens in `localStorage`, which the
  Svelte security checklist forbids. Moving to memory plus refresh (or a BFF) is undecided.
- **Colour contrast.** The glass theme's muted text fails WCAG AA contrast on every page; the
  e2e axe gate excludes only that rule until the palette is revisited.
- **Single-layer admin routes.** OPA is the only check on: the rag-service tenant routes
  (`DELETE /tenants/{t}/settings/invalidate-cache`, `DELETE /tenants/{t}/model-profiles-cache`,
  `GET /tenants/{t}/model-profiles/resolve`), which have no service-side tenant guard; and the
  platform-only admin-service handlers (`POST /tenants`, `PUT,DELETE /tenants/{id}`, platform
  settings, `/admin/model-profiles[/{id}]`, the all-tenants cache clear), where admin-service
  checks no role. Adding a service-side role and tenant check, or accepting OPA alone, is
  undecided. Per-route list: [contracts/admin-authorisation.md](../contracts/admin-authorisation.md).
- **Upstream failures without a gateway code.** A backend that resets the connection or closes it
  before answering gets Boot's default 500 JSON, not the envelope; it does count against the
  breaker. A 502 code for these, or leaving them to the default, is undecided.
- **Breaker scope: per backend, not per tenant** (accepted for now). A response timeout counts only
  for requests without a body, so slow uploads cannot open a breaker; one tenant's stalling
  GETs still open it for every tenant of that backend for 15 s. A per-tenant bulkhead or
  tenant-keyed breaker would remove that and is undecided.
- **Gateway dependencies down before routing.** With Redis down the quota filter fails the request
  with Boot's 500, while the rate limiter on the same Redis lets requests through. Failing open,
  or a code of its own (503), is undecided.
- **Tenant lifecycle saga.** Creation converges on retry (reserved org id) but has no record of
  how far it got, and deletion has none either. An idempotent saga with recorded steps is to
  replace both.
- **Reusing a tenant id.** A deleted tenant's id is retired for good (V8). Making it reusable needs
  a supported clean-up that first removes what tokens may have written after the deletion
  (documents, conversations, analytics, the Qdrant collection, the bucket) and the deactivated
  org. Until then reuse is the manual procedure in §9, or a new id.
- **Narrower writer role.** `IAM_ORG_MANAGER` reaches every user and org of the instance (§3
  Tenancy). A custom instance role defined through Zitadel's
  `InternalAuthZ.RolePermissionMappings` with only `org.read`, `org.write`, `user.read`,
  `user.grant.read`, `user.grant.write`, `project.read`, `project.grant.read` and
  `project.grant.write` would cover admin-service's calls. It needs Zitadel runtime configuration
  rather than Terraform, and the role must stay in step with Zitadel upgrades.
- **Service-account PAT lifetime.** Both Zitadel PATs expire in 2099 and nothing rotates them;
  rotation is by hand (`.env.example`, Secrets Rotation Runbook).

## 9. Gotchas and runbook

- **Reranker scores are probabilities, and only they meet the relevance gate.**
  - `rag_min_relevance_score` (0.70) is calibrated on LMForge's `score_type: "probability"`.
  - It applies only when the reranker actually scored the documents. Reranking off, G5-skipped
    or degraded means fused RRF scores, and gating those turned every answer into "no relevant
    documents" (incident 2026-10-05).
  - Tau gates answerability on the **top** chunk; supporting chunks are kept down to
    `rag_min_context_score` (0.20). Tau per chunk left one chunk, and the small generation model
    then abstained on multi-clause answers.
  - The same model gives different probability scales on llama.cpp (GGUF) and oMLX (mxfp8), so
    calibrate on both ([contract](../contracts/reranker.md)).
- **Small generation models read a refusal rule as all-or-nothing.**
  - With "say *I don't have that information* if not found", `qwen3.5:2b` refused when the
    context held a related but not literal answer (a blockchain-administrator fee for "crypto
    payment provisions").
  - `SYSTEM_PROMPT_SECURE` therefore asks for the part the context answers plus one sentence on
    what it does not cover. The refusal (`REFUSAL_SENTENCE` in `src/prompts.py`) is framed as
    "the whole reply"; phrased as a rule ("say X only when…", "never after an answer") the
    model appended it to answers more often.
  - It still sometimes ends a cited answer with the refusal. `src/pipelines/answer_guard.py`
    holds back stream text that could start that sentence and drops it only when the stream
    ends on it after real content.
  - The harness judges abstention from the **opening** sentence (`tests/integration/metrics.py`
    `is_abstention`): partial answers close with a "not covered" note, and near-miss answers
    open with "the documents do not contain…". A prompt change needs a full-generation run on
    both engines, not only `--retrieval-only`, and the normal run's teardown deletes the
    `e2e` corpus, so compare runs with `--no-setup` on one seeding.
- **Memory budget: everything shares one 16 GB host (Ubuntu) or a 10 GiB Docker VM (Mac).**
  - Measured peaks (2026-10-11, harness seeding 715 documents, then a 40-page PDF with tables):
    the stack totals about 6 GB.

    | Service | Peak | Limit |
    |---|---|---|
    | ingestion-service (docling, OCR off) | 1.9 GB | `INGESTION_MEMORY_LIMIT`, default 3G |
    | clickhouse | 1.0 GB | 1536M |
    | langfuse-web | 1.0 GB | 2G |
    | rag-service | 0.7 GB | 1536M |
    | document-service | 0.6 GB | 1G |
    | api-gateway | 0.4 GB | 768M |
    | admin-service | 0.35 GB | 768M |
    | data-loader | 0.3 GB | 1G |

  - Limits sit at about 1.5–2 times the peak, so a runaway service is OOM-killed inside its own
    container instead of taking the host's memory, where the kernel would pick LMForge's
    `llama-server` (seen 2026-10-11).
  - The Ubuntu host also runs LMForge: about 6 GB with qwen3.5:2b, of which 2 GiB is the chat
    prompt cache (`LMFORGE_LLAMACPP_CACHE_RAM_MIB`).
  - JVM services size their heap from the limit: `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=70`.
    Without a limit the JVM takes 25% of host RAM, about 4 GB each on Ubuntu.
  - Reservations must stay below limits, including `docker-compose.gpu.yml`'s; Docker refuses
    otherwise. `tests/scripts/test_compose_memory_limits.py` checks both.
  - Raise `INGESTION_MEMORY_LIMIT` before enabling OCR or VLM page routing, and re-measure.
- **ClickHouse fills its own memory limit with its diagnostic logs.** The server writes
  `system.metric_log` and a dozen similar tables with no retention. After weeks of uptime
  `metric_log` had about 49,000 parts (3.5 GB); merging it needed more than the container limit,
  so merges and ordinary queries failed with `MEMORY_LIMIT_EXCEEDED` (code 241) and the container
  sat at 1.5 GiB of 1.5 GiB. `config/clickhouse/system-logs.xml` disables the logs nobody reads
  and keeps `query_log` and `part_log` for seven days; ClickHouse then idles near 0.4 GB. The
  file does not delete tables that already exist (runbook below).
- **Images ignore `pyproject.toml` ranges.**
  - What a Python image contains is exactly `uv.lock`, so a dependency added without `uv lock`
    fails the build.
  - torch is the exception: it comes from `TORCH_INDEX`/`TORCH_VERSION`, and `uv pip check`
    guards compatibility.
  - Before ADR-0002, images re-resolved at build time. SQLAlchemy 2.1, whose `postgresql://` now
    means psycopg v3, broke rag-service conversations on any fresh build.
- **Gradle needs JDK 21.** Gradle 8.11.1 fails on JDK 25+ with a bare version string as the error.
  Set `JAVA_HOME` to a 21 JDK before `./gradlew`; `scripts/test.sh` finds one itself (JAVA_HOME,
  `java_home -v 21`, `/usr/lib/jvm`, sdkman, Gradle-provisioned JDKs).
- **`set -e` and shell arithmetic.** `((x++))` returns status 1 when `x` was 0, and
  `[[ … ]] && cmd` returns 1 when the test is false. As the last command of a list, either kills a
  `set -e` script on bash 5; bash 3.2 (macOS) often does not, which hid the menu crash on macOS.
  Use `x=$((x + 1))` and `if`.
- **Container recreation needs the compose chain.** A bare `docker compose up` drops the GPU and
  `DOCINTEL_DATA_DIR` overlays, and the `PROFILE_TAG` image tags. Recreate through
  `compose_file_chain` + `torch_vars_for_profile`, as `scripts/logs.sh` (`load_compose_env`) does.
- **Testcontainers ≥ 1.21.4 (Java).** Older versions speak Docker API 1.32, which Docker Engine 29
  rejects ("client version 1.32 is too old"), so every container test fails.
- **VersityGW data directory.** Every top-level directory under its root is served as a bucket.
  Never store anything else in `object-store-data` / `${DOCINTEL_DATA_DIR}/object-store`.
- **xattrs are metadata.** Copy object-store data only with xattr-preserving tools. busybox `tar`
  inside the gateway image drops them; `scripts/backup.sh` uses GNU tar from `debian:13-slim`.
- **Retired MinIO OpenTofu state.** `removed {}` blocks cannot drop `minio_s3_bucket` entries,
  because OpenTofu still configures the provider. `forget_retired_minio_state` in `start.sh` runs
  `tofu state rm` once instead.
- **A secret read with `System.getenv` cannot be set by a test.** The gateway's
  `InternalAuthFilter` did this, so every routed request in tests got its fail-secure 503. Read
  secrets through `@Value("\${NAME:}")`; the env var still feeds it in deployments.
- **Annotating a FastAPI route changes its serialization.** A return annotation (even `-> Any`)
  makes FastAPI build a response model and validate through pydantic instead of
  `jsonable_encoder`. rag-service routes without a `response_model` therefore declare
  `response_model=None` explicitly.
- **`TYPE_CHECKING` imports in runtime annotations.** rag-service modules mostly lack
  `from __future__ import annotations`, so a function annotation naming a `TYPE_CHECKING`-only
  import raises `NameError` at import time; quote it. `tests/test_imports.py` catches this.
- **mypy targets 3.12, the image runs 3.11.** numpy's stubs use 3.12-only syntax that mypy rejects
  under `python_version = "3.11"`. ruff's `target-version = "py311"` still guards syntax until the
  image moves to 3.12.
- **`env-config.js` is only filled in by the container.** `docker-entrypoint.sh` substitutes the
  `__PUBLIC_*__` placeholders at nginx start. Under `vite preview` (and so in Playwright) the SPA
  sees the literal placeholders and OIDC discovery 404s; the e2e fixture routes `/env-config.js`.
- **Retries turned failures into a "hang".** 54 failing Playwright specs × 3 attempts × a 30 s
  timeout ran the Web UI job for 47 minutes. Playwright now runs with `retries: 0`, a 20 s test
  timeout, and the job with `timeout-minutes: 15`.
- **`ubuntu-latest` moves; Playwright's browser builds are per OS release.** When the runner
  image became Ubuntu 26.04, `playwright install` failed with "does not support chromium on
  ubuntu26.04" although no code had changed. `@playwright/test` is pinned to an exact version
  (`docs/versions.md`); a new runner image needs a Playwright release that lists it.
- **A red first step hides the steps after it.** RAG CI stopped at lint for months, so its mypy
  step (188 errors), its tests and `rag-service.yml`'s Docker build (wrong build context) were
  broken without anyone seeing it. After fixing a gate, check that every later step really ran.
- **A skipping fixture hid broken tests.** rag-service's old `qdrant_url` fixture skipped when
  Qdrant was unreachable, which was always the case in CI. The tests had been sending 768-dim
  vectors to 1024-dim collections. Integration fixtures now start their dependency or fail.
- **OPA `glob.match(p, [], s)` uses `.` as delimiter.** An empty delimiter list means the
  default `["."]`: `*` crosses `/` but not `.`, so `/api/v1/tenants/*/users*` also matches
  `/api/v1/tenants/a/b/users`. Route globs do not pin a path's shape; `tenant_scope_satisfied`
  reads the tenant with `split` after the prefix, and relies on the gateway firewall to have
  rejected empty, dot and encoded segments.
- **The OPA decision cache key normalises ids.** UUID and numeric segments become `*`, so a rule
  that compares a path segment with the caller must keep that segment verbatim in
  `OpaAuthorizationFilter.normalizePath` (`TENANT_PATH_PREFIXES`). Otherwise tenant `1001`'s
  "allow" answers for `/api/v1/tenants/2002/...` or `/api/v1/admin/cache/clear/2002`.
- **Zitadel API shapes admin-service depends on** (checked against Zitadel v4):
  - a user's grants are only listed by `POST /management/v1/users/grants/_search`;
    `GET /management/v1/users/{id}/grants` answers 405;
  - organisation names keep their case (`DocIntel` for tenant `docintel`), so the org search uses
    `TEXT_QUERY_METHOD_EQUALS_IGNORE_CASE`;
  - `GET /management/v1/users/{id}` with `x-zitadel-orgid` answers 404 for a user of another
    org, exactly as for a user that does not exist;
  - a new grant in a tenant org needs that org's `projectGrantId`
    (`POST /management/v1/granted_projects/_search`); the project owner org needs none;
  - a tenant org's project grant offers only `tenant_admin` and `tenant_user`, so a
    `platform_admin` grant there is rejected by Zitadel (502 `IDENTITY_PROVIDER_ERROR`);
  - v2 `AddOrganization` checks `org.write`, not `org.create` (`CheckPermissionOrganizationCreate`
    in Zitadel's `internal/command/permission_checks.go`), so `IAM_USER_MANAGER`, which lacks
    `org.write`, cannot create tenant orgs;
  - the v2 org search drops orgs the caller may not `org.read` instead of answering 403: a
    credential without the permission reads as "no organisation" (404 `TENANT_ORG_NOT_FOUND`);
  - organisation names are unique per instance ignoring case (the `org_name` unique constraint
    is lowercased in `internal/eventstore/v3/unique_constraints.go`), and deactivation keeps the
    name; admin-service refuses a deleted tenant's id before Zitadel is asked
    (`TENANT_ID_RETIRED`), and a name held by any other org is 409 `TENANT_ORG_CONFLICT`;
  - `POST /management/v1/users/grants/_search` returns grants in every state, `state` being
    `USER_GRANT_STATE_ACTIVE` or `USER_GRANT_STATE_INACTIVE` (`v1UserGrantState` in the served
    `management.swagger.json`); the Actions v2 payload's `user_grants` holds active grants only;
  - v2 `AddOrganization` takes a caller-chosen `organizationId` (`org_service.proto`) and answers
    409 when an org with that id or name exists; the response's `organizationId` is that id;
  - `POST /management/v1/users/_search` pages through `query.offset`/`query.limit` and reports
    `details.totalResult` as a JSON string; a top-level `limit` is ignored and the default page is
    Zitadel's search limit (1000). admin-service pages until a short page rather than trusting
    `totalResult`, whose absence would end the listing after one page;
  - the Actions v2 payload's `user_grants` (`ContextInfo` in `internal/api/oidc/userinfo.go`) is
    filtered by the token's role audience, which a client can widen with project scopes, so it
    is not limited to the DocIntel project; each grant names `project_id` and `roles`, which the
    Management API calls `projectId` and `roleKeys`.
- **A changed env file reaches a container only when compose recreates it.** `docker compose
  restart` keeps the environment the container was created with; `up -d` recreates a service
  whose env-file contents changed. A missing `env_file` stops every compose command, `config` and
  `stop` included (§3 Config and secrets).
- **After pulling a change to the Zitadel env files, run `./scripts/start.sh` before any other
  script.** Until one start completes, the other scripts only stub missing files: docintel-actions
  stays key-pending (every `/claims` call 503) and admin-service has no PAT (every Zitadel call
  502). An `actions.env` written before it carried `ZITADEL_PROJECT_ID` makes the webhook count no
  grant, so tokens carry no permissions until start.sh rewrites it.
- **A role change reaches the user's tokens with a delay.** docintel-actions caches a user's
  grants for 30 s (`_CACHE_TTL` in `config/zitadel/actions-v2/main.py`; Zitadel calls the webhook
  three times per login) and an access token lives 15 minutes, so a demoted user keeps the old
  role for up to 15 minutes and 30 seconds. There is no token revocation.
- **A token minted while the grant lookup fails carries no permissions for its whole life.** The
  webhook does not cache the failure, but the token it answered for keeps `roles: []` for 15
  minutes (fail closed); signing in again after Zitadel recovers gives a correct token.
- **Deleting a tenant does not end its sessions at once.** The org is deactivated first, which
  stops new sign-ins, but the gateway validates JWTs locally, so tokens already issued work for
  up to 15 minutes while the tenant's data is being deleted.
- **A bats negative assertion mid-test (`! grep …`) never fails the test**: bash exempts `!` from
  errexit. `tests/scripts/test_zitadel_env_files.bats` uses a `refute_match` helper instead.
- **A custom `ReactiveJwtDecoder` drops Boot's issuer and audience checks.**
  `spring.security.oauth2.resourceserver.jwt.issuer-uri`/`audiences` configure only the decoder
  Boot builds itself; `NimbusReactiveJwtDecoder.withJwkSetUri(...).build()` validates timestamps
  only. The gateway accepted any token signed by the Zitadel instance until its validators were
  set explicitly (`JwtDecoderConfig`).
- **Zitadel puts the project in `aud` only for app clients.** A web-client token's `aud` holds
  the client id and its project id. A machine user's JWT bearer grant has no client, so its token
  names the project only if the request asks for
  `urn:zitadel:iam:org:project:id:<projectId>:aud` (`token_scopes` in
  `tests/integration/run_tests.py`). Any new service-account caller needs the same scope.
- **A WebFlux management port is not isolated.** With `management.server.port` set, the
  management server's handler sees the parent context's handler mappings and the security
  chain: it proxied gateway routes and demanded a JWT for `/actuator/prometheus`.
  `SecurityConfig` opens `/actuator/**` on that server only (by its `management` server
  namespace) and denies everything else there.
- **Boot disables metrics export in tests.** `/actuator/prometheus` is 404 under
  `@SpringBootTest` unless the class has `@AutoConfigureObservability`.
- **`@AutoConfigureWebTestClient` never opens a socket.** Its client is bound to the application
  context, so "requests to the management port" through it are served by the main context.
- **The gateway's response timeout includes the upload.** It runs from the start of the request
  to the response headers, so a 100 MB upload over a slow link needs the 300 s of
  `document-service-root`, not the 60 s default. For the same reason a POST, PUT or PATCH
  timeout does not count against the breaker.
- **Key rotation window.** A token already verified stays valid in `CachingReactiveJwtDecoder`
  for up to 5 minutes, capped at its `exp`, even if the IdP has since removed its key. Nimbus
  caches the JWKS and refetches it only when a token names a `kid` it does not hold: a new key is
  picked up on first use, a removed key is not noticed. Revoking a key therefore takes effect
  for the gateway only on restart or when the old tokens expire.
- **A JWKS outage is a 500 by default.** Nimbus reports a failed key fetch as
  `IllegalStateException`, which Spring Security passes through, and its default failure handler
  rethrows `AuthenticationServiceException`. `JwtDecoderConfig` turns the first into
  `KeySetUnavailableException` and `SecurityConfig`'s failure handler answers it 503.
- **Request mutations do not reach a `WebExceptionHandler`.** It receives the exchange as it was
  before the WebFilters mutated it, so a header set by `RequestCorrelationFilter` is absent there;
  exchange attributes are shared, which is why the request id travels as one.
- **Gateway filters before routing can fail with the same exceptions as the proxied call.** Redis
  (quota) and OPA raise `ConnectException` too; matching the cause chain globally labelled a Redis
  outage `UPSTREAM_UNAVAILABLE`. Only `UpstreamCallFilter` may classify.
- **Profile files replace lists.** A `routes:` list in `application-docker.yml` replaced the whole
  base table, and the two copies drifted (order, rate limiters). The table lives only in
  `application.yml`.
- **Flyway in admin-service and `spring.flyway.enabled`.** The switch is false in every profile
  so Boot's own Flyway (runtime role, `public` schema) stays off. A bean conditional on it never
  ran in a deployment; `TenantDataSourceConfig.adminSchemaMigration` takes no condition, and
  `hikariDataSource` depends on it.
- **Default privileges reach Flyway's tables.** init.sql's `ALTER DEFAULT PRIVILEGES IN SCHEMA
  admin` grants `docintel_admin` ALL and `docintel_app` read/write on every table the DDL user
  creates later, `admin.flyway_schema_history` included (as in `documents`). A migration that
  wants less revokes first (V7).
- **document-service tests and the JDBC URL.** `TenantDataSourceConfig.flyway()` strips
  `user`/`password` with a regex that also eats the `?` when other parameters follow them.
  `BaseIntegrationTest` appends credentials after the container's own parameters for this reason.

Runbook:

| Task | Procedure |
|---|---|
| Wipe all local data | `./scripts/cleanup.sh --data` (also removes a leftover `minio-data` volume) |
| Back up the object store | `./scripts/backup.sh` → `backups/<ts>/object-store.tar.gz` |
| Restore it | stop `object-store`; `docker run --rm -v <volume>:/data -v <dir>:/backup:ro debian:13-slim tar --xattrs --xattrs-include='user.*' -xzf /backup/object-store.tar.gz -C /data`; start it |
| Rotate object-store keys | change both keys in `.env`; `docker compose up -d` recreates the gateway and every client |
| Shrink a ClickHouse volume that grew before `system-logs.xml` existed | for each of `metric_log`, `asynchronous_metric_log`, `trace_log`, `text_log`, `processors_profile_log`, `query_metric_log`, `opentelemetry_span_log`, `error_log`: `docker compose exec clickhouse clickhouse-client --user … --password … -q "DROP TABLE IF EXISTS system.<table> SYNC SETTINGS max_table_size_to_drop=0"`. Langfuse (`default.*`) and analytics (`docintel_analytics.*`) tables are not touched. `system.query_log_0` is the pre-TTL `query_log`, renamed by the server; it can be dropped the same way |
| Browse objects | WebUI `http://localhost:19001`, S3 API `http://localhost:19000` (keys from `.env`) |
| See the admin schema version | `docker exec docintel-postgres-1 psql -U docintel docintel -c "SELECT version, type, success FROM admin.flyway_schema_history ORDER BY installed_rank"`; a volume migrated by this rule shows `6 BASELINE`, then `7 SQL`, `8 SQL` |
| admin-service stops with "Schema admin has neither Flyway history nor a tenants table" | the database was not initialised from `config/postgres`; point it at one that was, or start from an empty volume so `00-roles.sh` and `init.sql` run |
| Reuse a deleted tenant's id (deliberate; the id is retired) | as the DB owner, delete every row of the id in `documents.*`, `conversations.*` and `admin.users`/`user_preferences`/`model_profiles`; delete its analytics data (analytics-service `DELETE /internal/analytics/tenant/<id>`, which needs the internal token), the Qdrant collection `documents_<id>` and the bucket `docintel-<id>`; remove the deactivated org in Zitadel; then `docker exec docintel-postgres-1 psql -U docintel docintel -c "DELETE FROM admin.tenant_zitadel_orgs WHERE tenant_id = '<id>' AND deleted_at IS NOT NULL"`. Wait at least the access-token lifetime (15 min) after the deletion before starting, so no token of the old tenant can still write |
| An old volume lacks a column or policy init.sql has | apply the `config/postgres/migrations/*.sql` files it lacks by hand, in file-name order. Their DDL is guarded, but the `UPDATE`s of the 2026-04 files rewrite the `*` profiles' sampling values, so a file already applied is not run again. A baseline at V6 does not check the schema |

## 10. Glossary

| Term | Meaning |
|---|---|
| Object store | the S3-compatible blob store; `object-store` compose service locally |
| VersityGW | Versity S3 Gateway: an S3 server over a POSIX filesystem (Apache-2.0) |
| Content hash | SHA-256 of tenant id + file bytes; names the object key and derives the document id |
| Path-style addressing | `http://host/bucket/key` rather than `http://bucket.host/key` |
| Outbox (deletion task) | `deletion_tasks` row written with the state change and driven later by a worker |
| Tenant bucket | `docintel-{tenantId}` |
| PKCE | Proof Key for Code Exchange: the SPA sends `S256(code_verifier)` with the authorization request and the verifier with the code exchange |
| JWKS | the IdP's published public keys; the gateway verifies JWT signatures against it |
| Issuer (`iss`), audience (`aud`) | who minted a token, and whom it is for; the gateway requires `ZITADEL_ISSUER_URI` and the Zitadel project id |
| Management port | the gateway's second server (9080) for actuator endpoints; unpublished |
| Circuit breaker | per-backend (`host:port`) Resilience4j state machine: after enough failures it answers 503 without calling the backend, then lets trial calls through |
| SSE | server-sent events: a long-lived streamed response (chat answers, progress); no bound on the wait for its headers, no breaker |
| `kid` | key id in a JWT header; names the JWKS key that signed it |
| OPA | Open Policy Agent; answers the gateway's per-request allow/deny question |
| Identity headers | `X-Tenant-*`, `X-User-*`, `X-Org-*`: stripped from client requests and set only by the gateway's `TenantFilter` |
| Internal token | `X-Internal-Service-Token`: HMAC over request id, tenant and user (gateway) or tenant alone (service); see `contracts/internal-auth.md` |
| Coarse role | `platform_admin`, `tenant_admin` or `tenant_user`; the `role` claim, forwarded as `X-User-Role`, used by RLS and analytics scoping |
| Permission | fine-grained right such as `admin.tenants.settings:rw` that a coarse role expands to (`GROUP_ROLES`); `X-User-Roles` and OPA's `input.user.roles` |
| Tenant scope | the rule that a request may name only the caller's own tenant unless the caller is a platform admin |
| Project grant | Zitadel's share of the DocIntel project with a tenant's organisation; it limits which role keys users of that organisation can be granted |
| Instance member | a Zitadel user holding an `IAM_*` role on the whole instance, so its permissions apply in every organisation, including ones created later; both DocIntel machine accounts are instance members |
| PAT | Zitadel personal access token: a long-lived, opaque bearer token of a machine user, usable against the Zitadel API but not at the gateway, which accepts only JWTs |
| Org-id reservation | the Zitadel org id admin-service picks for a tenant and stores before creating the org (`admin.tenant_zitadel_orgs`); the proof that an org of the tenant's name is the tenant's |

## 11. Changelog

- **PR-01 (2026-10-04):**
  - MinIO replaced by an S3-API object store with VersityGW bundled (ADR-0001).
  - AWS SDK v2 / boto3 adapters; contract renames `minioPath` → `objectPath` and
    `minio_done` → `object_store_done`.
  - Langfuse bucket bootstrap; xattr-preserving backups.
  - Docs bootstrap: ADR folder, contracts, versions, this file.
  - rag-service pins its Postgres driver to psycopg2. Python images now build from `uv.lock`
    (ADR-0002), with CI `python-locks`.
- **PR #6 — CI green (2026-10-11):**
  - api-gateway tests run through the production JWT chain and route table (signed tokens, JWKS
    and OPA on WireMock, Redis on Testcontainers). The gateway now rejects a JWT without
    `tenant_id` (403 `TENANT_CLAIM_MISSING`) and strips client-supplied identity headers.
    `INTERNAL_GATEWAY_SECRET` is read through `@Value`.
  - rag-service passes ruff and strict mypy. The Qdrant tests use a real Qdrant, and
    `test_imports.py` guards module imports.
  - The web UI e2e suite was rewritten around a fake IdP and gateway, with an axe gate; a11y
    defects axe found are fixed.
  - Every CI job has a timeout. `check-object-store-pin.sh` became `check-image-pins.sh`, which
    also pins Qdrant.
  - ingestion-service's three failing tests are fixed.
  - `rag-service.yml` now builds its image with the repo root as the build context.
- **PR #5 — scripts and the crypto-question incident (2026-10-11):**
  - Scripts:
    - one shared menu library (`scripts/lib/menu.sh`) for docintel.sh, logs.sh, test.sh and
      build.sh, fixing crashes on ↓/Esc under bash 5;
    - docintel.sh returns to its menu after in-process actions, and sub-pickers can be cancelled;
    - logs.sh "Clear logs" keeps the compose chain;
    - test.sh reports per-suite results, finds a JDK 21 and covers every service;
    - Seed Data uses data-loader; start.sh finds `lmforge` in `~/.local/bin`;
    - new CI job `scripts`.
  - Reranker and relevance gate:
    - the gate applies only to reranker probabilities;
    - the LMForge rerank contract is required (`score_type: "probability"`; error codes map
      to degraded);
    - `rag_min_relevance_score` 0.55 → 0.70, recalibrated on llama.cpp and oMLX
      (`docs/contracts/reranker.md`);
    - tau applies to the top chunk, with a new `rag_min_context_score` (0.20) floor for
      supporting chunks.
  - Generation prompt: partial answers (what the context covers and lacks) instead of refusing;
    the refusal is the whole reply, and a refusal appended to an answer is dropped from the
    stream.
  - Harness: abstention judged from the opening sentence.
  - document-service's cleanup-job start and cancel tests hold the job active instead of racing it.
- **PR #8 — Playwright for the Ubuntu 26.04 runner (2026-12-16):** `@playwright/test`
  1.58.0 → 1.66.0, pinned exactly; the Web UI job had failed on `main` at browser install.
- **PR #9 — memory limits (2026-12-16):**
  - Memory limits on every long-running service, sized from measured peaks; JVM heaps follow
    their limit; the clickhouse limit raised from 1G (it peaked at 1.0 GB).
  - ClickHouse's own system log tables disabled or given a seven-day TTL
    (`config/clickhouse/system-logs.xml`).
- **PR #10 — trust boundary (2026-12-16):**
  - Gateway: every client-supplied `X-User-*`, `X-Tenant-*`, `X-Org-*` and `X-Internal-*` header is
    removed; `X-User-Role` is set from the token's `role` claim; a client `X-Request-Id` is kept
    only in the shape `[A-Za-z0-9._-]{1,64}`.
  - document-service, admin-service, data-loader, analytics-service-py and rag-service's
    `/internal/*` routes refuse any request without a valid internal token; a bare `X-User-Id`
    no longer passes. Verifiers refuse `:` in a signed field. One shared Python verifier
    (`docintel_common.internal_auth.verify_request_token`).
  - data-loader and analytics take the tenant only from the signed header; analytics gives
    unfiltered aggregates only to `platform_admin`, and `default` is an ordinary tenant id.
  - Behaviour change: platform admins now reach backends as `platform_admin`, so row-level
    security no longer scopes them to their own tenant and admin stats and analytics are global
    for them.
  - Fixed on the way: document-service's tenant vector deletion was refused by ingestion-service;
    admin-service's conversation purge was refused by rag-service.
  - Qdrant and data-loader host ports bind to loopback by default (`DATA_PLANE_BIND`).
  - Contract: [internal-auth](../contracts/internal-auth.md).
- **PR #11 — admin authorisation (2026-12-16):**
  - A tenant admin can no longer read or change another tenant: OPA compares the tenant in the
    path with the caller's tenant for `/api/v1/tenants/{tenant}/...` and
    `/api/v1/admin/cache/clear/{tenant}`, and admin-service repeats the check
    (`TenantScopeInterceptor`). Clearing every tenant's cache needs `admin:rw`.
  - Role assignment follows `RoleAssignmentPolicy`: only a platform admin grants or removes
    `platform_admin`; a tenant admin manages `tenant_admin` and `tenant_user` in the own tenant.
  - A role change that Zitadel does not complete answers 502 instead of 200. With the
    provisioned read-only service account every permitted role change currently ends there
    (§8, open decisions).
  - New error codes: `TENANT_SCOPE_VIOLATION`, `ROLE_ASSIGNMENT_FORBIDDEN`, `UNKNOWN_ROLE`,
    `MALFORMED_REQUEST`, `IDENTITY_PROVIDER_ERROR`, `TENANT_ORG_NOT_FOUND`,
    `TENANT_USER_NOT_FOUND`.
  - The gateway's OPA decision cache keeps the tenant path segment in its key.
  - CI runs the OPA policy tests (`opa-policies`); the OPA image is pinned.
  - Contract: [admin-authorisation](../contracts/admin-authorisation.md).
- **PR #12 — README rewrite (2026-12-16):**
  - `README.md` describes the system as built: architecture, first run, the five-minute demo,
    demo accounts, tests, and known limitations taken from the open decisions in §8.
  - §1 names `setup-lmforge.sh`, the default engine's setup script.
- **PR #13 — gateway edge (2026-12-16):**
  - The gateway checks `iss` and `aud` (the Zitadel project id) besides signature and expiry, with
    one decoder; `exp` is required; blank settings stop startup. The verification cache follows
    an injected clock. An unreachable JWKS answers 503 `SERVICE_UNAVAILABLE` instead of 500.
  - The `dev` permit-all chain and the default-tenant fallback are removed: one security chain
    for every profile.
  - Connect and response timeouts on every proxied call (longer for query, upload, delete-all,
    tenant creation and deletion; no header bound for SSE) and a circuit breaker per backend
    (`host:port`); response timeouts of POST, PUT and PATCH do not count against it. New codes
    `UPSTREAM_TIMEOUT` (504) and `UPSTREAM_UNAVAILABLE` (503), given only to failures of the
    proxied call itself.
  - `X-Request-Id` is chosen before the security chain; every error envelope carries it, equal to
    the response header and to the id signed for the backend.
  - Actuator moved to the unpublished management port, fixed at 9080; Prometheus scrapes it there,
    so the `api-gateway` target is up. The public health check is `GET /health` on 8080, now
    open, and every script polls it.
  - The route table exists once, in `application.yml`; the docker profile result is unchanged
    apart from the timeouts.
  - The integration harness asks Zitadel for the project audience scope.
  - Contract: [gateway-errors](../contracts/gateway-errors.md).
- **PR #14 — Zitadel accounts (2026-12-16):**
  - admin-service calls Zitadel as its own machine account, `docintel-admin-writer`
    (`IAM_ORG_MANAGER`); role changes, tenant org creation, project grants and org deactivation
    no longer end in 403 from Zitadel. docintel-actions keeps the read-only `docintel-admin-sa`.
  - `config/zitadel/generated.env` holds only ids; the PATs and the actions signing key moved to
    `actions.env` and `admin-service.env`, each loaded by one container, all mode 600. api-gateway
    and web-ui no longer receive any Zitadel secret. Terraform outputs renamed to
    `actions_viewer_pat` and `admin_writer_pat`.
  - start.sh recreates docintel-actions with `up -d` after writing its env file (`restart` kept
    the old environment); every script that runs compose stubs missing env files first and strips
    secrets from an old `generated.env`.
  - docintel-actions caches a user's grants for 30 s instead of 15 minutes and no longer caches
    a failed lookup, so a role change shows in the next token (`test_actions_grant_cache.py`).
  - Tenant create, tenant delete and the user list answer 502 `IDENTITY_PROVIDER_ERROR` on a
    Zitadel failure instead of 200.
  - Tenant creation uses only an org admin-service created with the id it reserved
    (`admin.tenant_zitadel_orgs`, Flyway V7); any other org of the tenant's name, or a deactivated
    one, is 409 `TENANT_ORG_CONFLICT` (was: an active one was adopted and granted the project, an
    inactive one 502). An existing tenant id is 409 `TENANT_ALREADY_EXISTS` (was 500).
    `createTenant` no longer holds a transaction across its remote calls.
  - Tenant deletion refuses `default` (409 `TENANT_PROTECTED`) and an unknown tenant (404
    `TENANT_NOT_FOUND`) before any remote call, and never deactivates the project's owner org or
    an org without the project grant (409 `TENANT_ORG_PROTECTED`). It retires the tenant id
    (`deleted_at`, Flyway V8); creating a tenant with a retired id is 409 `TENANT_ID_RETIRED` (was:
    the reservation was deleted and the id could be reused, inheriting rows written by the old
    tenant's still-valid tokens). The `TENANT_ORG_CONFLICT` message no longer advises removing
    the org.
  - The user list pages through Zitadel's user search until a short page (was: first page only),
    and lists a user without an active DocIntel grant with `role` `""` (was: `tenant_user`).
  - docintel-actions counts only active grants on the DocIntel project (`ZITADEL_PROJECT_ID`, new
    in `actions.env`; a deactivated grant found by the API search counted before), treats resets
    and truncated responses as a failed lookup, and evicts expired cache entries. A role change on
    a deactivated grant is 409 `ROLE_GRANT_INACTIVE` (was: 200 with the grant still inactive).
  - Public org registration and user self-registration are off; `docintel-admin-sa` lost its
    unused `platform_admin` project grant.
  - start.sh refuses identity values compose would misread, and writes the actions signing key
    mode 600; OpenTofu state is created mode 600, and existing state and `admin.pat` are narrowed
    to 600 (were 644); `backup.sh` stubs missing env files like the other scripts.
  - CI `scripts` job runs `test_compose_env_files.py`, `test_actions_grant_cache.py`,
    `test_actions_project_filter.py`, `test_zitadel_env_files.bats` and
    `test_secret_file_modes.bats`; the integration workflow
    stubs the env files before compose.
  - admin-service migrates its schema on every start (was: only when `spring.flyway.enabled`,
    which every profile sets false, so no admin migration had ever run). Flyway baselines
    init.sql's admin schema at V6 and applies V7; init.sql's admin tables are frozen and
    `config/postgres/migrations/` takes no new files. V7 narrows the runtime role to SELECT,
    INSERT, DELETE; V8 then trades DELETE for UPDATE of `deleted_at`. CI job
    `postgres-init-copies` keeps the module's copies of every top-level init file equal.
