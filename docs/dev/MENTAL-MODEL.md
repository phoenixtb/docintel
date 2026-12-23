# DocIntel — maintainer mental model

What a developer or agent joining today needs in order to work on the repo without asking. README
is for users. This file is for maintainers. Coverage grows capability by capability: sections cover
what has been documented so far, and §8 lists the gaps.

## Sections

Sections 1, 2, 8 and 11 are in this file. The others each have their own file, numbered as below;
`§N` anywhere in the repository means section N of this outline.

| § | Section | File | Holds |
|---|---|---|---|
| 1 | Start here | this file | |
| 2 | System map | this file | |
| 3 | Cross-cutting mechanisms | [mental-model/mechanisms.md](mental-model/mechanisms.md) | object storage, messaging, config and secrets, logging, tracing, alerting, tenancy and internal auth, quotas, the gateway edge |
| 4 | Flows | [mental-model/flows.md](mental-model/flows.md) | one per capability: upload and ingestion, document status, document deletion, tenant bucket lifecycle |
| 5 | Data and contracts | [mental-model/data-and-contracts.md](mental-model/data-and-contracts.md) | tables, streams and schemas in brief, linking to the contracts |
| 6 | Recipes | [mental-model/recipes.md](mental-model/recipes.md) | checklists for adding an endpoint, a consumer, a migration, a test, a config knob |
| 7 | What proves what | [mental-model/what-proves-what.md](mental-model/what-proves-what.md) | claim → test name |
| 8 | Decisions index | this file | |
| 9 | Gotchas and runbook | [mental-model/gotchas-and-runbook.md](mental-model/gotchas-and-runbook.md) | framework traps and operational procedures |
| 10 | Glossary | [mental-model/glossary.md](mental-model/glossary.md) | domain and infrastructure terms |
| 11 | Changelog | this file | |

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
  GW -->|REST + signed identity| DOC[document-service]
  GW -->|REST/SSE| RAG[rag-service]
  GW -->|REST| DL[data-loader :8002]
  GW -->|REST| ADM[admin-service]
  GW -->|browser sessions| GR[(gateway-redis)]
  GW -->|sign-in, token renewal| ZI[Zitadel]
  DL -->|S3| OS[(object-store<br/>VersityGW)]
  DOC -->|S3| OS
  ADM -->|S3 buckets| OS
  ING[ingestion-service :8001] -->|S3 GET| OS
  DL -- files.available --> R[(Redis Streams)]
  R -- files.available --> DOC
  DOC -- documents.ready (outbox relay) --> R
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
  GW -.->|spans, OTLP/HTTP| TP[(Tempo)]
  DOC -.-> TP
  ADM -.-> TP
  RAG -.-> TP
  ING -.-> TP
  DL -.-> TP
```

Rule of thumb: **REST for questions and commands that need an answer now; streams for facts that
later stages react to.** Every hop into an object (upload, ingest, delete) carries the
`{bucket, objectPath}` pair defined in [contracts/object-storage.md](../contracts/object-storage.md).

| Folder | Holds |
|---|---|
| `services/` | one directory per deployable: Kotlin (`api-gateway`, `document-service`, `admin-service`), Python (`rag-service`, `ingestion-service`, `data-loader`, `analytics-service-py`), `web-ui` (SvelteKit) |
| `lib/docintel-common/` | shared Python mechanisms: messaging, errors, tracing, internal auth, object store |
| `lib/docintel-identity-kotlin/` | the identity code the Kotlin services share: tenant-id rule, identity-token verifier, service-token signer and verifier; a Gradle included build, no Spring |
| `config/` | Postgres init, Zitadel blueprints, OPA policies, Prometheus (rules and their tests), Alertmanager (and its start script), ntfy, Grafana, Tempo, the Qdrant storage guard |
| `scripts/` | setup/start/stop/cleanup/backup; `scripts/lib/` holds the sourced helpers |
| `terraform/` | the OpenTofu stack `start.sh` applies: `identity` (Zitadel orgs, project, users, application) |
| `tests/` | cross-service contract, e2e, integration and script (bats) tests |
| `docs/` | ADRs, contracts, versions, this file |

## 8. Decisions index

| Decision | Record |
|---|---|
| S3 API as the storage contract; VersityGW bundled; vendor names out of contracts | [ADR-0001](../adr/0001-object-storage-versitygw.md) |
| Python images install exactly `uv.lock`; torch family from the hardware index | [ADR-0002](../adr/0002-python-images-from-lockfiles.md) |
| The gateway signs the whole identity per request (ES256), for one backend, with a key only it holds; backends act on the verified identity only; a service caller has a tenant and no user, role or permission | [ADR-0003](../adr/0003-gateway-signed-identity.md), [contracts/internal-auth.md](../contracts/internal-auth.md) |
| Each calling service signs its service token with its own key (ES256, one backend as audience, 60 s); each backend lists the services it accepts, admin-service none; no shared secret | [ADR-0004](../adr/0004-per-service-keys.md), [contracts/internal-auth.md](../contracts/internal-auth.md) |
| Document status changes only through the lifecycle table, in the update's `WHERE`; schedulers claim rows with `SKIP LOCKED` and a lease instead of a lock library | [contracts/document-lifecycle.md](../contracts/document-lifecycle.md), §4 Document status, §3 Scheduling |
| Events leave document-service through an outbox table and a polling relay with an after-commit wake-up; at least once, no dead letter | [ADR-0005](../adr/0005-document-outbox-polling-relay.md), §3 Outbox |
| Unacknowledged stream entries are redelivered a bounded number of times, then moved to a dead-letter stream per stream (document-service: 5, with an inbox so an entry's effect happens once; ingestion-service: 3, reading only what it has slots for, heartbeat conditional on ownership, FAILED reported once) | [ADR-0006](../adr/0006-stream-redelivery-and-dead-letter.md), §3 Messaging |
| Every pipeline event has an envelope beside its payload (version, event id, time, `traceparent`); an ingestion result names the run it answers (new when a document is started, restarted or reprocessed, kept when the sweeper queues an unfinished one again) and applies to that run only; `documents.ready` is a work queue whose entries are deleted when acknowledged | [ADR-0007](../adr/0007-event-envelope-and-attempt-identity.md), [contracts/events.md](../contracts/events.md#envelope), §3 Messaging |
| admin-service writes to Zitadel with its own account (`IAM_ORG_MANAGER`); docintel-actions keeps the read-only one; each container loads only its env file | [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#identity-provider-accounts), §3 Config and secrets |
| A tenant's org is the one created with the org id admin-service reserved for it; any other org of that name is refused; public org and user sign-up are off | [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#tenant-lifecycle-and-user-list), §3 Tenancy and internal auth |
| Token roles come only from active grants on the DocIntel project; a role change on a deactivated grant is refused, not reactivated | `config/zitadel/actions-v2/main.py` docstring, [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#token-roles), §3 Tenancy and internal auth |
| A tenant's Qdrant collection has one schema, is created by ingestion-service only, and is checked by every service that opens it; one that differs is refused, never repaired in place | [ADR-0008](../adr/0008-one-vector-schema-one-creator.md), [contracts/vector-store.md](../contracts/vector-store.md), §3 Vector store |
| A deleted tenant's id is retired, never reused | [contracts/admin-authorisation.md](../contracts/admin-authorisation.md#tenant-lifecycle-and-user-list), `V8__retire_deleted_tenant_ids.sql`, §3 Tenancy and internal auth |
| A Redis outage costs a request a bounded wait at the gateway: rate limits and quotas let it through uncounted; access rules (token, OPA) still fail closed | [ADR-0012](../adr/0012-redis-outage-at-the-gateway.md) |
| Quota limits are published by admin-service to Redis (on change, every 5 min, 15 min TTL); a missing limit is no limit; queries are counted per UTC day by the gateway in one script and refunded unless answered; documents are counted by document-service at upload under a per-tenant advisory lock, refused with 403 | [ADR-0017](../adr/0017-quotas.md), [contracts/quotas.md](../contracts/quotas.md) |
| Every error response is an RFC 9457 problem document with `code` and `request_id`; `type` is the code as a URN; one switch, no period with both shapes | [ADR-0014](../adr/0014-problem-details.md) |
| Langfuse query traces use their own tracer provider and an explicit trace id derived from the request id; nothing of them reaches Tempo; SDK major follows the Langfuse server's | [ADR-0015](../adr/0015-langfuse-apart-from-request-traces.md) |
| Alerts are delivered to a bundled ntfy server (topic `docintel-alerts`, anonymous read, Alertmanager publishes with a generated token), critical ones with urgent priority; `ALERT_WEBHOOK_URL` replaces it and never receives its token | [ADR-0018](../adr/0018-alerts-to-ntfy.md) |
| Analytics keep what users typed and were answered for 90 days and the rows for 13 months (ClickHouse TTLs set at startup without waiting for the rewrite, retried and alerted when they cannot be set, both in `.env`); Langfuse, the stream and the answer cache are not covered | [ADR-0016](../adr/0016-analytics-retention.md) |
| Traces: OTLP over HTTP straight to one Tempo container shown in the existing Grafana; Micrometer Tracing in the Kotlin services; off unless switched on; no query strings in spans | [ADR-0013](../adr/0013-traces-to-tempo.md), §3 Tracing |
| A tenant's deletion is a recorded task with ordered, repeatable steps, retried without limit; nothing is removed until issued tokens have expired; the tenant row goes last. Creation stays one synchronous request | [ADR-0009](../adr/0009-tenant-deletion-task.md) |
| The gateway holds the browser's session: it is the OIDC client, tokens stay in a session store only it reaches (`gateway-redis`), the browser gets an HttpOnly cookie; a request is authenticated by a bearer token or by the session's token, through the same checks | [ADR-0011](../adr/0011-browser-session-at-the-gateway.md), [contracts/browser-session.md](../contracts/browser-session.md), §3 Browser session at the gateway |
| A document's access list (classification, allowed roles, allowed users) is set at upload within the uploader's own reach, stored by document-service, carried in `documents.ready` and stamped on every chunk; the same content keeps its ACL. A query applies it in the Qdrant filter, in one OPA decision and on every cache hit; document-service on every read of a document | [ADR-0010](../adr/0010-document-access-control.md), [contracts/document-acl.md](../contracts/document-acl.md) |
| The escalation VLM stays `qwen2.5-vl:3b:4bit`: on the scans the router escalates it ties GLM-OCR and PaddleOCR-VL-1.8 (PaddleOCR-VL 3.5 times faster), so a switch does not pay; only Qwen reads chart values, and only with greedy sampling; Granite Docling V2 is not servable on this stack; candidates are measured with `vlm_trial.py`, then the retrieval check | [ADR-0019](../adr/0019-escalation-vlm.md) |

Open decisions:
- **The escalation VLM on the Ubuntu box.** ADR-0019 measured MLX on an Apple M3 Pro only;
  LMForge serves GGUF through llama.cpp on Linux, with unmeasured speed, memory and output.
- **Question and answer text outside analytics' ClickHouse tables.** Langfuse keeps it forever
  (its open-source edition has no retention); the `analytics.query` stream keeps the last ~100 000
  questions whatever their age; the answer cache keeps entries until invalidated. Options are in
  ADR-0016.
- **Tests do not run the Flyway schema.** document-service tests use Hibernate `create-drop`, so
  row-level security, foreign keys and check constraints are absent there; constraint-name
  mappings are proven against a constructed exception, not the database.
- **Shared Kotlin error module.** `error/Problems.kt` is copied in the three Kotlin services
  (two servlet copies, one reactive); the catalogue of codes lives only in `docs/contracts/`.
- **Shared Kotlin config.** `ObjectStoreProperties`/`ObjectStoreConfig` are duplicated in
  document-service and admin-service; whether they move to a shared module, as identity did
  (`lib/docintel-identity-kotlin`), is not decided.
- **Colour contrast.** The glass theme's muted text fails WCAG AA contrast on every page; the
  e2e axe gate excludes only that rule until the palette is revisited.
- **Shared stores and published ports cross the network groups.** Zitadel, Langfuse and the
  Postgres exporter connect to PostgreSQL as the superuser; Langfuse shares
  analytics-service's ClickHouse user; Langfuse holds the object store's root keys; and on Docker
  Desktop and OrbStack any container reaches the loopback-published development ports through the
  host (§3 Config and secrets). A role and credentials per consumer, and whether the development
  ports stay published, are undecided.
- **Dev passwords on a fresh install.** Setup generates the identity key pair, the service key pairs, the Qdrant API key, the Langfuse Redis password and project keys, the password of Grafana's ClickHouse user, the ntfy alert token, and the Zitadel master key; database, DocIntel's Redis,
  ClickHouse, Grafana, the Langfuse login and the Zitadel admin passwords are the values in `.env.example`. The Zitadel console is published beyond loopback.
  Generating every secret at setup, and how demo users then get their passwords, is undecided.
- **A trusted service may call any route of its callee.** A backend checks which service signed
  a service token, not which operation that service needs: `data-loader`'s key reaches
  document-service's delete-all, which only admin-service uses. The per-operation role check is
  OPA's at the gateway, which a service call does not pass. Narrowing each caller to its routes
  is undecided ([ADR-0004](../adr/0004-per-service-keys.md), "Not decided here").
- **Known vulnerable dependencies and Spring Boot 4.** `.trivyignore.yaml` lists the HIGH and
  CRITICAL findings the vulnerability gate still lets through, each expiring on 2027-01-31.
  JVM services: Spring Boot 3.5.16 is the last release of its line, so what it manages no
  longer follows upstream fixes. Tomcat, Netty, Jackson, the PostgreSQL driver, HttpCore and
  Bouncy Castle are therefore pinned to their current patch releases in each build file
  (`docs/versions.md`) and have to be moved by hand; three critical Spring WebFlux/MVC findings
  are fixed only in Spring Framework 7. Moving to Spring Boot 4 is undecided.
  Python: fsspec in rag-service and data-loader, held by `datasets`; `wheel` and
  `jaraco.context` as the Python base image ships them (not in any lock). Web UI: one SvelteKit finding fixed only in SvelteKit 3, which
  concerns the SvelteKit server the static build does not run.
  Images: three Alpine findings (busybox, SQLite) whose fixes the release's package index does
  not offer yet.
- **Where the gateway's private key lives outside development.** It is a line in `.env` and an
  environment variable of the gateway container. A mounted file or a secret manager is undecided.
- **Conversation ownership is enforced in rag-service code only.** The row-level-security
  policies on `conversations` match the tenant, not the user; a user-level policy needs a
  migration path that rag-service does not have.
- **Breaker scope: per backend, not per tenant** (accepted for now). A response timeout counts only
  for requests without a body, so slow uploads cannot open a breaker; one tenant's stalling
  GETs still open it for every tenant of that backend for 15 s. A per-tenant bulkhead or
  tenant-keyed breaker would remove that and is undecided.
- **Requests of a tenant being deleted.** For the 16-minute quiet period a `DELETING`
  tenant's users with a valid token still read and write; the gateway holds no tenant state
  to refuse them with. Refusing earlier needs a revocation list at the gateway.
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
- **A query string can still reach the gateway's log in two cases.** An error raised once the
  response has started cannot be answered, and an error whose problem document cannot be
  written (the session save failing while it is committed) is not answered either; Spring's
  own last-resort line for both names the request URI with its query string. Closing it means
  replacing or silencing that logger (`HttpWebHandlerAdapter`).
- **A backend lost after its headers and before any body is a 500, not a 502.** At that point
  the error cannot be told from a failure of the session save to Redis, which happens in the
  same commit, and backend headers already copied stay on the 500. Marking the error where
  the backend's body is read (a response decorator ahead of the write filter) would make it
  `UPSTREAM_CONNECTION_LOST`.
- **Log storage.** Compose keeps logs only in Docker's per-container buffers.
  analytics-service's lines carry no request id.
- **Layering of the Kotlin backends.** The packages are `controller`, `service`, `repository`,
  `entity`, `domain`, `dto`, `messaging`, `scheduler`, `sse`, `tenant`, `filter`, `error`,
  `config`, not the `api → application → domain ← infrastructure` of the conventions.
  `ArchitectureTest` asserts the directions the code holds and no more. Not held, and not
  asserted:

  | Where | What |
  |---|---|
  | document-service | cycles: `domain` ↔ `entity` (the status enum), `service` ↔ `messaging`, `service` ↔ `sse`, `config` ↔ `messaging` |
  | document-service | `scheduler` and `messaging` use repositories and entities directly, past `service`; `dto` uses `entity`; a controller sees an entity type |
  | admin-service | `repository` uses `dto` (HTTP request and response types); `scheduler` uses `repository`; `service` returns `dto` types |
  | both | no rule that packages are free of cycles |

  Moving to the conventional layout is a refactoring of its own.
- **Watching the alert path itself.** Alerts go to the bundled ntfy server (ADR-0018); nothing
  alerts when Alertmanager or ntfy cannot deliver (a dead-man's switch), and on-call routing
  beyond one topic is undecided.
- **Who may read the trace store outside development, and the sampling rate there.** Spans
  carry tenant and document ids in paths. analytics-service is traced but, with no request-id
  middleware, still logs no `requestId`.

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
- **PR #15 — mental model split (2026-12-16):**
  - Sections 3, 4, 5, 6, 7, 9 and 10 moved, unchanged, to `docs/dev/mental-model/<area>.md`; this
    file keeps §1, §2, §8, §11 and a table of where each section lives. §3 and §9 had each
    passed 150 lines.
- **PR #16 — service-side authorisation (2026-12-16):**
  - Backends record the caller kind (GATEWAY or SERVICE) from the token form that verified, and
    refuse a verified request without a tenant (403 `TENANT_IDENTITY_MISSING`); no code path
    substitutes tenant `default`. Kotlin authentication now runs strictly before the tenant
    context (both filters had the same order).
  - admin-service: `@PlatformOnly` handlers need a platform admin (403
    `PLATFORM_ADMIN_REQUIRED`); platform model-profile update and delete no longer reach tenant
    rows; cache stats are scoped to the caller's tenant and lose the constant `hitRate`.
  - rag-service: tenant-path routes compare the path with the signed tenant; `/models` needs the
    token; row-level-security variables are bound from the verified identity, not in middleware;
    conversations are matched on tenant and signed user everywhere (404 for anyone else).
  - analytics stores events under the signed user; ingestion drops the `default` bypass on
    vector deletion and a stream message without a tenant; the Zitadel action emits no
    `tenant_id` for an org without a name.
  - Contracts: [internal-auth](../contracts/internal-auth.md) (Caller kind),
    [admin-authorisation](../contracts/admin-authorisation.md) (backend checks, error codes).
- **PR #17 — network exposure (2026-12-16):**
  - Langfuse, Grafana, Prometheus, the Zitadel API, the object store and ingestion-service now
    publish on `DATA_PLANE_BIND` (loopback by default), like Qdrant and data-loader already did.
    Only the gateway, the web UI and the Zitadel proxy publish on every interface.
  - Every secret in the compose files is required (`${NAME:?…}`); the built-in defaults for the
    Zitadel master key, database and admin passwords, Grafana, ClickHouse's healthcheck and the
    empty internal gateway secret are gone. `.env.example` still carries the dev values.
  - The integration workflow creates `.env` from `.env.example` before `docker compose`.
  - `cleanup.sh` refuses to remove anything when compose cannot load the project; setup no
    longer replaces the placeholder Zitadel master key of an installation that already has
    identity state.
- **PR #18 — Qdrant API key (2026-12-16):**
  - Qdrant requires an API key (`QDRANT_API_KEY`, generated by setup); a call without it is 401,
    health probes excepted. admin-service, document-service, rag-service, ingestion-service, the
    `infra` tofu stack, `start.sh`, `backup.sh` and the Prometheus scrape send it.
  - admin-service and document-service validate `qdrant.url` and `qdrant.api-key` at startup
    (`QdrantProperties`); document-service's Qdrant client gained connect and read timeouts.
  - Fixed on the way: ingestion-service passed the key to the Haystack store as a string, which
    the store cannot use; it never showed because no key was ever set.
  - `backup.sh` stops with an error when it cannot list Qdrant's collections (was: skipped the
    vectors and reported success). The unused `config/qdrant/init-collections.sh` and its mount
    over Qdrant's config directory are gone.
  - An installation from before this change needs setup run once to generate the key.
- **PR #19 — network segmentation (2026-12-16):**
  - The single compose network is split into `edge`, `backend`, `identity`, `langfuse` and
    `monitoring`; a service joins only the groups it talks to. Shared stores and published
    ports still connect the groups (§3 Config and secrets, open decisions).
  - Langfuse uses a Redis of its own (`langfuse-redis`, `LANGFUSE_REDIS_PASSWORD`, generated by
    setup) and no longer holds the password of DocIntel's Redis. An installation from before
    this change needs setup run once.
  - The Redis healthcheck authenticates and checks the reply (was: healthy whatever happened).
    The ClickHouse healthcheck no longer has the password written into it.
  - The Traefik network hint, which named a network that did not exist, is removed.
- **PR #20 — gateway-signed identity (2026-12-16):**
  - The gateway signs an identity token per forwarded request (`X-Internal-Identity`, ES256,
    one backend as audience, 60 s) with a private key only it holds, and no longer sends or
    holds the HMAC secret. Every route declares its audience.
  - Backends authenticate by that token or by the service token and take tenant, user, role,
    permissions and clearance from the verified caller only; identity headers on a request are
    no longer read. The gateway-form HMAC is accepted nowhere. A service caller is the least
    privileged caller of its tenant, with no user.
  - Closed by this: a holder of one valid internal token could become `platform_admin` with a
    header; any backend could mint a gateway token; tokens never expired and were valid at
    every backend.
  - admin-service answers a user route called without a user with 403 `USER_IDENTITY_MISSING`
    (was 500). Log context carries tenant and user only once verified.
  - New: `INTERNAL_IDENTITY_PRIVATE_KEY`, `INTERNAL_IDENTITY_PUBLIC_KEYS` (setup generates them;
    an installation from before this change needs setup run once), `nimbus-jose-jwt` in the two
    Kotlin backends, `pyjwt[crypto]` in `docintel-common`, shared test vectors with a CI copy
    check, ADR-0003.
- **PR #21 — per-service keys (2026-12-16):**
  - The service token is a JWS signed by the calling service with its own key
    (`X-Internal-Service-Token`, ES256, issuer = caller, one backend as audience, tenant as a
    claim, 60 s). Each backend lists the issuers it accepts; admin-service lists none and now
    refuses every service token. rag-service's tenant-conversation delete accepts admin-service
    only.
  - `INTERNAL_GATEWAY_SECRET` and the HMAC are removed from code, compose, setup and CI.
    `X-Tenant-Id` on a service call is no longer read.
  - Closed by this: any backend, or a reader of one backend's environment, could act as a
    service for any tenant at every backend, with a token that never expired.
  - `scripts/seed-data.sh` and `tests/integration` sign as `operator` with
    `scripts/lib/service_token.py`.
  - New: `SERVICE_KEY_<NAME>` / `SERVICE_PUBKEYS_<NAME>` in `.env` (setup generates them; an
    installation from before this change needs setup run once), `INTERNAL_SERVICE_PUBLIC_KEYS`
    and `INTERNAL_SERVICE_PRIVATE_KEY` per container, service-token vectors, ADR-0004.
- **PR #22 — document state machine (2026-12-16):**
  - Document status moves go through `DocumentLifecycle` and guarded updates; uploads and deletes
    lock the row; documents carry a version; a new document always INSERTs.
  - Closed by this: a late PROCESSING or `ingestion.complete` revived a deleted document;
    delete-all marked nothing (a `suspend` function lost the tenant thread-local); two replicas
    could queue or delete the same row; a stuck document was re-queued for ever and a long
    ingestion was queued twice; an unknown tenant or data source was a 500.
  - The stale-document sweeper and the deletion worker claim with `SKIP LOCKED`; deletion tasks
    have a lease; progress events are the ingestion heartbeat; after
    `docintel.ingestion.max-attempts` queueings a document is `FAILED`.
  - A from-path registration that names another tenant's content hash is 409
    `DOCUMENT_CONFLICT`; it used to be merged onto that tenant's row.
  - `POST /documents/{id}/reprocess` is an explicit move (COMPLETED/FAILED → PENDING, attempts
    reset) and 404 for an unknown document.
  - New: Flyway V7 and V8 (drops the `documents_updated_at` trigger), `docintel.ingestion.*`, `spring.task.scheduling.pool.size`, error codes
    `TENANT_NOT_FOUND`, `DATA_SOURCE_NOT_FOUND`, `DOCUMENT_NOT_FOUND`, `DOCUMENT_CONFLICT`,
    [contracts/document-lifecycle.md](../contracts/document-lifecycle.md). All time in
    document-service comes from the injected `Clock`.
- **PR #23 — completion after a reported failure (2026-12-16):**
  - `FAILED → COMPLETED` is an allowed move. PR #22 refused it, so a document whose ingestion
    failed once and succeeded on stream redelivery stayed FAILED although indexed.
  - A late FAILED still never undoes a COMPLETED, and nothing moves a DELETING document.
- **PR #24 — outbox for `documents.ready`, upload PUT out of the transaction (2026-12-16):**
  - Queueing a document (status PROCESSING + `documents.ready`) is one transaction; `OutboxRelay`
    publishes afterwards. Application code no longer publishes to Redis.
  - An upload stores the file before, not inside, the transaction, and answers with the document
    PROCESSING. The controller's background coroutine is gone.
  - Closed by this: a document registered but never announced until the 10-minute sweep; every
    upload failing while Redis is down; a database transaction and row lock held across the PUT.
  - `spring.data.redis` in document-service's base `application.yml` sat under `server:` and was
    never read; it is under `spring:` now, which is what makes the timeout apply.
  - New: Flyway V9 `document_outbox`, `docintel.outbox.*`, Redis command timeout 5 s, metrics
    `docintel.outbox.pending`, `docintel.outbox.oldest.age.seconds` and
    `docintel.outbox.publish.failures`, ADR-0005.
- **PR #25 — redelivery and dead letters for document-service's stream consumers (2026-12-16):**
  - `PendingEntryReclaimer` claims entries left unacknowledged for 60 s and gives them to their
    listener again; after 5 deliveries they go to `<stream>.dlq`. Before, an unacknowledged
    entry stayed in the pending list for ever.
  - An unreadable `files.available` or `ingestion.complete` payload is dead-lettered instead of
    logged and acknowledged.
  - `StreamInbox` records each processed entry in the transaction of its effect; a repeat is
    acknowledged without the effect. The listener container reads ten entries at a time.
  - Stale `documents.progress` entries are dropped, not replayed.
  - New: Flyway V10 `stream_inbox`; `messaging.streams.*` as typed properties
    (`redeliver-after`, `max-deliveries`, `reclaim-interval`, `reclaim-batch-size`,
    `read-batch-size`, `dead-letter-max-length`, `inbox-retention`), counter
    `docintel.stream.dead_lettered`, ADR-0006, the dead-letter section of
    [contracts/events.md](../contracts/events.md).
- **PR #26 — Python stream consumers: backpressure, one FAILED per document, dead letters (2026-12-16):**
  - ingestion-service reads only what it has free slots for and heartbeats the entries in
    flight; a burst no longer has queued entries claimed and ingested twice. The no-op
    per-tenant round-robin is gone; entries are taken in stream order.
  - A failed ingestion is retried silently (three deliveries); `FAILED` is published once, with
    the entry moved to `documents.ready.dlq`.
  - `docintel_common.messaging`: `read`, `heartbeat`, `dead_letter`, `forget_idle_consumers`,
    `consumer_name`; `claim_idle` keeps its cursor; `claim_idle` and `delivery_count` raise
    instead of hiding a Redis error; malformed entries are dead-lettered, not dropped.
  - The heartbeat refreshes only entries the instance still owns; one that lost an entry
    reports nothing. A retry is announced as progress, so the sweeper does not queue the
    document again meanwhile. A document running past `STREAM_DOCUMENT_DEADLINE_S` loses its
    heartbeat. The Redis client has socket timeouts.
  - Consumer names carry the host (ingestion, analytics). `files.available`,
    `ingestion.complete` and `documents.progress` are trimmed by their publishers.
  - New settings: `STREAM_MAX_DELIVERIES`, `STREAM_HEARTBEAT_S`, `STREAM_CLAIM_IDLE_S`,
    `STREAM_CLAIM_EVERY_S`, `STREAM_DOCUMENT_DEADLINE_S` (ingestion-service). ADR-0006 extended; events contract updated.
- **PR #27 — event envelope, attempt identity, bounded `documents.ready` (2026-12-17):**
  - Pipeline entries carry `v`, `id`, `occurredAt` and `traceparent` beside `payload`. A
    consumer dead-letters a version it does not know; document-service's inbox keys on the
    event id, so a repeated publish of `files.available` or `ingestion.complete` is applied
    once.
  - Every run of a document (upload, re-upload, reprocess of a finished one) has an `attemptId`
    (`documents.ready` → `ingestion.complete`, `documents.ingest_attempt_id`); a re-queue of
    an unfinished document keeps it, and the sweeper's give-up names the run it gave up on. The result of an earlier run is ignored. Before, it completed or failed
    the document and discarded the new run's waiting event.
  - ingestion-service deletes a `documents.ready` entry when it acknowledges it; the
    publisher caps the stream at 50 000. Before, the stream grew without bound.
  - The trace id of the entry being handled is in document-service's log lines (`traceId`)
    and in ingestion-service's processing line.
  - New: Flyway V11 (`documents.ingest_attempt_id`, `document_outbox.traceparent`),
    `messaging.streams.documents-ready-max-length`, alert `RedisMemoryHigh`, ADR-0007.
- **PR #28 — CI resolves Kotlin dependencies from a cache (2026-12-18):** `actions/setup-java`
  caches the Gradle home per service; the only step that needs Maven Central (`Resolve
  dependencies`) is retried, a compile or test failure never is.
- **PR #29 — a reprocess always starts a new run (2026-12-19):**
  - `POST /documents/{id}/reprocess` of a PENDING or PROCESSING document starts a new run
    (new `attemptId`, attempts reset, the requested domain hint). Before, it queued the run in
    progress again, and the first result, from the earlier hint, finished the document.
    The earlier run is not stopped; its result does not change the status. ADR-0007 decision 5 amended.
  - The hint of a reprocess is stored in `metadata.domain_hint`; the sweeper passes no hint and
    `processDocument` reads the stored one after the move. Before, the sweeper used the hint
    it saw when it claimed the document.
- **PR #30 — one vector schema, one creator (2026-12-19):**
  - The tenant collection's schema is a contract and one module (`docintel_common.vector_store`).
    ingestion-service creates the collection; rag-service only checks it and treats a missing
    one as "no documents"; admin-service no longer creates one. Before, each of the three
    created it with its own schema, two of them without the IDF modifier BM25 needs.
  - A collection that differs is refused: the document ends `FAILED` with the differences,
    the query fails. New operator command `python -m src.tools.vector_schema check|recreate`.
  - `response_cache` is created with the configured size (was 768 in code) and replaced when
    the size differs. `QDRANT_QUANTIZATION` (rag-service) and `qdrant.embedding-dim`
    (admin-service) are gone. ADR-0008, `docs/contracts/vector-store.md`.
  - admin-service's "clear all cache" deletes the cache's points; before, it dropped the
    collection and re-created it 768-d, which switched the cache off until rag-service restarted.
  - Deleting a document's vectors no longer opens (and so no longer creates) the tenant's collection.
- **PR #31 — the OpenTofu `infra` stack is gone (2026-12-19):** it created a shared `documents`
  collection nothing read and `response_cache`, which rag-service creates itself, by curl in
  `local-exec`. With it went `start.sh`'s provisioning phase (six phases now), the Qdrant
  volume fingerprint, the drift pre-check and the retired-MinIO state clean-up. Qdrant
  collections are created by the services that own them only.
- **PR #32 — upload metadata cannot replace a chunk's own keys (2026-12-19):** the metadata of
  an upload was merged over `tenant_id`, `document_id`, `filename`, `domain` and
  `document_type` of every chunk, so an uploader could attach chunks to another document. It now only adds keys (`chunk_meta`); `docs/contracts/vector-store.md` lists
  the payload keys and their owners.
- **PR #33 — a run owns its writes (2026-12-19):**
  - Chunk ids, vector points (`meta.attempt_id`) and the shard checkpoint are keyed by
    ingestion run. Before, a re-ingest with another domain left the earlier points, two PDFs
    with an identical page shared a point, and a reprocessed or deleted document's earlier run
    kept writing.
  - document-service accepts chunk writes only from the run the document waits for
    (`attemptId` required, 409 `INGEST_RUN_SUPERSEDED`, checked under the row lock) and
    answers `GET /internal/documents/{id}/ingest-runs/{attemptId}`.
  - ingestion-service does not start a superseded run, stops one at a refused write and
    removes its points; a finished run removes the points of earlier runs. A `documents.ready`
    entry without `attemptId` is dead-lettered.
  - `POST /ingest` on ingestion-service (off by default) is gone: it wrote without a run.
- **PR #34 — one rule for tenant ids (2026-12-19):**
  - A tenant id is 2 to 53 characters of lowercase letters, digits and hyphens, starting and
    ending with a letter or digit (`docs/contracts/tenant-id.md`). Before, creation accepted
    `_` and 64 characters: a tenant with a row and an organisation whose bucket could not exist.
  - Checked at creation (400 `VALIDATION_FAILED`), on the access token's `tenant_id` at the
    gateway (403 `TENANT_CLAIM_INVALID`; was forwarded verbatim) and on a cleanup's
    `targetTenantId` (400 `TENANT_ID_INVALID`).
  - admin-service answers a body that breaks a `@Valid` constraint with 400
    `VALIDATION_FAILED` (was 500).
- **PR #35 — analytics answers for one tenant (2026-12-19):**
  - analytics-service-py gains `GET /internal/analytics/tenant/stats` and
    `DELETE /internal/analytics/tenant`, for admin-service only. admin-service already called
    two routes of that purpose that did not exist: tenant usage showed zero queries and a
    deleted tenant's questions, answers and comments stayed in ClickHouse.
  - The removal queues `ALTER TABLE … DELETE` for every tenant table, then waits up to 8
    seconds for the mutations: 200 means no query reads the rows any more, 503
    `TENANT_REMOVAL_PENDING` means repeat.
  - analytics tests start a ClickHouse container; its tag is one of the pins
    `check-image-pins.sh` compares.
- **PR #36 — tenant deletion is a recorded task (2026-12-19):**
  - `DELETE /tenants/{id}` answers 202 and records the deletion; `TenantDeletionWorker` runs
    eight ordered steps with leases, unlimited retry with backoff, and a 16-minute wait after
    the organisation's deactivation. `GET /tenants/{id}/deletion` shows progress. ADR-0009.
  - Before, the request deleted the tenant row while documents were still being removed: the
    foreign keys from documents, chunks, data sources and conversations failed it (500) for
    any tenant with a document or a data source, after part of the data was already gone.
  - The bucket is emptied and removed (was kept when non-empty); the collection and cache
    removals report failures instead of logging them.
  - document-service gains `DELETE /internal/tenant-data` (admin-service only), which also
    removes the tenant's data sources. `tenants.status` (`ACTIVE`, `DELETING`), admin V9.
- **PR #37 — a query's outcome belongs to the request (2026-12-19):**
  - rag-service kept token counts, cost, trace id and rerank facts of "the last request" on the
    shared `RAGService`; concurrent queries read each other's, and a cache hit reported the
    previous query's cost. They now live in a `QueryOutcome` per request.
  - Error events and the `/query` 500 carried the exception text. They now carry a code and a
    fixed sentence ([contract](../contracts/query-errors.md)); on `/query` the envelope's
    `message` was the exception text and its `code` always `INTERNAL_ERROR`.
  - A cache hit or a failed stream no longer adds the previous query's tokens and cost to the
    Prometheus counters and the analytics event.
- **PR #38 — a failing LMForge costs a query a bounded wait (2026-12-19):**
  - Rerank: one 15 s deadline per call (was a 30 s timeout per phase), one jittered retry when
    the connection failed or LMForge answered 429/5xx, and a circuit breaker; new degraded
    reasons `circuit_open` and `invalid_response`.
  - Query embedding: 10 s per attempt and 1 retry instead of the library's 30 s and 5.
- **PR #39 — a document's access list is set at upload (2026-12-19):**
  - `POST /api/v1/documents` takes an `acl` field (classification, allowed roles, allowed users),
    checked against the uploader's signed identity; five new error codes; document responses
    show the ACL. document-service V12.
  - `documents.ready` carries the ACL and ingestion stamps it on the chunks (every chunk was
    `internal` and open before); an unreadable ACL fails the document.
  - Read paths still to follow: role and user lists in retrieval, document-service reads.
- **PR #40 — a query reads only what the caller's ACL allows (2026-12-19):**
  - Retrieval filters by the whole rule in Qdrant (was: role list compared with permissions, a
    user list alone left the document open, classification checked after the top k were cut).
  - OPA decides all chunks of a query in one request (`docintel.chunk.allowed`, was one request
    per chunk to `allow`); no decision is `ACCESS_CHECK_FAILED` (was: chunks silently dropped).
  - The response cache records the asker's role and clearance and the chunks' ACLs; it recorded
    neither before, so an answer built from a confidential document was served to every member
    of the tenant with `internal` clearance. Older entries are never served. A question with
    conversation history no longer uses the cache (its answer repeats earlier turns).
  - A caller without clearance reads nothing (was read as `internal`). Department, region and
    expiry removed from chunks, indexes, policy and `UserContext`.
  - Second E2E service account (`tenant_user`) and `tests/integration/run_acl_suite.py`.
  - Still to follow: document-service list, detail and chunks.
- **PR #41 — document-service shows a document only to its readers; the upload form sets the ACL (2026-12-19):**
  - List (and its total), detail, chunks, delete, reprocess and the status stream apply the ACL;
    an unreadable document is 404. They returned every document of the tenant before.
  - Uploading the bytes of a document the uploader may not read is 409 `ACL_CONFLICT` without
    the document (was 200 with it).
  - A service caller is listed no documents (no clearance).
  - A clean-up preview counts, and a clean-up job deletes, only what its caller may read
    (both took every document matching the filter before).
  - Delete and reprocess check the ACL on the locked row. An upload refused for its ACL
    stores no object.
  - The status stream ends a connection after `docintel.status-stream.max-age` (15 min); it
    was open until the client left.
  - Web UI: classification and "Admins only" on upload, a label on documents that are not
    internal and open, the server's reason shown for a refused upload.
- **PR #42 — the web UI treats answers as untrusted and is served with a Content-Security-Policy (2026-12-19):**
  - Answers: DOMPurify 3.3.1 → 3.5.1; `class`, `id`, `target`, `rel`, `data-ref` and `span` are
    no longer accepted from an answer; links are https or mailto only and show where they
    lead; citation badges are built by the app (`src/lib/markdown.ts`).
  - The app had no policy and nginx dropped its security headers on assets; now every response
    carries them (`csp.mjs`). The inline theme script became `static/theme.js`.
  - e2e tests run against `build/` with the production headers instead of `vite preview`.
  - Landing page copy named Ollama, Authentik, a Redis cache and nomic-embed; corrected.
  - README known limitations: the line saying the semantic cache is not user-scoped is gone
    (untrue since PR #40).
- **PR #43 — the gateway can hold the browser's session (2026-12-19):**
  - New: sign-in at the gateway (`/oauth2/authorization/zitadel`, `/login/oauth2/code/zitadel`),
    `GET /auth/session`, `POST /auth/logout`, the `DOCINTEL_SESSION` cookie, CSRF token on
    writes by cookie. Bearer tokens work as before; the web UI is unchanged.
  - The `Cookie` header is no longer forwarded to backends.
  - New Zitadel client "DocIntel Web Session"; its secret in `config/zitadel/gateway.env`.
  - New container `gateway-redis` on network `gateway-session` holds the sessions;
    `SESSION_REDIS_PASSWORD` is generated by setup (run `./scripts/setup.sh` once on an
    existing checkout).
  - The internal Zitadel proxy sends the public host with its port, so tokens issued through
    it carry the public issuer.
  - New error code `CSRF_TOKEN_INVALID`; 503 `SERVICE_UNAVAILABLE` also for a renewal the IdP
    could not be reached for.
- **PR #44 — the web UI signs in through the gateway's session (2026-12-19):**
  - The app holds no token: `oidc-client-ts`, the `/auth/callback` route and the tokens in
    `localStorage` are gone (leftover `oidc.*` entries are removed at start); API calls send the
    session cookie and, on writes, `X-CSRF-Token`.
  - The app's only setting is `PUBLIC_API_URL`; `connect-src` of its policy names the gateway only;
    the web-ui container no longer loads `generated.env`.
  - The landing page says when a sign-in did not complete (`/?signin=failed`).
- **PR #45 — the web UI's public client is gone from the IdP (2026-12-19):**
  - The identity stack no longer creates "DocIntel Web UI"; the next `./scripts/start.sh`
    deletes it from an existing Zitadel. `ZITADEL_CLIENT_ID` is no longer written to
    `generated.env`. Clients left: "DocIntel Web Session" (the gateway) and "DocIntel Mobile".
- **PR #46 — CI runs what the repository holds (2026-12-19):**
  - New jobs: ingestion-service and data-loader tests (`python-service-tests`); their images
    join `docker-build`. Neither service has a lint step: both fail `ruff` today.
  - `scripts` runs the whole of `tests/scripts` (pytest and bats) instead of a list of files;
    `test_compose_profile_args.py`, `test_dockerfile_torch_arg.py`, `test_detect_hardware.bats`
    and `test_profile_config.bats` had never run in CI. `test_dockerfile_torch_arg.py` looked
    for an install command the Dockerfiles no longer use and is corrected.
  - `web-ui` runs `svelte-check`; its two type errors are fixed.
  - `rag-service.yml` and `document-service.yml` are removed: each repeated a `ci.yml` job.
  - Jobs that pull from Docker Hub sign in when the repository secrets are present.
- **PR #47 — vulnerability gate (2026-12-19):**
  - `scripts/scan-vulnerabilities.sh` runs Trivy (pinned image) on the Python and npm locks
    (`locks`, development dependencies included: SvelteKit and Vite are declared as such) and
    on a built image (`image <tag>`): HIGH and CRITICAL findings with a fix fail.
  - CI: job `vulnerability-locks`; `docker-build` scans each image it builds, now including the
    Zitadel claims webhook; the workflow also runs every Monday, because advisories appear
    without a change here. Nothing but GitHub's own notification reports a failed weekly run.
  - `.trivyignore.yaml` holds the findings present today, each tied to a package version and
    expiring 2027-01-31 (§8, open decisions). The harness lock under `tests/` is not scanned.
- **PR #49 — CI pulls anonymously again (2026-12-19):** the Docker Hub sign-in added in PR #46
  is removed from every job; it exhausted one account's pull quota (§9).
- **PR #50 — Python lock refresh (2026-12-19):** anyio 4.16.0, certifi 2026.11.20, urllib3
  2.8.1, aiohttp 3.14.5 (with multidict 7.3.0, yarl 1.25.1), filelock 4.7.0 and fsspec 2026.9.0
  in the locks that hold them; 18 entries leave `.trivyignore.yaml`.
- **PR #51 — web UI dependency refresh (2026-12-19):** within the declared ranges: SvelteKit
  2.70.4, Svelte 5.61.1, devalue 5.9.4, PostCSS 8.5.35, Rollup 4.71.1 and four smaller build
  packages; 14 entries leave `.trivyignore.yaml`.
- **PR #52 — Alpine images upgrade their OS packages (2026-12-19):** the gateway,
  admin-service, document-service, web UI and claims-webhook images run `apk upgrade` after
  `FROM`; the build argument `OS_PACKAGES_AS_OF` (CI passes the ISO week) re-runs the cached
  layer. OpenSSL and part of the busybox findings are gone; `.trivyignore.yaml` keeps three.
- **PR #53 — Spring Boot 3.5.16 (2026-12-19):** the three Kotlin services move from Spring Boot
  3.4.1 to 3.5.16 and the gateway from Spring Cloud 2024.0.0 to 2025.0.3 (Gateway 4.3.5,
  Spring Security 6.5.11); no code change. JVM entries in `.trivyignore.yaml`: 78 to 25. The
  gateway logs that `spring-cloud-starter-gateway` is deprecated (§9).
- **PR #54 — patch releases pinned in the Kotlin builds (2026-12-19):** Tomcat 10.1.63, Netty
  4.1.142, Jackson 2.21.10, PostgreSQL JDBC 42.7.15, HttpCore 5.4.4 by Spring Boot version
  properties, Bouncy Castle 1.87 by a constraint. JVM entries in `.trivyignore.yaml`: 25 to 3.
- **PR #55 — Vite 8 (2026-12-19):** the web UI builds with Vite 8.4.4 (Rolldown) and
  `@sveltejs/vite-plugin-svelte` 7.3.3 instead of Vite 5; no source or configuration change.
  Two Vite entries leave `.trivyignore.yaml`.
- **PR #56 — rag-service: fastembed, Pillow, litellm (2026-12-19):** fastembed 0.10.0 (which
  admits Pillow 13.0.0) and litellm 1.114.2, which brings boto3 into the image. The BM25
  sparse vectors of fastembed 0.8.0 and 0.10.0 are identical for the same text, so
  ingestion-service (still 0.8.0) and existing collections stay compatible.
- **PR #57 — ingestion-service: docling 2.159 (2026-12-19):** docling 2.159.1 with
  docling-ibm-models 4.0.6, Pillow 13.0.0, fastembed 0.10.0, mail-parser 4.15.0, soupsieve
  4.1.5; the service now requires Python 3.11.5 or newer, the first release soupsieve 4 installs
  on. 34 entries leave `.trivyignore.yaml`, 10 remain.
- **PR #58 — authorisation suite (2026-12-19):** `tests/integration/run_authz_suite.py` checks
  on a running stack, through the gateway, the verdict for no token, a tenant user and a tenant
  admin on a matrix of capabilities, another tenant's paths and service-only paths; that
  identity headers sent by a client change nothing; and that forged tokens and a token without
  the project audience are refused. Grants only the platform admin holds are not shown (no such
  test account). `forged_tokens.py` builds the forgeries; `test_authz_suite.py` tests them and
  the verdict rule. No service code changes.
- **PR #59 — document-service: malformed requests are 4xx (2026-12-19):** an id that is not a
  UUID, an unknown status, an unreadable or missing body, a missing parameter or `file` part
  answer 400 `MALFORMED_REQUEST`, a wrong content type 415, an unsupported method 405; all were
  500 `INTERNAL_ERROR` with a logged stack trace. The authorisation suite's "allowed" no longer
  accepts a 5xx.
- **PR #60 — ingestion suite (2026-12-19):** `tests/integration/run_ingestion_suite.py` uploads
  one generated document per file type the upload form offers (text, Markdown, Word, PDF with a
  text layer, scanned PDF) through the gateway and checks ingestion, an answer and a source
  passage holding a paragraph fact, a last-page fact and, where the format has one, a table
  fact, and deletion. `sample_documents.py` makes the files with facts unique to the run;
  `test_ingestion_suite.py` checks them and the answer rules. The harness gains reportlab,
  python-docx, Pillow and pypdf. No service code changes.
- **PR #61 — document-service: sort allow-list, refusals logged (2026-12-19):** a document list
  ordered by a field outside `DocumentController.LIST_SORT_FIELDS` answers 400
  `MALFORMED_REQUEST` (it was a failed query and a 500); each refused request is logged at WARN
  with the names involved, never the value; 405 carries `Allow`.
- **PR #62 — golden set and retrieval baseline (2026-12-19):** the harness's relevance marks
  named the whole domain, which every retrieved source of a domain-filtered query matches, so
  hit@k measured nothing. 61 questions now name the document (`relevant_docs`) or passage
  (`relevant_text`) that answers them, plus 7 more abstention questions;
  `tests/integration/baseline.json` records each question's result of a `--retrieval-only` run
  and `--compare-baseline` fails on a per-question regression (`baseline.py`,
  `test_baseline.py`). Measured: hit@5 1.0, MRR 0.992, abstention 0.969 over 97 questions.
- **PR #63 — gateway: Redis outage (2026-12-19):** with the shared Redis stopped every request
  hung for Lettuce's 60 s default, and the quota filter failed uploads and queries with a 500.
  The connection now has 1 s timeouts and the quota filter lets a request through, logged, when
  Redis gives no answer (ADR-0012). Found by the failure suite.
- **PR #64 — failure and race suite (2026-12-19):** `tests/integration/run_failure_suite.py`
  collides uploads and a delete with ingestion, then stops OPA, document-service, Qdrant, the
  object store, ingestion-service and Redis one at a time on a development stack, checks what a
  caller sees, starts each again and proves the stack works without a manual restart. The
  stream harness now returns the error event's `code`.
- **PR #65 — one Kotlin identity module (2026-12-19):** the tenant-id rule, the identity-token
  verifier and the service-token signer and verifier, until now copied into document-service
  and admin-service (and `TenantId` into the gateway), live in `lib/docintel-identity-kotlin` and are built into
  each service as a Gradle included build. The three Kotlin images build from the repository
  root (`Dockerfile.dockerignore` beside each Dockerfile). No behaviour changed.
- **PR #66 — JSON logs in the Kotlin services (2026-12-20):** in compose api-gateway,
  document-service and admin-service write one JSON object per line with ECS field names
  (`docs/contracts/log-fields.md`); outside compose the text pattern stays. The gateway's lines
  now carry the request, tenant and user ids (Reactor context copied into the MDC), and it writes
  one access line per answered request. `logback-spring.xml` is gone from both backends; the
  gateway's `com.docintel` level is INFO (`LOG_LEVEL`), and its DEBUG levels for Spring Cloud
  Gateway and the Netty client in the docker profile are removed.
- **PR #67 — JSON logs in the Python services (2026-12-20):** rag-service, ingestion-service,
  data-loader and analytics-service write the same JSON lines as the Kotlin services when
  `LOG_FORMAT=ecs` (set in compose), through one formatter in `docintel_common/tracing.py`;
  uvicorn's lines go through it too. analytics-service now uses the shared logging setup. The
  log-fields contract covers all seven services. The previous entry's open decision said the
  Python services logged text without ids; three of them already carried the ids in a text
  pattern.
- **PR #68 — the gateway follows a backend to a new address (2026-12-20):** after a backend's
  container was recreated with another address the gateway answered 503 for its routes (or
  left requests unanswered) until the gateway was restarted, for up to the 600 s Docker's DNS
  allows. Every outbound client of the gateway now looks a name up again after 5 s
  (`BackendAddresses`), and the route client closes connections idle for 30 s. The client
  that fetches the IdP's key set has a connect and a response timeout. The failure suite has a
  case that moves data-loader to another address.
- **PR #69 — traces for the Kotlin services (2026-12-20):** api-gateway, document-service and
  admin-service export spans over OTLP to a Tempo container that Grafana reads (ADR-0013); a
  request through the gateway is one trace down to a backend's own calls, and its log lines
  carry `traceId` and `spanId`. Off unless `TRACING_ENABLED` is set; compose sets it. The
  backends' hand-built HTTP clients take the observation registry. Spans hold no query string
  and no exception message; a caller's trace headers are dropped at the gateway.
- **PR #70 — traces for the Python services (2026-12-20):** rag-service, ingestion-service,
  data-loader and analytics-service continue the caller's trace and export spans to Tempo
  (`docintel_common.telemetry`, extra `otel`); a query is one trace from the gateway through
  rag-service's vector-store, policy and model calls. Their JSON log lines carry `traceId` and
  `spanId`. Same switches and the same scrubbing as the Kotlin services. rag-service's default
  thread pool carries the trace context into worker threads.
- **PR #71 — traces across the event streams (2026-12-20):** an event queued while a request
  is served or an entry is handled carries that span in `traceparent`, and a consumer handles
  the entry as a span under it (`EventSpans` in document-service, `handling_event` in
  docintel-common). An upload is one trace from the gateway through the outbox, ingestion and
  the result's consumer. ingestion-service's processing pool carries the trace into its threads.
- **PR #72 — alerts are delivered (2026-12-20):** Alertmanager joins the stack; Prometheus sends
  it what fires, and it posts grouped alerts to `ALERT_WEBHOOK_URL` when one is set. Three of
  the six rules were wrong and are corrected: the gateway and RAG-latency rules read metrics
  that do not exist, and the RAG error-rate rule fired at any 5xx. Every rule now has a unit
  test (`scripts/check-alert-rules.sh`, CI job "Alert rules").
- **PR #73 — architecture tests (2026-12-20):** each Kotlin service has an `ArchitectureTest`
  (ArchUnit) that checks its package dependencies on the compiled classes, with no console
  output, no `java.util.logging` and no field injection in all three. No production code changed.
- **PR #74 — problem details (2026-12-20):** every error response of the gateway and the six
  services is an RFC 9457 problem document (`application/problem+json`: `type`, `title`,
  `status`, `detail`, `code`, `request_id`) instead of `{"error": {…}}`
  ([ADR-0014](../adr/0014-problem-details.md), [contract](../contracts/errors.md)). Codes are
  unchanged; `message` became `detail`; the two Kotlin backends wrote `requestId`, now
  `request_id` like the rest. The web UI, ingestion-service and the harness read the new body.
- **PR #75 — backend error gaps (2026-12-20):** in document-service and admin-service, the 404s
  and 403s that had no body now carry a code (`DOCUMENT_NOT_FOUND`, `DATA_SOURCE_NOT_FOUND`,
  `CLEANUP_JOB_NOT_FOUND`, `MODEL_PROFILE_NOT_FOUND`, `TENANT_DELETION_NOT_FOUND`,
  `TENANT_NOT_FOUND`, `FORBIDDEN`); a path nothing is served at is 404 `NOT_FOUND`, not 500;
  admin-service answers a wrong method 405 and a wrong content type 415, not 500.
- **PR #76 — gateway error gaps (2026-12-20):** the gateway answers its errors itself, not
  the framework. The firewall's 400 and the rate limiter's 429 get a body
  (`EmptyRefusalFilter`); an unknown path is a 404 problem and any unexpected error a 500
  `INTERNAL_ERROR` (`UnexpectedErrorHandler`, in place of Boot's handler, whose log line held
  the query string and so the authorization code on `/auth/callback`); a backend that resets
  the connection before answering is 502 `UPSTREAM_CONNECTION_LOST`, was 500. A rejected CORS request gets a 403 body too.
- **PR #77 — Python 3.14 (2026-12-20):** the Python images ran 3.11 while CI and local runs
  used 3.12; images, CI, locks, ruff and mypy now all name 3.14, and ingestion-service's
  `<3.13` cap is gone. No dependency version changed. The new base images carry
  no setuptools, which ends two vulnerability-scan exceptions; their pip is uninstalled in
  the five Python images, because nothing uses it and its vendored-package list fails the scan.
- **PR #78 — Qdrant 1.20 (2026-12-20):** server v1.16.3 → v1.20.4, `qdrant-client` 1.18.0 →
  1.20.1. An existing volume cannot jump four minors and Qdrant does not check: the
  `qdrant` container now starts through `config/qdrant/storage-guard.sh`, which refuses a
  version more than one minor ahead of the one recorded in the volume, and
  `scripts/upgrade-qdrant.sh` snapshots the collections and steps a volume through each
  minor. An installation from before this change runs the script once with `--from v1.16.3`.
- **PR #79 — OpenAI SDK 3 (2026-12-20):** `openai` 2.44.0 → 3.74.1 in rag-service and
  ingestion-service. The SDK's transport is now `httpx2`; `httpx` stays a direct dependency
  because the services' own clients use it. `docintel_common.telemetry` now instruments
  `httpx2` as well, so model calls stay in the request's trace. `tests/integration` keeps
  SDK 2.x, held there by `ragas`.
- **PR #80 — Langfuse SDK 4 (2026-12-20):** `langfuse` 2.60.10 → 4.18.0 in rag-service; SDK 5
  needs Langfuse server 4, which compose does not run yet. The SDK is now OpenTelemetry-based:
  `src/tracing.py` is rewritten around one root observation per query on a tracer provider of
  its own (ADR-0015). A query event's `trace_id` is now the Langfuse trace id (32 hex
  characters), no longer the request id. `RAGService.stream` became a wrapper that owns the
  trace around `_stream`: a query that ends early is sent too, and one that ends in an error
  event carries the error code.
- **PR #81 — Haystack 3 (2026-12-20):** `haystack-ai` 2.30.2 → 3.6.0, `qdrant-haystack` 10.3.0 →
  15.0.1, `fastembed-haystack` 2.3.0 → 3.0.1, `docling-haystack` 1.1.0 → 3.0.0; the domain
  router comes from `transformers-haystack`. The LLM adapter overrides a documented method
  and imports no private symbol any more; ingestion's `SourcesToPaths` component is gone. The
  candidates per branch of a hybrid query are now a setting, `RAG_HYBRID_PREFETCH_LIMIT`, at the
  10 that applied before without being written anywhere. Fixed on the way: after a tenant's
  collection was deleted, a hybrid query failed instead of finding nothing.
- **PR #82 — ClickHouse 26.3 LTS (2026-12-20):** 25.1.3.23 → 26.3.80.13; 25.1 had no security
  support left, and Langfuse server 4 needs at least 25.12. 26.3 instead of the newer 26.8 LTS,
  which stores Langfuse 3's timestamps wrongly. An existing volume
  cannot go back once 26.3 has started on it: copy it first (runbook, §9). The system log tables
  that nobody reads are disabled again, and a test against the real image finds the next ones.
- **PR #83 — Langfuse web and worker on one version (2026-12-20):** both 3.227.1. Web followed
  the rolling tag `3` while the worker stayed on 3.160.0 by digest, so the worker failed at each
  start on a migration it did not have. Precondition for Langfuse server 4.
- **PR #84 — Langfuse server 4 (2026-12-20):** 3.227.1 → 4.101.0, in its default mode: traces
  go only to the new events table, and the worker copies the history there. The upgrade cannot
  be undone without the copies the runbook asks for. Langfuse's project keys are generated by
  setup now; the fixed example keys have a form server 4 refuses, so run setup before `start.sh`.
- **PR #85 — Langfuse SDK 5 (2026-12-20):** `langfuse` 4.18.0 → 5.3.0 in rag-service, without
  a code change. rag-service now needs Langfuse server 4.59 or later. Takes effect
  with `./scripts/start.sh --build`.
- **PR #86 — the analytics dashboard works (2026-12-20):** Grafana had logged in to ClickHouse
  as a user without a password and been refused, three panels named a result shape the plugin
  does not know, and "All tenants" produced invalid SQL. Grafana now has a ClickHouse user of its
  own that reads only the columns the panels use. `CLICKHOUSE_GRAFANA_PASSWORD` is generated by
  setup: run it once before `start.sh` on an existing installation.
- **PR #87 — follow-up questions find their documents (2026-12-20):** inside a conversation the
  question is rewritten to stand alone before the search; only the answer prompt had seen the
  conversation. Long conversations are now summarised by the answering model: the model used
  before is one setup never installed, so the summary failed and older turns were lost. The
  harness can ask follow-ups (`after` in `queries.yaml`).
- **PR #88 — a dataset load no longer loses files unnoticed (2026-12-20):** uvloop reports a
  Redis connection reset while idle as a `RuntimeError`, which redis-py does not repeat; the event
  was lost, the file skipped, and the load reported success. The Python services share one stream
  client that repeats it. A load counts the files it lost (`failed` in the final event) and fails
  when storing or queueing keeps failing. The final event also arrives for loads of more than
  about 2000 files.
- **PR #89 — a question searches every document type (2026-12-20):** a classifier guessed the type
  of each question and the search was limited to it, so a wrong guess answered "no relevant
  documents". The harness always named the type, so no measurement showed it; its golden suites now
  ask as the web UI does. The answer cache records the type a question named: it had given the
  answer for one type to a question about another. rag-service no longer contains torch, and needs no GPU.
  `RAG_USE_DOMAIN_ROUTING` and `DEFAULT_DOMAIN_CLASSIFIER_MODEL` are gone.
- **PR #90 — answers without unasked remarks (2026-12-21):** the system prompt made the model
  add to 28 of 79 answers what the documents do not cover, sometimes wrongly. It now names a gap only
  when the question asked for it (8 of 79), and the harness reports the share. In the web UI a number
  in brackets is a citation badge only when the answer has that source.
- **PR #91 — no request on a connection that is closing (2026-12-21):** a question asked about 5 s
  after the previous one could end in "The document search failed": Qdrant closes an idle
  connection after about the time the client kept it. The client now gives it up after 2 s. The
  Python services keep idle connections for 75 s, longer than the gateway (30 s) uses them;
  calls to the IdP and the Kotlin services' calls to Qdrant follow the same rule.
- **PR #92 — planted instructions (2026-12-21):** `tests/integration/run_injection_suite.py`
  uploads documents with orders to the model and checks that none is followed. The prompt is
  unchanged: neither unescaped passages nor a reminder did better on the same passages.
- **PR #93 — reprocess through the gateway (2026-12-21):** document-service could run a document's
  ingestion again, but no route led there. Tenant admins now reach it through the gateway and a
  Reprocess button on finished and failed documents.
- **PR #94 — analytics retention (2026-12-21):** ClickHouse blanks the question, answer,
  sources and comment of analytics events after 90 days and deletes the events after 13 months
  (`ANALYTICS_TEXT_RETENTION_DAYS`, `ANALYTICS_ROW_RETENTION_MONTHS`); an alert fires when
  analytics-service cannot set them. Langfuse traces are not covered (ADR-0016).
- **PR #95 — query quotas work (2026-12-21):** admin-service publishes each tenant's limits to
  Redis; the gateway counts queries per UTC day atomically, gives back the unit of a query that
  was not answered, and refuses with 429 `QUOTA_EXCEEDED` and `Retry-After`. The chat shows the
  reason. The gateway's document check, which read a count nothing kept, is gone. Counted
  routes are marked by metadata, the count runs after the rate limiter, a query whose client
  received no 2xx gets its unit back, and quota columns are `NOT NULL`, `≥ 0` (admin V10).
- **PR #96 — document quota works (2026-12-21):** document-service refuses an upload that would
  add a document beyond the tenant's quota with 403 `DOCUMENT_QUOTA_EXCEEDED`, deciding under a
  per-tenant advisory lock so concurrent uploads never exceed it.
- **PR #97 — alerts reach people (2026-12-21):** a bundled ntfy server receives Alertmanager's
  notifications (topic `docintel-alerts`, port 2586); critical alerts are urgent. Only
  Alertmanager may publish, with a token setup generates; `ALERT_WEBHOOK_URL` replaces the
  server.
- **PR #98 — PDF runs continue on any instance (2026-12-21):** the checkpoint of a sharded PDF
  run was kept in the memory of the ingestion-service instance, so a run taken over after a
  restart started at page one, and a resumed run labelled its remaining chunks `general`.
  document-service now keeps it per run (`/internal/documents/{id}/ingest-runs/{attemptId}/checkpoint`,
  V13) with the domain, and removes it with the document's outcome.
- **PR #99 — models in the images, offline (2026-12-22):** ingestion-service downloaded its domain
  classifier, the chunker's tokenizer and the BM25 model at run time, unpinned, into a volume
  three services shared and any could write; rag-service fetched BM25 again after each restart.
  Both images now carry their models at pinned commits, read-only, and run with
  `HF_HUB_OFFLINE=1`; data-loader keeps a volume of its own. The ingestion image ships no compiler,
  git or curl, and the service stops at startup when a tokenizer it needs cannot be loaded or a
  setting turns on Docling's OCR, whose models it does not carry. Docling's layout and TableFormer
  models are pinned to commits; docling itself asked for a branch and a tag.
- **PR #100 — security fixes (2026-12-22):** HttpClient 5 5.5.2 (CVE-2026-71290, critical, TLS
  host names), which Spring Boot 3.5.16 manages below what the AWS SDK asks for, shipped in
  document-service and admin-service unused (their S3 clients use the SDK's Apache 4 client): now
  5.6.6. transformers 5.13.0 (CVE-2026-145808, in
  `transformers serve`, which nothing here runs) is now 5.27.1; every fixed release needs
  huggingface-hub 2.x, so that moved from 1.22 to 2.8 with it.
- **PR #101 — PDFium on one thread at a time (2026-12-22):** two PDFs ingested at once aborted
  ingestion-service (heap corruption in PDFium, exit 134); with no restart policy it stayed down
  and every later document stayed in PROCESSING. The service's probe, extractors and page renders
  called PDFium from two threads with no lock. They now open PDFs only through
  `pdfium_access.open_pdf`, under the lock Docling's pypdfium2 backend also takes. Found by the hard-page set of the retrieval
  check, which uploads thirteen documents at once.
- **PR #102 — a retrieval check that sees parsing (2026-12-22):** a question counted as found when
  any chunk of the right file was retrieved, and every seeded document was plain text, so a
  parser that lost a table passed. 72 golden questions now carry verbatim evidence spans (the HR
  pairs use their phrases), judged on the full chunk text read from Qdrant. Thirteen generated
  hard-page documents (PDF tables, two columns, running header and footer, a chart, a form, scans,
  DOCX, Markdown, CSV) add 30 questions and parse checks. First measurement: file hit@5 0.97
  against evidence hit@5 0.83 overall; born-digital PDFs keep the evidence of 0.56 of their
  questions, and the simple, merged-header, chart and scanned tables lose it in ingestion. The
  130 earlier questions are unchanged.
- **PR #103 — ingestion keeps what it has read (2026-12-22):** the hard pages showed three losses
  no model choice fixes. On the Linux image Docling filed a born-digital table under a picture and
  the layout export skipped picture children; a scanned page escalated to the VLM lost its
  Tesseract text (confidence 94) when the VLM answered nothing; a cold LMForge answered 503
  (model loading) to all three error retries within seconds. Layout text now includes picture
  children, an escalated page keeps its Tesseract text as `tesseract_fallback`, and a loading
  model is waited for within `VLM_LOAD_WAIT_S` per document without spending a retry.
  The simple, merged-header and scanned tables now pass every parse check (all checks 0.77 →
  0.91; hard-set evidence hit@5 0.83 → 0.90); the chart's image-only values and a sentence cut by
  a page break still fail.
- **PR #104 — a VLM that is not pulled fails fast (2026-12-23):** #103 read LMForge's 503 as
  "model loading". The 503s it waited on were "Model directory not found":
  `scripts/setup-lmforge.sh` never pulled the VLM, so on a machine it set up every escalated
  page was read by Tesseract alone, and #103's wait added 180 s to each such document. That
  answer now ends the VLM for the rest of the document after one request; other 503s (busy, a
  load refused for now) are waited for as before; `VLM_LOAD_WAIT_S` became `VLM_BUSY_WAIT_S`;
  the setup pulls `LLM_VLM_MODEL`. The retrieval baseline and #103's gains were measured
  without a VLM.
- **PR #105 — the escalation model trial (2026-12-23):** Qwen2.5-VL 3B (now pulled),
  GLM-OCR, PaddleOCR-VL-1.8 and Granite Docling V2 500M each read the 14 PDF hard pages
  (`tests/integration/vlm_trial.py`, new). Qwen stays (ADR-0019): on the three scans Qwen,
  GLM-OCR and PaddleOCR-VL tie, PaddleOCR-VL at 3.5 times the speed; Qwen alone reads chart
  values, with greedy sampling only (production sampling drops them); Granite is not servable.
  With the VLM present the retrieval check held the baseline; one hard document's chunks came
  from the VLM. `hard_pages.Document.image_text` holds the text a page's images show.
- **PR #106 — PowerPoint and Excel uploads; zip archives checked before reading (2026-12-23):**
  the upload form and document-service accept .pptx and .xlsx (`AcceptedFileTypes`). A file of
  another type was a 500 and is now 415 `UNSUPPORTED_FILE_TYPE`, before dedup. ingestion-service
  refuses a zip before any reader opens it (`archive_guard`): past 256 MiB or 10 000 parts, with
  a part that unpacks to more or less than it declares (inflated in 1 MiB steps, since zipfile
  inflates a part whole before trimming it), or not an Office file. Docling is limited to the
  accepted formats and no longer unpacks unknown zips. The ingestion suite gains PowerPoint,
  Excel and two refusals; the hard pages gain a PowerPoint and an Excel table (164 questions).
  Retrieval held the baseline; the baseline was re-recorded with the new questions.

