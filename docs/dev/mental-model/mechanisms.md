# 3. Cross-cutting mechanisms

Part of the [maintainer mental model](../MENTAL-MODEL.md); section numbers (§N) refer to its outline.

### Object storage

The idea to own: **the S3 API is the contract; the server is configuration**
([ADR-0001](../../adr/0001-object-storage-versitygw.md)).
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
| `scripts/check-image-pins.sh` | keeps each image tag (VersityGW, Qdrant, OPA, ClickHouse) identical in compose and the tests that start their own container |

Errors are typed at the edge:
- Python callers see `ObjectNotFoundError` (missing bucket or key: terminal) or `ObjectStoreError`
  (retryable from the caller's point of view).
- Kotlin callers see the SDK's `NoSuchKeyException`, `NoSuchBucketException` and `S3Exception`.

Timeouts: connect 5 s, socket/read 60 s; a Kotlin call is capped at 5 min including retries in document-service (uploads) and 30 s in admin-service.

### Vector store

A tenant's chunks are one Qdrant collection, `documents_{tenant}`, written by
ingestion-service and queried by rag-service. Qdrant accepts a sparse query against a
collection created without the IDF modifier and ranks by term frequency: nothing fails,
retrieval gets worse. So one service creates the collection and every opener checks it
([ADR-0008](../../adr/0008-one-vector-schema-one-creator.md),
[contract](../../contracts/vector-store.md)).

| Step | Who | What happens |
|---|---|---|
| tenant created | admin-service | nothing in Qdrant |
| first ingestion | ingestion-service `get_document_store` | `ensure_tenant_collection`: create with the contract schema, or check; add missing payload indexes; then open the Haystack store |
| query | rag-service `open_tenant_store` | `verify_tenant_collection`: missing → no documents, nothing created; conforming → Haystack store, cached per tenant. A 404 from a cached store (the collection was deleted since) → no documents, cache entry dropped |
| a run writes | ingestion-service `ChunkIdentity`, `chunk_meta` | point ids from (document, run, position), `meta.attempt_id`: a repeat of the run overwrites, another run or document never does |
| a run finishes | ingestion-service `_remove_points_of_earlier_runs` | `points_not_of_run` lists the document's points of other runs, document-service confirms the run, `delete_points` removes the listed ids, in that order ([contract](../../contracts/vector-store.md#runs)) |
| a run is refused | ingestion-service `delete_run_points` | points with the run's `attempt_id` deleted |
| document deleted | ingestion-service `delete_document_from_store` | points deleted by `meta.document_id` through the plain client: no schema check, no collection created |
| collection differs | either | `VectorSchemaMismatchError` listing every difference; ingestion fails the document `FAILED` at once, rag-service fails the query |
| tenant deleted | admin-service, ingestion-service | collection deleted |

| File | Role |
|---|---|
| `lib/docintel-common/docintel_common/vector_store.py` | the schema, `ensure_`/`verify_tenant_collection`, `schema_problems`, `recreate_tenant_collection` |
| `services/ingestion-service/src/stores.py` | the only caller of `ensure_tenant_collection`; one plain client per process; `points_not_of_run`, `delete_points`, `delete_run_points` |
| `services/ingestion-service/src/document_client.py` | chunk writes and `run_is_current` as a run; `SupersededRunError` for 409 `INGEST_RUN_SUPERSEDED` |
| `services/ingestion-service/src/tools/vector_schema.py` | operator command: `check`, `recreate <tenant> --yes` |
| `services/rag-service/src/stores.py` | `open_tenant_store` (verify, then open), `create_qdrant_client` |
| `services/rag-service/src/components/cache.py` | `response_cache`, rag-service's own: created at startup with the configured size, replaced if the size differs, missing indexes added; who is served an entry: §Query pipeline |
| `services/admin-service/.../service/CacheService.kt` | counts and deletes cache points; never creates or drops the collection |

### Outbox

A state change other services must hear about and its event are one database transaction;
publishing is a separate, repeatable step. Decision and alternatives: [ADR-0005](../../adr/0005-document-outbox-polling-relay.md).

1. Inside the transaction of the change, `DocumentOutbox.documentReady(event)` replaces any
   waiting row of that document and inserts the new one (`OutboxRepository.add`,
   `Propagation.MANDATORY`: it fails without a transaction).
2. After the commit, `OutboxRelay.onQueued` submits a relay pass to the relay's own
   single-thread executor (`outboxWakeUpExecutor`), not the shared scheduler; a poll every
   `docintel.outbox.poll-interval` (2 s) covers restarts and failures.
3. A pass claims due rows (`findDueForUpdate`: `SKIP LOCKED`, lease, back-off), commits, publishes
   each with `DocumentStreamPublisher.publish`, and deletes it with `removePublished` (only under
   the held lease). A failed publish is `recordFailure`: attempts + 1, due again after
   2^attempts s (at most 60); the pass ends there, the rest of the batch is `release`d and the
   relay pauses (2 s doubling to 30 s). There is no dead letter.
4. While an event waits, its document is not stale: `claimStale` skips documents with an outbox
   row. A completion and a deletion discard the document's waiting row.

| File | Role |
|---|---|
| `messaging/DocumentOutbox.kt` | the only API application code uses to announce a change |
| `repository/OutboxRepository.kt` | insert, claim, lease, remove, record failure, discard |
| `messaging/OutboxRelay.kt` | wake-up listener (at most one queued), poll, one pass at a time, publish, pause after a failure, metrics (`docintel.outbox.pending`, `docintel.outbox.oldest.age.seconds`, `docintel.outbox.publish.failures`) |
| `messaging/DocumentStreamPublisher.kt` | XADD; called by the relay only |
| `entity/OutboxEvent.kt`, `V9__document_outbox.sql` | row and table (RLS as `deletion_tasks`) |

Delivery is at least once; a consumer must give the same result for a repeated event.

### Messaging

Redis Streams with consumer groups. Topic names live in `docintel_common.messaging` and Kotlin
`StreamTopics`. Payload contracts: [contracts/events.md](../../contracts/events.md).

The idea to own: a consumer group delivers an entry once. Whatever is not acknowledged sits in
the group's pending list until something claims it, so "do not ack on failure" is a retry only
where a reclaimer runs. Both sides follow
[ADR-0006](../../adr/0006-stream-redelivery-and-dead-letter.md): bounded deliveries, then
`<stream>.dlq`. document-service first, the Python consumers after its table.

An entry is `payload` plus an envelope of sibling fields
([ADR-0007](../../adr/0007-event-envelope-and-attempt-identity.md)): `v` (a consumer
dead-letters a version it does not know), `id` (the event, whichever entry carries it),
`occurredAt`, `traceparent`. Who writes it: `DocumentStreamPublisher` from the outbox row
(`EventEnvelope`), `RedisStreamBus.publish`, and `envelope_fields` for data-loader's publisher.
The trace crosses a stream in `traceparent`: a publisher writes the span it works under (a
request, an entry being handled), else the trace of the causing entry, else a new one
(`EventSpans.traceparentForNewEvent` in Kotlin, `traceparent_for_new_event` in Python); a
consumer handles the entry as a span under it (`EventSpans.handling`, `handling_event`).
Without a tracer the same field is carried by hand (`EventTrace`), as it was before traces
were stored (§Tracing).

Python services reach the streams through one asyncio client, `stream_client`: every attempt of
a command has a time limit and is repeated on a new connection when the old one is dead. That includes uvloop's
`RuntimeError` for a connection reset while idle, which redis-py does not count as a connection
error. Python publishers have no outbox, so an event that still fails is the caller's to report:
data-loader counts the file as `failed` in the load's result, rag-service drops the analytics
event. The one exception is the page progress sent from the conversion thread
(`ingestion-service/src/pipeline.py`): its own synchronous client, and a failure is ignored.

Life of an entry in document-service:
1. `StreamConsumerStarter` creates the group (at the end of the stream) and subscribes the
   listener; the container thread reads new entries, ten per read, as consumer
   `messaging.streams.consumer-name`.
2. The listener runs its effect through `StreamInbox.once`, which records the event's `id`
   (the entry id for an entry without one) in the same transaction, then acknowledges. An
   event seen before skips the effect. An unknown `v` or an unparseable payload goes to
   `DeadLetters` at once. Any other failure is logged and not acknowledged.
3. Every 30 s `PendingEntryReclaimer` reads the pending list. An entry idle for 60 s is claimed
   (`XCLAIM` with the idle time as condition, so one replica wins) and given to the same
   listener; one already delivered 5 times is dead-lettered instead. On `documents.progress`
   (`redeliver = false`) an idle entry is acknowledged unseen: late progress would show a
   finished document as processing.
4. `DeadLetters` copies the entry to `<stream>.dlq`, then acknowledges the original.

| File (document-service) | Role |
|---|---|
| `config/RedisStreamConfig.kt` | listener container; `StreamConsumerStarter`: bindings, subscribe, re-subscribe dead subscriptions, schedule the reclaim |
| `messaging/PendingEntryReclaimer.kt` | `StreamBinding`, group creation, the reclaim pass |
| `messaging/DeadLetters.kt` | copy to `<stream>.dlq`, trim, acknowledge, count `docintel.stream.dead_lettered` |
| `messaging/EventEnvelope.kt` | `EventEnvelope`: read and write the envelope fields; `EventTrace`: the hand-carried trace the thread works under |
| `messaging/EventSpans.kt` | joins `EventTrace` to the tracer: the `traceparent` of a new event, and the consumer span of an entry |
| `messaging/DocumentStreamPublisher.kt` | the one `XADD` of an outbox event: envelope, payload, length bound |
| `messaging/StreamInbox.kt`, `repository/StreamInboxRepository.kt`, `entity/StreamInboxEntry.kt`, `V10__stream_inbox.sql` | once-per-event: insert-or-skip in the effect's transaction; purge |
| `config/StreamProperties.kt` | `messaging.streams.*`, validated at startup |
| `messaging/FilesAvailableConsumer.kt`, `IngestionCompleteConsumer.kt` | retried listeners |
| `messaging/DocumentProgressConsumer.kt` | acknowledges whatever happens; never redelivered |

Life of a `documents.ready` entry in ingestion-service (`src/stream_worker.py`):
1. `StreamWorker.fill_free_slots` reads at most as many entries as it has free slots
   (`DOCLING_MAX_WORKERS`); with none free it waits for a document to finish. Nothing is read
   ahead: Redis counts idle time from the read.
2. Every 20 s the worker heartbeats the entries it still owns (`RedisStreamBus.heartbeat`, a
   script that checks the owner first). One that another instance took, or that has run past
   `STREAM_DOCUMENT_DEADLINE_S`, is marked lost: no more heartbeats, and its result is discarded.
3. Success: `ingestion.complete` COMPLETED, acknowledge (three tries). The result echoes the
   entry's `attemptId`, continues its trace, and has an event id derived from the entry id and
   the outcome, so a retried publish is one event. Acknowledging deletes the entry:
   `documents.ready` is a work queue (`WORK_QUEUES`) and holds only what waits or is in
   flight. Failure on delivery 1 or
   2: not acknowledged, a "Retrying" progress event is published, the heartbeat stops with the
   task and the entry is claimed after 120 s (`XAUTOCLAIM`, looked for every 30 s, after
   refreshing the worker's own entries). Failure on delivery 3: FAILED and `documents.ready.dlq`.
4. Stream order only; no per-tenant fairness.

| File (Python) | Role |
|---|---|
| `lib/docintel-common/docintel_common/messaging.py` | `RedisStreamBus`: `publish` (envelope, default `MAXLEN`), `read`, `consume`, `claim_idle` (cursor), `heartbeat`, `delivery_count`, `ack` (deletes on a work queue), `dead_letter`, `forget_idle_consumers`; `consumer_name`; `Envelope`, `Delivered`, `envelope_of`, `envelope_fields` |
| `services/ingestion-service/src/stream_worker.py` | `StreamWorker` loop; `_handle_message`: one entry, retry or terminal |
| `services/analytics-service-py/src/stream_consumer.py` | batches `analytics.query` into ClickHouse; acknowledges after the insert |
| `services/data-loader/src/stream_publisher.py` | publishes `files.available` |

### Scheduling

Spring `@Scheduled` on a pool of 4 threads (`spring.task.scheduling.pool.size`), so a slow job
does not delay the others. `SchedulingConfig` enables it; `docintel.scheduling.enabled=false`
(test profile only) turns every job off. Every job that changes rows must be correct with several replicas
running it at once; the database serialises them, there is no lock library.

| Job (document-service) | Every | Safe in parallel because |
|---|---|---|
| `PendingDocumentSweeper.sweep` | 5 min | `claimStale`: `FOR UPDATE SKIP LOCKED` + `updated_at` bumped in the claiming transaction |
| `OutboxRelay.relay` | 2 s + after each commit that queued an event | `findDueForUpdate`: `SKIP LOCKED` + lease; row removed only under the held lease |
| `DeletionTaskWorker.process` | 30 s | `claimDue`: `SKIP LOCKED` + lease `claimed_until`, renewed per task; outcome written only under the held lease; final delete guarded by status |
| `ReconciliationSweeper.reconcile` | daily 02:00 | read-mostly; repairs are idempotent |
| `StreamConsumerStarter.reclaimPending` | 30 s | `XCLAIM` conditional on the entry's idle time: Redis gives an entry to one caller |
| `StreamConsumerStarter.purgeInbox` | 1 h | one idempotent `DELETE` |
| `SseEmitterRegistry.sendHeartbeat`, `StreamConsumerStarter.healthCheck` | 20 s / 30 s | per-instance state only |

admin-service has one job, on Spring's default single scheduling thread
(`TenantDeletionConfig` enables scheduling; `docintel.tenant-deletion.enabled=false`, test
profile only, turns it off):

| Job (admin-service) | Every | Safe in parallel because |
|---|---|---|
| `TenantDeletionSchedule.tick` → `TenantDeletionWorker.runDue` | 15 s | one `UPDATE … WHERE tenant_id = (SELECT … FOR UPDATE SKIP LOCKED) RETURNING` claims a task and writes its lease; every result is written `WHERE claimed_until = <that lease>` |

Rules the jobs follow:
- claim in a short transaction, commit, then do remote work (no transaction across a remote call);
- a scheduled thread has no request, so row-level security hides every row: claim as
  `platform_admin`, work on each row under its own tenant, clear the thread-local in `finally`;
- time comes from the injected `Clock` bean, also for SQL (`:now` parameters), so tests
  move time instead of sleeping.

### Config and secrets

Settings come from the environment. `.env.example` holds labelled dev defaults, and `setup.sh` /
`setup-lmforge.sh` backfill any key missing from `.env` (`setup_common_env` in
`scripts/lib/setup-common.sh`). Object-store credentials have no in-code defaults: services and
`start.sh` refuse to start without them.

No secret has a default in the compose files: each is `${NAME:?…}`, so `docker compose` stops at
interpolation when `.env` lacks one. The dev values live in `.env.example` only; setup generates
the internal gateway secret, the identity key pair (private half to the gateway only), the Qdrant
API key, the Langfuse Redis password, the Langfuse project keys, the session Redis password and the Zitadel master key and copies the rest, so
a fresh install still runs on passwords that are in the repository until `.env` is edited (open
decision, §8).
`cleanup.sh` checks that compose can load the project before it removes anything, and setup keeps
the placeholder master key when the identity stack's state shows Zitadel already holds data
encrypted with it.

Published ports follow one rule: the gateway (8080), the web UI (3001) and the Zitadel proxy
(9095) publish on every interface; every other published port is a developer convenience bound to
`DATA_PLANE_BIND` (loopback unless `.env` widens it). `tests/scripts/test_compose_exposure.py`
holds both rules.

Inside compose, a service name resolves only for a container on the same network. A service joins
the network of each group it works with; a store used by several groups joins several.

| Network | Members | Direct route the split removes |
|---|---|---|
| `edge` | api-gateway, web-ui, zitadel-proxy | web UI → any store or backend service |
| `backend` | api-gateway, the six backend services, opa, postgres, redis, qdrant, object-store (+init), clickhouse, zitadel-oidc, both exporters, prometheus | none: these work with each other |
| `identity` | zitadel-proxy, zitadel-api, zitadel-login, zitadel-oidc, docintel-actions, postgres | Zitadel, its login UI and the claims webhook → a DocIntel service, Redis, Qdrant, the object store |
| `langfuse` | langfuse-web, langfuse-worker, langfuse-redis, postgres, clickhouse, object-store, rag-service | Langfuse → DocIntel's Redis, Qdrant, or any service but the one that sends it traces |
| `gateway-session` | api-gateway, gateway-redis | any backend → the browser sessions (users' refresh tokens) |
| `monitoring` | grafana, prometheus, clickhouse | Grafana → anything but its two data sources |

`zitadel-oidc` (nginx in front of zitadel-api) carries the two calls from `backend` into
`identity`: the gateway's JWKS fetch and admin-service's Zitadel API calls, so neither service
joins `identity`. Prometheus sits on `backend` because it pulls metrics from every service there.

The split removes direct routes; it does not contain a compromised container. Three routes between
groups remain:

| Route | Why it exists |
|---|---|
| Published ports through the host | On Docker Desktop and OrbStack every container reaches the host's loopback as `host.docker.internal`, so each port published on `DATA_PLANE_BIND` (Qdrant, ingestion-service, data-loader, the Zitadel API, Prometheus, Grafana, Langfuse, the object store) answers any container. On Linux this holds once `DATA_PLANE_BIND` is widened. What protects those ports is their own authentication; Prometheus has none |
| PostgreSQL | on three networks, and Zitadel (for schema set-up), Langfuse and the exporter connect as the superuser: each can read every database and, as a superuser, run programs inside the Postgres container, which is on `backend` |
| ClickHouse and the object store | Langfuse uses the same ClickHouse user as analytics-service, which can read `docintel_analytics` and fetch URLs from inside `backend` (Grafana has its own, `config/clickhouse/grafana-user.xml`: it reads the columns its dashboard uses and nothing else); Langfuse holds the object store's root keys, which open every tenant's bucket |

Closing them means a database role and store credentials per consumer and no published
development ports (§8 open decisions). `tests/scripts/test_compose_networks.py` pins the
membership and checks that the hosts named in each service's compose environment and command, the
nginx and Grafana configuration, the Prometheus targets and the claims-webhook address are on a
shared network; hosts set only in a service's own `application*.yml` or `config.py` are not checked.

Langfuse keeps its queues in `langfuse-redis` with its own password
(`LANGFUSE_REDIS_PASSWORD`, generated by setup), so it holds no credential for the Redis that
carries the document streams, the gateway's rate limiter and the caches.

Qdrant runs with `QDRANT__SERVICE__API_KEY` and answers 401 to every call without the key, on the
compose network as on the host port; only `/healthz`, `/livez` and `/readyz` stay open, which is
what `start.sh`'s wait loop and admin-service's health page use (the compose healthcheck only
opens the TCP port). One key
(`QDRANT_API_KEY`) has full access; each caller receives it in the way that keeps it out of a
config file or a process list:

| Caller | Gets the key from | Sends it through |
|---|---|---|
| admin-service, document-service | `qdrant.api-key` ← `QDRANT_API_KEY`; blank fails startup | `QdrantProperties.restTemplate()` (an interceptor sets the `api-key` header) |
| rag-service | `Settings.qdrant_api_key` | `create_qdrant_client` and `open_tenant_store` in `src/stores.py`; the cache components take it as an argument |
| ingestion-service | `Settings.qdrant_api_key` | `src/stores.py` |
| `backup.sh` | the environment, else `.env` | `qdrant_curl` in `scripts/lib/qdrant.sh`: the header reaches curl as a config on stdin |
| Prometheus | compose secret `qdrant_api_key` (from the same variable), mounted at `/run/secrets/` | `authorization.credentials_file` of the `qdrant` scrape job |

The Python services do not refuse to start without the key: their settings default it to none,
which only works against a Qdrant that has no key. In the compose stack the variable is required.

Zitadel values are not in `.env`: `start.sh` Phase 5 writes them from the identity stack's outputs
into one file per secret holder, because a container that loads a file gets every secret in it.

| File (`config/zitadel/`) | Holds | Loaded by (`env_file`) |
|---|---|---|
| `generated.env` | `ZITADEL_PROJECT_ID`, e2e settings; no secret | api-gateway, admin-service; read by `tests/integration/run_tests.py` |
| `actions.env` | `ZITADEL_SERVICE_ACCOUNT_PAT` of `docintel-admin-sa` (`IAM_OWNER_VIEWER`), `ZITADEL_ACTIONS_SIGNING_KEY`, `ZITADEL_PROJECT_ID` | docintel-actions |
| `admin-service.env` | `ZITADEL_SERVICE_ACCOUNT_PAT` of `docintel-admin-writer` (`IAM_ORG_MANAGER`) | admin-service |
| `gateway.env` | `SESSION_CLIENT_ID`, `SESSION_CLIENT_SECRET` of the browser-session client | api-gateway |

- All three are gitignored and written by `write_private_file` (`scripts/lib/zitadel_env.sh`):
  a temp file, mode 600, then `mv`, the temp file removed if either step fails. Mode 600 keeps
  other local users (root excepted) from reading a file on disk. It does not protect the values
  once loaded: they are environment variables of the container, readable by anyone who can
  `docker inspect` or `docker exec` it. `config/zitadel/actions-signing-key` is written the same
  way. Both PATs keep the variable name the services already read; no container loads both files.
- The PATs also sit in the identity stack's OpenTofu state, and Zitadel writes its IAM_OWNER
  token to `config/zitadel/bootstrap/admin.pat`. OpenTofu creates state with the process umask and
  keeps the mode of an existing file, so every tofu call in `start_helpers.sh` goes through
  `_tofu` (umask 077), and Phase 3 runs `restrict_secret_files`: every stack's
  `terraform.tfstate*` and `admin.pat` to mode 600. chmod works only for the file's owner; on a
  Linux host `admin.pat` belongs to the uid zitadel-api wrote it as, and a file start.sh's user
  does not own is reported and left as is. `login-client.pat` stays 644: zitadel-login reads it
  through the bind mount as its own uid, which on Linux differs from the writer's.
- `validate_identity_outputs` (`scripts/lib/start_helpers.sh`) stops Phase 5 before writing when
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
  config hash it compares. Phase 5 therefore recreates docintel-actions with `up -d --no-deps`,
  and Phase 6's `up -d` recreates the rest.
- `tests/scripts/test_compose_env_files.py` pins which service loads which file.

### Models in images

A model a service loads is part of its image, at a commit, and the service runs with
`HF_HUB_OFFLINE=1`: a model missing from the image fails at load instead of being downloaded,
and an upstream change to a model repository cannot change chunk limits, domain labels or
sparse vectors unseen. Each image's models are root-owned and read-only to the service user; no
volume holds models, so no service can replace one another service loads. The paths are the
image's own `ENV`; compose never sets them, because a compose value replaces the image's. At
startup ingestion-service loads both tokenizers (`load_models` in `src/pipeline.py`) and stops if
one is missing, so a broken image fails `docker compose up --wait` instead of every document. It
also refuses the two settings that turn on Docling's own OCR (`DOCLING_DO_OCR=true`,
`INGESTION_USE_PAGE_ROUTING=false`): its RapidOCR models are not in the image, and OCR runs in the
page router (Tesseract, then the VLM).

| Image | Models (`/opt/models`) | Bake script |
|---|---|---|
| ingestion-service | splitter tokenizer, HybridChunker tokenizer (in Docling's artifacts folder, where docling-core looks), domain classifier (safetensors), BM25, Docling layout and TableFormer (at commits; docling itself asks for a branch and a tag) | `services/ingestion-service/docker/bake_models.py` |
| rag-service | BM25, the commit ingestion-service indexed with | `services/rag-service/docker/bake_models.py` |

Revisions are listed in `docs/versions.md`; `tests/scripts/test_baked_models.py` holds the rules
(commits only, the same BM25 commit on both sides, offline, read-only, no shared model volume).
data-loader downloads Hugging Face *datasets* when asked to load one, into its own volume
`data-loader-hf-cache`. The ingestion image is two stages: the builder installs and bakes, the
runtime stage copies `/usr/local` and `/opt/models`, without a compiler, git, curl or pip.

### Errors

The idea to own: **a client branches on `code` and nothing else**, and gets the same body from
every service, so the gateway can pass a backend's error through untouched. The body is an RFC
9457 problem document ([contract](../../contracts/errors.md),
[ADR-0014](../../adr/0014-problem-details.md)); `type` is derived from `code`, never written by
hand, and `detail` never carries an exception's text.

Life of an error: the code that refuses names a status, a code and a sentence → the service's
one writer builds the document and takes the request id from where the request filter put it
(MDC in the servlet services, an exchange attribute in the gateway, the `X-Request-Id` header
or the trace context in Python) → the gateway forwards it as it is.

| File | Role |
|---|---|
| `lib/docintel-common/docintel_common/errors.py` | Python: `install_error_handlers` (HTTP errors, 422, anything unhandled → 500), `ApiError` for a specific code, `problem` |
| `services/document-service/.../error/Problems.kt`, `services/admin-service/.../error/Problems.kt` | `problemResponse` for handlers, `refused` for controllers, `writeProblem` for filters, which run outside the advice |
| `NoProblemInstance` (same files) | removes the `instance` Spring MVC adds to a handler's problem: the path behind the gateway's rewrite |
| `RefusedException`, `notFound` (same files) | a refusal a controller decides on where its return type is the resource: thrown with status and code, answered by the handler |
| `services/*/.../error/GlobalExceptionHandler.kt` | exception → status, code, sentence; a constraint is mapped by its name, anything unknown is a 500 |
| `services/api-gateway/.../error/Problems.kt` | `writeProblem`, the one way a gateway filter or handler ends a request with an error; `genericProblem`, the code and sentence of a status without a code of its own |
| `services/api-gateway/.../error/EmptyRefusalFilter.kt` | a body for a refusal the framework ends without one (firewall 400, rate limiter 429); never touches a backend's response |
| `services/api-gateway/.../error/UnexpectedErrorHandler.kt` | every error nothing else answered: its own status with the generic code, else 500; it is the `ErrorWebExceptionHandler`, so Boot's is not registered; logs the path without the query string and the exception through `loggable` |
| `services/web-ui/src/lib/problem.ts` | `problemOf`: the `code` and `detail` of a response body |

The three `Problems.kt` are copies ([open decisions](../MENTAL-MODEL.md#8-decisions-index)).

### Logging

The idea to own: a line is found by a field, never by its text. In compose every service
writes one JSON object per line with ECS names ([contract](../../contracts/log-fields.md));
`requestId` is the join key between the gateway and the backend it forwarded to.

| Step | Where |
|---|---|
| The gateway chooses the request id and writes it to the Reactor context | `RequestCorrelationFilter` |
| Reactor copies registered context keys into the MDC around each operator (`spring.reactor.context-propagation: auto`) | `logging/LogContext.kt` |
| The tenant and user ids join the context once the token's claims are read | `TenantFilter` |
| One access line per answered request, written at commit | `logging/AccessLogFilter.kt` |
| A backend puts the forwarded `X-Request-Id` in the MDC, then the verified tenant and user | `RequestContextFilter`, `InternalAuthFilter` (document-service, admin-service) |
| The format: JSON when `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`, else the text pattern | `docker-compose.yml`; `logging.pattern.console` in each `application.yml` |

A gateway line written outside the filter chain (a `WebExceptionHandler`, the access line of a
request an error handler answered) is outside the context that carries the ids; it takes them
from the exchange's attributes (`LogContext.withIds`). `LOG_LEVEL` sets the level of
`com.docintel`; the access logger keeps INFO.

Python, the same fields by other means:

| Step | Where |
|---|---|
| One handler on the root logger; uvicorn's loggers lose their own handlers and propagate to it; `warnings.warn` is captured | `configure_trace_logging(service=…)` in `docintel_common/tracing.py`, called by each service's `main.py` |
| The ids live in context variables, set from `X-Request-Id` by each service's HTTP middleware and again with the verified tenant and user | `TraceContext`; the HTTP middleware in each `api/main.py`; `require_internal_token` (ingestion-service, data-loader), `require_tenant` (rag-service `api/dependencies.py`) |
| A filter copies them onto every record; the formatter writes JSON when `LOG_FORMAT=ecs` | `TraceLogFilter`, `EcsJsonFormatter` |

analytics-service has no request-id middleware, so its lines carry no `requestId`.

### Tracing

The idea to own: a span exists because an observation exists. Spring's HTTP server and client
observations already feed the request timers; with tracing on, the same observations become
spans and a client observation writes `traceparent` into the call. A client that is not given
the `ObservationRegistry` makes no span and sends no header, so the trace ends there without an
error ([ADR-0013](../../adr/0013-traces-to-tempo.md)).

```mermaid
sequenceDiagram
  participant C as caller
  participant GW as api-gateway
  participant ADM as admin-service
  participant AN as analytics-service
  participant T as Tempo
  C->>GW: GET /api/v1/tenants/acme/usage
  Note over GW: server span, new trace id
  GW->>ADM: traceparent (client span)
  Note over ADM: server span, same trace id
  ADM->>AN: traceparent (client span)
  Note over AN: server span, same trace id
  GW-->>T: spans, OTLP/HTTP, in batches
  ADM-->>T: spans
```

| Step | Where |
|---|---|
| Switch, sampling and endpoint, all from the environment; off by default (no export, no header; log lines then carry local ids) | `management.tracing.*`, `management.otlp.tracing.endpoint` in each Kotlin `application.yml`; `TRACING_ENABLED`, `TRACING_SAMPLING_PROBABILITY`, `OTLP_TRACES_ENDPOINT` in `docker-compose.yml` |
| Observations that would only add noise are not made: scheduled tasks, Spring Security's filter chain | `management.observations.enable.*` in each `application.yml` |
| A caller's `traceparent`, `tracestate` and `baggage` are dropped before the server span is made: a trace starts at the gateway | `config/EdgeTraceHeaders.kt` (api-gateway) |
| Actuator spans are dropped at export; every exporter is wrapped so that a URL loses its query string and an exception its message and stack trace | `config/TracingConfig.kt` (`ScrubbedSpanExporter`) in each Kotlin service |
| The gateway's proxied call is a client span with the route id | Spring Cloud Gateway, no code here |
| A backend's own call is a client span because its client holds the registry | `DocumentServiceClient`, `RagServiceClient`, `AnalyticsServiceClient` (admin-service); `VectorStoreClient` (document-service) |
| `traceId` and `spanId` reach the MDC, and so every log line of the request | Micrometer Tracing; in the gateway through the same Reactor context propagation as §Logging |
| Python: one call sets up the provider, the exporter behind the scrubber, and the FastAPI, httpx and httpx2 (OpenAI SDK) instrumentation; `/health` and `/metrics` are not traced | `configure_tracing(app, service=…)` in `docintel_common/telemetry.py`, called beside `configure_trace_logging` in each service's `main.py` |
| Python: a call made outside any request starts no trace and is sent marked not sampled | `_requests_only` (the sampler) in `telemetry.py` |
| Python: work handed to `run_in_executor(None, …)` stays in the request's trace | `carry_trace_into_executor_threads()`, called in the lifespan of rag-service and ingestion-service |
| Python: a pool of the service's own carries the trace | `thread_pool(…)`: ingestion-service's processing pool (`stream_worker.py`) |
| An event queued under a span carries that span as `traceparent`; handling an entry is a consumer span `<stream> process` under it | Kotlin: `messaging/EventSpans.kt`, used by `DocumentOutbox`, `FilesAvailableConsumer`, `IngestionCompleteConsumer`. Python: `traceparent_for_new_event` (`messaging.py`), `handling_event` (`telemetry.py`) around `_handle_message` in ingestion-service |
| Python: `traceId` and `spanId` of the current span on each JSON line | `EcsJsonFormatter` via `current_trace_ids()` |
| The store: one Tempo container, 72 h on a volume, read through Grafana's `Tempo` data source | `config/tempo/tempo.yaml`, `config/grafana/provisioning/datasources/tempo.yml` |

What is not traced: from the Kotlin services, calls to Zitadel, OPA and Qdrant; from any
service, Postgres, Redis, ClickHouse and the object store (a Python service's httpx calls to
Qdrant, OPA and the model runtime are spans); and the consumers that only store what they
read (analytics-service's query events, the progress stream): their events carry the trace id,
no span is made for handling them.

### Query traces in Langfuse

The idea to own: Langfuse and Tempo are both fed through OpenTelemetry and must not see each
other's spans. A Langfuse observation holds the question and the answer, which a request span
may never hold ([ADR-0015](../../adr/0015-langfuse-apart-from-request-traces.md)).

| Step | Where |
|---|---|
| One Langfuse client per process, with a tracer provider that is not the process-wide one; off without `LANGFUSE_PUBLIC_KEY` and `LANGFUSE_SECRET_KEY` | `LangfuseTracer` in `services/rag-service/src/tracing.py`, created in the lifespan of `src/api/main.py` |
| A query opens one root observation `rag_query` with the question, the user, the conversation as session and the tenant as tag; its trace id is derived from the request id | `LangfuseTracer.start_trace` |
| The id is stored in the query event and is what the feedback review links to | `RAGService.stream` (`outcome.trace_id`), `trace_url` in analytics-service-py `src/main.py` |
| The answer and the source count are set when generation ends; an error event sets level `ERROR` and its code | `RAGService._stream`, `RAGService.stream` in `src/pipelines/query.py` |
| The observation is ended on every exit of the stream (completion, early return, error, client gone); it is sent in batches from a background thread and flushed at shutdown | `RAGService.stream` (`finally`), `LangfuseTracer.shutdown` |

### Tenancy and internal auth

The idea to own: **identity is decided once, at the gateway, from the validated JWT, and signed;
a backend acts on what a signature vouches for and on nothing else.** Two credentials exist: the
gateway's identity token, which carries a whole user identity for one backend for a minute, and
the service token one backend sends another, signed with the caller's own key, which carries the
caller's name and a tenant and no user or role. Each backend lists the services it accepts;
admin-service lists none
([contract](../../contracts/internal-auth.md), [ADR-0003](../../adr/0003-gateway-signed-identity.md),
[ADR-0004](../../adr/0004-per-service-keys.md)).

Gateway filter chain for a routed request (order values in brackets):
1. `RequestCorrelationFilter` [WebFilter, `HIGHEST_PRECEDENCE`, ahead of the security chain's
   -100] keeps a client `X-Request-Id` only if it is 1–64 characters of `[A-Za-z0-9._-]`, else
   sets a UUID, so only that shape reaches logs, backends and the identity token. It runs
   first so that every error, a 401 from security included, carries the same id: it is stored in
   the exchange attribute `REQUEST_ID_ATTRIBUTE`, which `writeProblem` reads, and set as the
   response header at commit.
2. Spring Security takes the access token from the `Authorization` header or, without one,
   from the browser session the cookie names (`SessionAccessTokens`; "Browser session at the
   gateway" below) and verifies it: signature against the IdP's JWKS
   (`ZITADEL_JWK_SET_URI`, the in-network address), `exp` (required)/`nbf`, `iss` equal to
   `ZITADEL_ISSUER_URI` (the public URL, `http://localhost:9095` in compose) and
   `ZITADEL_PROJECT_ID` among the `aud` values. None or invalid → 401 `UNAUTHORIZED`; JWKS
   unreachable for a key not yet cached → 503 `SERVICE_UNAVAILABLE`, since the token was never
   checked. A blank issuer, audience or key-set URI stops the gateway at startup
   (`JwtProperties`): a blank value would switch its check off. A verified token is cached by hash
   and served from the cache only while its `exp` is after the injected `Clock`. There is one
   security chain for every profile.
3. `TenantFilter` [-100] removes every inbound header named `X-User-*`, `X-Tenant-*`, `X-Org-*`
   or `X-Internal-*` (any case) and the `Cookie` header, then sets `X-Tenant-Id`, `X-User-Id/-Email/-Name`,
   `X-User-Role`, `X-User-Roles` and `X-User-Clearance` from the claims. Prefix stripping, not a
   list, so no client-chosen name in those families survives; the headers it sets feed step 4
   and OPA, and are forwarded for traces only. `X-User-Role` is the action's `role` claim when it is
   `platform_admin`, `tenant_admin` or `tenant_user`, else `tenant_user` (`CoarseRole`). A JWT
   without a non-blank `tenant_id` gets 403 `TENANT_CLAIM_MISSING`: a fallback tenant would pool
   every such caller into one tenant's data. A `tenant_id` that is not a tenant id
   (`TenantId`, [contract](../../contracts/tenant-id.md)) gets 403 `TENANT_CLAIM_INVALID`: the
   id is put into bucket names, collection names and URLs by the backends.
4. `InternalIdentityFilter` [-99] adds `X-Internal-Identity`: a JWS (ES256) over tenant, user,
   coarse role, permissions, clearance, email, name and request id, with `aud` = the backend the
   route names in `metadata.audience` and `exp` 60 s ahead. The private key
   (`INTERNAL_IDENTITY_PRIVATE_KEY`) exists in the gateway only; a missing or malformed key, or a
   route without a known audience (`RouteAudienceCheck`), stops the gateway at startup.
5. `OpaAuthorizationFilter` [-98] asks OPA whether the caller's permissions (`X-User-Roles`)
   open the method and path, and whether a tenant path (`/api/v1/tenants/{tenant}/...`,
   `/api/v1/admin/cache/clear/{tenant}`) names the caller's own tenant. Decisions are cached
   60 s by method, path with id segments replaced by `*` (the tenant segment kept verbatim),
   permissions and tenant. A denial or an OPA outage → 403 `FORBIDDEN`. OPA reads the raw path;
   it can, because Spring Security's firewall has already answered 400 to `//`, `/./`, `/../`,
   `;` and encoded `/` or `.`.
6. Route filters: the rate limiter (429 `TOO_MANY_REQUESTS`).
7. `QuotaEnforcementFilter` [1000], on routes with `metadata.quota: queries`, counts a query
   against the tenant's daily quota → 429 `QUOTA_EXCEEDED` when used up; no limit published, or
   no answer from Redis within 1 s → the query passes uncounted ([Quotas](#quotas)). It runs
   after the rate limiter so that a query refused there takes no unit.
8. `UpstreamCallFilter` [10001] and the proxied call
   ([Gateway edge](#gateway-edge-timeouts-breakers-actuator)).

A backend authenticates every request outside its open paths (health, metrics, API docs, plus
rag-service's `/`) in one place: `InternalAuthFilter` in document-service and admin-service,
`authenticate_request` (`docintel_common.internal_auth`) behind each Python service's
`require_internal_token`.

| Request carries | Verified how | Caller | Identity |
|---|---|---|---|
| `X-Internal-Identity` | ES256 signature against `INTERNAL_IDENTITY_PUBLIC_KEYS`; `typ`, `iss`, `aud` = this backend only, `exp`/`iat`, lifetime ≤ 5 min | GATEWAY | the token's claims |
| `X-Internal-Service-Token` (and no identity token) | ES256 signature against the keys of an issuer listed in `INTERNAL_SERVICE_PUBLIC_KEYS`; `iss` = that issuer, `typ`, `aud` = this backend only, `exp`/`iat` | SERVICE | the calling service's name and the `tenant` claim; no user, role `tenant_user`, no permissions |
| neither, or one that fails | | | 403 `FORBIDDEN`; the reason is logged, not returned |

After that point no identity header of the request is read. The Kotlin services continue the
chain with `IdentityHeaderRequest`, which answers `X-Tenant-Id`, `X-User-*` and `X-Org-*` from the
verified caller and hides the inbound values, so controllers keep their `@RequestHeader`
parameters; the Python services pass a `VerifiedCaller`. An invalid identity token is refused
even beside a valid service token. The log context (`tenantId`, `userId`) is `-` until
verification succeeds.

The signed coarse role decides how far a request reaches:

| Role of the verified caller | Postgres (RLS via `TenantContextFilter` → `app.user_role`) | analytics `/analytics/*` reads |
|---|---|---|
| `platform_admin` (a GATEWAY caller only) | every policy lets it through: all tenants' rows | global aggregates |
| anything else, and every SERVICE caller | the caller's tenant only | the caller's tenant; none → 403 |

Because the gateway forwards the `role` claim, platform admins see global admin-service stats, the
full tenant list and global analytics, not only their own tenant's. `default` is an ordinary tenant
id everywhere: no backend substitutes it for a missing tenant.

**What a backend checks itself.** OPA decides which role may call a route; a route or policy that
is missing or wrong there must not open a backend, so each backend repeats the coarse checks
([contract](../../contracts/internal-auth.md), Caller kind):

| Check | Where | Refusal |
|---|---|---|
| a tenant is present | Kotlin `TenantContextFilter` (after `InternalAuthFilter`, order in `FilterOrder`); Python `require_tenant` / `get_tenant_id` / `require_internal_token` | 403 `TENANT_IDENTITY_MISSING` |
| path tenant = caller tenant, unless platform admin | admin-service `TenantScopeInterceptor`; rag-service `require_path_tenant_scope`; ingestion `authorise_vector_delete` | 403 `TENANT_SCOPE_VIOLATION` |
| platform admin only | admin-service `@PlatformOnly` → `PlatformOnlyInterceptor` → `PlatformAccessPolicy`; rag-service `require_platform_scope` | 403 `PLATFORM_ADMIN_REQUIRED` |
| the caller has a user | rag-service `require_user`; analytics feedback; admin-service `/users/me/preferences` (`GlobalExceptionHandler.handleMissingHeader`) | 403 `USER_IDENTITY_MISSING` |
| conversation belongs to the signed user | rag-service `src/db.py` `_find_owned`, used by every conversation function | 404, as for a missing id |

admin-service refuses every SERVICE caller (it lists no issuer); elsewhere a SERVICE caller runs
as `tenant_user` of the tenant in its token, whatever role, user or tenant header it sends.

Who signs for whom is configuration, one key pair per caller (`SERVICE_KEY_<NAME>` /
`SERVICE_PUBKEYS_<NAME>` in `.env`, mapped by `docker-compose.yml`):

| Caller (issuer) | Calls | Why |
|---|---|---|
| `admin-service` | document-service, rag-service, analytics-service-py | the steps of a tenant's deletion (`TenantDeletionSteps`); tenant usage |
| `document-service` | ingestion-service | vector deletion (`VectorStoreClient`) |
| `ingestion-service`, `data-loader` | document-service | document registration and status (`document_client.py`) |
| `operator` | data-loader, host port | `scripts/seed-data.sh`, `tests/integration`; signed by `scripts/lib/service_token.py` |

A thread or task that serves no verified request has no tenant (`TenantContextHolder.NO_REQUEST`,
the `ContextVar` defaults in rag-service `src/context.py`), which row-level security matches to no
row; schedulers elevate to `platform_admin` explicitly. data-loader and analytics take the
tenant of a write only from the verified caller; a body `tenant_id` is ignored. What remains
open: a listed caller may call any route of its callee that needs no user or platform role
(open decision, §8).

Per-tenant isolation behind the gateway:
- PostgreSQL row-level security, with session variables set by `TenantAwareDataSource`;
- per-tenant Qdrant collections (`documents_{tenant}`);
- per-tenant buckets.

Admin authorisation answers two separate questions
([contracts/admin-authorisation.md](../../contracts/admin-authorisation.md)):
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
| create tenant | row exists? → reserve org id (none for a retired id) → `ensureTenantOrganisation`: find the org by name or create it with the reserved id; grant it the project unless it holds the grant → one transaction: tenant row + model profiles → bucket (best-effort) | 409 `TENANT_ALREADY_EXISTS` (row exists), 409 `TENANT_ID_RETIRED` (a deleted tenant's id), both before any remote call; 409 `TENANT_ORG_CONFLICT` (an org of that name with another id, or deactivated; never granted) | 502; no tenant row; an org created before a failed grant stays and a retry, reusing the reserved id, finds it and adds only the grant |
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

Qdrant has one API key shared by every caller (Config and secrets, above): it stops a process
that merely reaches port 6333, not a service that holds the key from reading another tenant's
collection.

| File | Role |
|---|---|
| `services/api-gateway/.../config/SecurityConfig.kt` | the one security chain: JWT everywhere on 8080 but `/health` and `/openapi.json`; actuator only on the management port; 401/403 problems, 503 when the JWKS is unreachable; CORS |
| `services/api-gateway/.../config/JwtDecoderConfig.kt` | the one `ReactiveJwtDecoder`: Nimbus with `exp`-required, timestamp, issuer and audience validators; JWKS fetch failure → `KeySetUnavailableException` |
| `services/api-gateway/.../config/JwtProperties.kt` | `docintel.security.jwt.{issuer,audience,jwk-set-uri}`; blank → startup failure |
| `services/api-gateway/.../config/CachingReactiveJwtDecoder.kt` | Caffeine cache of verified tokens keyed by hash; never serves one past `exp` |
| `services/api-gateway/.../filter/RequestCorrelationFilter.kt` | `X-Request-Id` shape check or a fresh UUID; the one id for forwarding, the `rid` claim, response header and problem documents |
| `services/api-gateway/.../filter/TenantFilter.kt` | header stripping by prefix; claims → identity headers; `TENANT_CLAIM_MISSING` |
| `services/api-gateway/.../filter/CoarseRole.kt` | `role` claim → the three values forwarded as `X-User-Role` |
| `services/api-gateway/.../filter/InternalIdentityFilter.kt`, `InternalIdentity.kt` | per-request identity token: claims from `TenantFilter`'s headers, audience from the route, `InternalIdentitySigner` |
| `services/api-gateway/.../config/InternalIdentityProperties.kt`, `RouteAudienceCheck.kt` | private key parsed and checked at startup (P-256, never echoed); every route must name a known audience |
| `services/api-gateway/.../error/Problems.kt` | the problem document of every gateway-emitted error |
| `services/{document,admin}-service/.../filter/InternalAuthFilter.kt` | identity token or service token required on every non-actuator, non-docs path; caller kind; verified log context |
| `lib/docintel-identity-kotlin/.../InternalIdentityVerifier.kt` | the checks of the identity token, each with a logged reason |
| `lib/docintel-identity-kotlin/.../SignedTokenChecks.kt` | what both tokens share: size, shape, `alg`, `typ`, `crit`, signature against a key list, whole-second times, `iss`/`aud`/lifetime |
| `lib/docintel-identity-kotlin/.../ServiceToken.kt` | `ServiceTokenVerifier` (a signature by a listed issuer that names itself) and `ServiceTokenSigner` (outbound calls) |
| `lib/docintel-identity-kotlin/.../IdentityHeaderRequest.kt` | identity header names answered from the verified caller only |
| `services/{document,admin}-service/.../config/InternalIdentityProperties.kt` | gateway public keys, the trusted-service list and this service's signing key parsed at startup; the audience this service accepts |
| `lib/docintel-common/docintel_common/internal_auth.py` | `authenticate_request`, `verify_identity_token`, `verify_service_token`, `sign_service_token` and the key loaders for the Python services |
| `lib/docintel-common/docintel_common/identity_testing.py` | `TestGateway` and `TestService`: the signers every Python service's tests use; not imported by service code |
| `scripts/lib/service_token.py` | the operator's signer: standard library plus `openssl`, the key on an inherited pipe |
| `scripts/lib/setup-common.sh` `ensure_service_key_pairs` | one key pair per name in `SERVICE_KEY_NAMES`, written to `.env` once |
| `lib/docintel-identity-kotlin/.../TenantId.kt` | the tenant-id rule where an id enters; one copy, built into api-gateway, admin-service and document-service |
| `docs/contracts/internal-auth.vectors.json` + `scripts/check-identity-vector-copies.sh` | tokens the Kotlin signer and all verifiers are tested against; CI diffs the per-module copies |
| `services/{document,admin}-service/.../tenant/TenantContextFilter.kt` | the verified tenant, role and user → RLS session variables |
| `services/data-loader/src/api/main.py`, `services/analytics-service-py/src/main.py`, `services/ingestion-service/src/api/main.py`, `services/rag-service/src/api/dependencies.py` | `require_internal_token`, a thin dependency over `authenticate_request`; the audience constant |
| `services/analytics-service-py/src/main.py` `_resolve_tenant` | tenant scope of aggregate reads |
| `services/analytics-service-py/src/tenant_data.py` + `require_admin_service` in `src/main.py` | one tenant's query totals and the removal of its rows (`ALTER TABLE … DELETE`, queued for every table, then waited for), for admin-service only |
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

### Query pipeline: one service object, many requests

The idea to own: **`RAGService` is built once per process and every query runs through it at the
same time, so anything that describes one request travels with the request and never sits on
`self`.** A value stored on the object by one request is read by whichever request finishes next:
token counts, cost and trace ids were attributed to the wrong query that way, and a cache hit
reported the cost of the query before it.

| What one request produces | Where it lives |
|---|---|
| what the client sees, in order | `PipelineEvent`s yielded by `RAGService.stream` |
| what the caller needs afterwards for metrics and the analytics event (tokens, cost, trace id, thinking truncated) | the `QueryOutcome` the caller creates and passes as `outcome=`; `stream` also keeps its retrieval and rerank facts there, which callers take from the `MetadataEvent`s |
| why a stage failed | the log line, with `query_id`; the client gets an `ErrorCode` ([contract](../../contracts/query-errors.md)) |

| File | Role |
|---|---|
| `services/rag-service/src/events.py` | `QueryOutcome`, `ErrorCode` with its fixed messages, `ErrorEvent`, `PipelineError` |
| `services/rag-service/src/pipelines/query.py` | `stream` fills the outcome and yields `ErrorEvent(code)`; `query` drains it and raises `PipelineError` |
| `services/rag-service/src/api/main.py` | one `QueryOutcome` per request; `_serialize_sse` writes `error` + `code`; `/query` raises `ApiError(500, code, fixed sentence)` |

**Outbound calls of a query.** What a dead or hanging dependency costs one query:

| Call | Bound | On failure |
|---|---|---|
| query embedding (LMForge, OpenAI client) | `LLM_EMBED_TIMEOUT_S` 10 s per attempt, `LLM_EMBED_MAX_RETRIES` 1; the client retries timeouts, connection errors, 408, 409, 429 and 5xx with jittered backoff, so about 21 s at worst, longer if the server sends `Retry-After`; twice that when query expansion embeds a second query (library default was 30 s × 6 attempts) | `EMBEDDING_FAILED` |
| rerank (LMForge) | 15 s for the whole call including its one retry; nothing while the circuit breaker (`src/components/circuit_breaker.py`) is open | degraded: retrieval order, no relevance gate ([contract](../../contracts/reranker.md#bounds-on-a-failing-lmforge)) |
| access check of the retrieved chunks (OPA) | one request per query, 1 s (no breaker yet) | `ACCESS_CHECK_FAILED`: without a decision nothing is answered |
| query expansion | `rag_query_expansion_timeout_s` 2 s | original query only |
| rewriting a follow-up question (the answering model) | `RAG_FOLLOW_UP_TIMEOUT_S` 5 s, waiting for a model slot included | searched for as typed |

**A question inside a conversation.** "What about part-timers?" names nothing that can be
searched for. `RAGService._search_question` asks the model for a question that stands alone
(`FollowUpRewriter`, `src/components/query_transform.py`) and that one is embedded and
reranked. Everything the user sees, and the prompt, keep the user's own words, so a bad rewriting
can miss a document but not change what was asked.

| Decision | Reason |
|---|---|
| the model that answers also rewrites, and writes the conversation's summary | it is the only chat model known to be installed and loaded; `LLM_EXPANSION_MODEL` is not installed by setup and serves query expansion only |
| both take one of the `LLM_CONCURRENCY_LIMIT` slots; a conversation has one summary in progress at most, of ten messages at most | on a local engine they would otherwise slow the answers being written; a conversation that was never summarised catches up turn by turn |
| the prompt shows the last exchange apart from the earlier ones | in one block the model took "it" for the first subject of the conversation |
| the rewritten question is in the query's Langfuse trace (`search_question`), never in a log | it is user content |
| text of an earlier answer, hence of a document, can steer the rewriting | it changes only what is searched for: the ACL filter and OPA decide what is readable as before |

Measured with the `Follow-ups:` golden suites (29 answerable follow-ups): the right document is
found for 28 with the rewriting and for 11 without, at about 1.2 s per follow-up on the reference
Mac. `rag_follow_up_questions_total{result}` counts rewritten, unchanged, failed and timed-out ones.
Switch: `RAG_REWRITE_FOLLOW_UPS`.

**What a question is not put through.** Both were measured with the golden set (130 questions, 715
documents) and left out; measure again before adding either.

| Left out | Result |
|---|---|
| classifying the question and searching only that document type | 4 of the 90 questions with a known document found nothing, because the guess hid it; without the guess every one was found again, as with the right type given, and the median question takes 2.1 s instead of 2.8 s. The cost: a question that names no subject ("can the contract be renewed?") can find nothing unless the request names a type. A type named in the request still limits the search, and the answer cache keeps its answers apart |
| the embedding model's query instruction (`Instruct: … Query: …`) | vector search alone, 61 questions: 1 ranked better and 1 worse with the general wording, 1 and 3 with one written for this product |

**Who a query may read from.** A document's ACL is on each of its chunks
([contract](../../contracts/document-acl.md)); the tenant boundary is the collection, the ACL
decides within it. The rule is applied three times, because each place can leak on its own:

| Step | What it prevents | Where |
|---|---|---|
| retrieval | an unreadable chunk becoming a candidate, and unreadable chunks using up the top k so the caller gets fewer or worse results | `acl_filter` in `src/components/retrieval.py`: the rule as a Qdrant filter |
| before reranking | an answer resting on a query filter alone; one decision per retrieval, logged as a `RetrievalAuditEvent` (a cache hit skips it and is not audited) | `src/components/opa.py` → `docintel.chunk.allowed` (`config/opa/policies/docintel_chunk.rego`); a denial here means the two disagree and is logged at WARNING |
| cache | one caller's answer reaching a caller who could not read what it was built from | `src/components/cache.py`: entry = asker's role and clearance + the chunks' ACLs; checked with `acl_permits` on a hit. `RAGService.stream` uses the cache only without conversation history: a follow-up answer repeats earlier turns, which no entry describes |

The caller is `UserContext` (`docintel_common.security`), built from the signed identity in
`extract_user_context`: `role` is the coarse role the lists name, `roles` the permissions routes
need, `clearance` is `None` when the identity has none, and then nothing is readable. The three
implementations are held to `acl_permits` by `tests/test_document_acl.py`, which runs every
reader against every ACL on a real Qdrant and a real OPA.

### Alerting

The idea to own: a rule is code, and it can be wrong in a way nothing shows: a rule that reads
a metric no service exports is healthy and silent for ever. Each rule therefore has a unit
test fed with series named and labelled as the services export them.

```mermaid
flowchart LR
  S[services /metrics] -->|scrape 15 s| P[Prometheus]
  P -->|rule true for its hold time| A[Alertmanager]
  A -->|group, inhibit, repeat; critical: priority=urgent| N[ntfy :2586, topic docintel-alerts]
  N --> PH[ntfy app / browser]
  A -.->|or, when set| W[ALERT_WEBHOOK_URL]
  A -.-> UI[UI :9093, Grafana]
```

| Step | Where |
|---|---|
| The rules: what fires, after how long, with which severity | `config/prometheus/rules/docintel.yml` |
| Their unit tests, the validity and routes of the Alertmanager configuration, and the ntfy server as configured | `config/prometheus/tests/docintel_test.yml`, `scripts/check-alert-rules.sh` (CI job "Alert rules") |
| Prometheus sends firing alerts on | `alerting` in `config/prometheus/prometheus.yml` |
| One notification per alert name and service after 30 s, repeated every 4 h while firing, and one when it resolves; a `ServiceDown` silences the same service's warnings | `config/alertmanager/alertmanager.yml` |
| The destination: the bundled ntfy server with `NTFY_ALERT_TOKEN`, or `ALERT_WEBHOOK_URL` with `ALERT_WEBHOOK_TOKEN` only; written at start to the files the receivers read, critical alerts to the same URL with `priority=urgent` | `config/alertmanager/start.sh`, `.env.example`, [ADR-0018](../../adr/0018-alerts-to-ntfy.md) |
| Who may publish and read on the ntfy server: anonymous read-only, user `alertmanager` writes `docintel-alerts` with its token | `config/ntfy/server.yml`, `NTFY_AUTH_TOKENS` in `docker-compose.yml`, `ensure_ntfy_alert_token` in `scripts/lib/setup-common.sh` |

| Alert | Fires when | Severity |
|---|---|---|
| `ServiceDown` | a scrape target has not answered for 1 min. For `redis` and `postgres` the target is the exporter, not the store: a stopped Redis behind a running exporter does not fire it | critical |
| `GatewayHighErrorRate` | more than 5 % of gateway responses are 5xx for 2 min, at 0.1 requests a second or more | warning |
| `RagHighErrorRate` | more than 5 % of rag-service responses are 5xx for 2 min, at 0.1 requests a second or more | warning |
| `RagHighLatency` | rag-service's p99 request time (a streamed answer to its last byte) is above 30 s for 5 min, at 0.1 requests a second or more | warning |
| `RagLLMQueueFull` | more than 5 requests wait for a model slot for 1 min | warning |
| `RedisMemoryHigh` | Redis is above 70 % of `maxmemory` for 5 min | warning |
| `AnalyticsRetentionNotApplied` | analytics-service has not set its ClickHouse schema and retention TTLs for 15 min (ADR-0016) | warning |

The webhook body is Alertmanager's own JSON; a chat tool that wants another shape needs a
relay or its own receiver type in `alertmanager.yml`. Alertmanager is on the `monitoring`
network only and published on loopback, like Prometheus.

### Quotas

The idea: limits are admin data, but each is counted where the thing counted is known; Redis
carries the limits between them, and a limit that is missing never refuses anything
([ADR-0017](../../adr/0017-quotas.md), [contracts/quotas.md](../../contracts/quotas.md)).

```mermaid
sequenceDiagram
  participant A as admin-service
  participant R as Redis
  participant G as gateway
  participant Q as rag-service
  participant D as document-service
  A->>R: SET quota:{t}:limit:* EX 15 min (change, startup, every 5 min)
  G->>R: script: GET limit, INCR day count, EXPIREAT 00:00 UTC
  alt over the limit
    G-->>G: 429 QUOTA_EXCEEDED, Retry-After
  else counted
    G->>Q: POST /query
    Q-->>G: status
    G->>R: DECR day count unless a 2xx was sent
  end
  D->>R: GET quota:{t}:limit:documents (upload adding a document)
  D->>D: count before storing; in the transaction advisory lock, row lock, count, 403 DOCUMENT_QUOTA_EXCEEDED or insert
```

| File | Role |
|---|---|
| `services/admin-service/.../service/QuotaLimitPublisher.kt` | writes ACTIVE tenants' limits with their TTL; Redis failure → logged, `false` |
| `services/admin-service/.../scheduler/QuotaLimitSweep.kt` | startup and every `docintel.quotas.publish-interval`, as the platform (row-level security) |
| `services/admin-service/.../config/QuotaProperties.kt` | interval and TTL, TTL ≥ 2 intervals |
| `services/api-gateway/.../filter/QuotaEnforcementFilter.kt` | the counting script, refund, 429, metric `docintel_quota_checks_total` |
| `services/api-gateway/src/main/resources/application.yml` | `quota: queries` in the metadata of the two query routes: the only requests counted |
| `services/admin-service/.../db/migration/V10__tenant_quota_constraints.sql` | quota columns `NOT NULL` and `≥ 0` |
| `services/document-service/.../service/DocumentQuota.kt` | reads the documents limit (missing, non-numeric or Redis failing → none), counts under the lock, metric `kind=documents` |
| `services/document-service/.../service/DocumentService.kt` `uploadDocument` | which uploads are checked (adds a document) and where (before the PUT, then in the transaction) |
| `services/document-service/.../repository/DocumentRepository.kt` | `countByTenantIdAndStatusNot`, `lockTenantDocumentQuota` (`pg_advisory_xact_lock`) |

A unit is given back unless rag-service's 2xx headers reached the gateway: the backend
answered 4xx/5xx, the connection failed (502), or the client went away before the answer began.
A stream that began with 200 stays counted, however it ends.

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
4. `UpstreamErrorHandler` (the first of the gateway's own `WebExceptionHandler`s) answers only an
   `UpstreamCallException`: 504 `UPSTREAM_TIMEOUT`, 503 `UPSTREAM_UNAVAILABLE` for a refused or
   unresolvable backend or an open breaker, 502 `UPSTREAM_CONNECTION_LOST` for a connection
   closed or reset before the response headers. A failure raised before routing never passes
   through `UpstreamCallFilter`, so it is not an `UPSTREAM_*` answer: `UnexpectedErrorHandler`
   makes it a 500 `INTERNAL_ERROR`. The shared Redis is the exception to "a dependency down fails the request": the
   rate limiter and the quota filter wait at most 1 s for it and then let the request through
   uncounted ([ADR-0012](../../adr/0012-redis-outage-at-the-gateway.md)).

A resolved address is used for new connections for 5 s only: the gateway resolves a backend,
OPA and the IdP by name, and Docker's DNS lets a client keep the answer for 600 s. A recreated
container can come back with another address, so every outbound client comes from
`BackendAddresses` (`client()`; the route client through `bounded`), which looks a name up again
after `GATEWAY_BACKEND_DNS_TTL`. The route client's pool closes a connection idle for
`GATEWAY_POOL_MAX_IDLE` (30 s), so one to a backend that went away without closing it is not
handed to a request; a connection in use keeps its address until it closes.

**The caller gives an idle connection up before the server closes it.** A request sent on a
connection the server is closing at that moment is lost, so for every pooled HTTP connection
between two of our containers whose server closes idle ones:

| Caller | gives up after | Server | closes after |
|---|---|---|---|
| gateway | 30 s (`GATEWAY_POOL_MAX_IDLE`) | Python services | 75 s (`--timeout-keep-alive` in each Dockerfile; uvicorn's default is 5 s) |
| document-service `VectorStoreClient` | 30 s | ingestion-service | 75 s |
| gateway's own calls, admin-service `ZitadelService` | 30 s | the IdP's proxy (nginx) | 65 s |
| rag-service, ingestion-service | 2 s (`connection_options()` in `docintel_common.vector_store`) | Qdrant | about 5 s, not configurable |
| admin-service, document-service (`QdrantProperties.restTemplate()`) | at once: a connection per call | Qdrant | |

`SimpleClientHttpRequestFactory` is no way to call Qdrant: the JDK keeps a connection for 5 s
too, even when the request says `Connection: close` and the answer does not, and it does not
repeat a POST or DELETE as Spring sends them (streamed). For our own services, which keep one
for 60 s or more, it is fine.

The price: an expired address is not used while DNS is unreachable. A new connection made more
than 5 s after the last lookup needs DNS to answer, and waits up to 5 s for it before failing
(the 2 s connect timeout starts after the lookup). Before, a DNS outage shorter than 600 s went
unnoticed.

Accepted trade-off: the breaker is per backend, not per tenant. One tenant's bodiless requests
that stall a backend open its breaker for every tenant for 15 s; slow uploads cannot.

Codes, values and the responses outside the problem document:
[contracts/gateway-errors.md](../../contracts/gateway-errors.md).

Actuator is on the management port 9080, which compose does not publish: Prometheus scrapes
`api-gateway:9080/actuator/prometheus`, the image healthcheck polls `localhost:9080/actuator/health`.
The public health check is `GET /health` on 8080 (OPA and Redis status, no token); `start.sh`,
`test.sh`, the integration harness and `integration-tests.yml` poll it.

| File | Role |
|---|---|
| `services/api-gateway/src/main/resources/application.yml` | the one route table (every profile), timeouts, `resilience4j.circuitbreaker.configs.upstream`, management port |
| `services/api-gateway/.../filter/UpstreamCallFilter.kt` | marks errors of the proxied call; per-backend breaker around it (SSE routes excluded); breaker name |
| `services/api-gateway/.../error/UpstreamFailure.kt` | which error is a timeout, an unreachable backend, a lost connection or an open breaker; which counts against the breaker, by method; `UpstreamCallException` |
| `services/api-gateway/.../error/UpstreamErrorHandler.kt` | 504/503 problems for `UpstreamCallException` only |
| `services/api-gateway/.../config/BackendAddresses.kt` | the bound on a resolved address, on the route client (`HttpClientCustomizer`); `client()` makes the OPA client (`GatewayConfig`), the key-set client (`JwtDecoderConfig`, connect 2 s, response 5 s) and the token-endpoint client (`SessionConfig`) |
| `services/api-gateway/Dockerfile`, `config/prometheus/prometheus.yml` | healthcheck and scrape on 9080 |

### Browser session at the gateway

The idea to own: **the gateway signs the browser's user in and keeps the tokens; the browser
holds a cookie that names the session, and a request with only that cookie is authenticated by
the session's access token exactly as one with a bearer token**
([ADR-0011](../../adr/0011-browser-session-at-the-gateway.md),
[contract](../../contracts/browser-session.md)). The web UI's side is small: it asks
`GET /auth/session` who is signed in before the first page renders, sends the browser to the
gateway to sign in, and calls the API with `credentials: 'include'` and the CSRF token
(`services/web-ui/src/lib/auth.ts`, `api.ts`, `hooks.client.ts`). It holds no token. Two
recoveries live there: a write refused for its CSRF token re-asks the session once (the user
signed in again in another tab), and a sign-in the app starts by itself is not repeated within
a minute of one that did not stick (cookie not kept: different sites, `Secure` over http, CORS
origin mismatch), so a misconfigured deployment shows "sign-in did not complete" instead of
looping through the IdP.

Life of a request with the cookie and no `Authorization` header:
1. CSRF: an unsafe method needs the session's token in `X-CSRF-Token`, or 403
   `CSRF_TOKEN_INVALID`. The token is made at sign-in, because storing one gives the session a
   new id.
2. `SessionAccessTokens` loads the session (Spring Session; `gateway-redis`, key prefix
   `docintel:gateway:session`) and asks the authorized-client manager for its access token; one
   within 30 s of expiry is renewed with the refresh token first. Requests of the same session
   that arrive together wait for one renewal, and the renewed tokens are saved to the store
   before it is released: the request that renewed may be answered seconds later, and until
   then the store would hold a refresh token the IdP no longer accepts.
3. The token goes to the resource server as if it had come in the header. From here the chain
   above applies unchanged.

| File | Role |
|---|---|
| `services/api-gateway/.../config/SessionProperties.kt` | `docintel.session.*`, checked at startup; the secret is not in `toString` |
| `services/api-gateway/.../config/SessionConfig.kt` | client registration built without discovery (the public issuer is not reachable from the gateway), IdP client with timeouts, id-token check on the injected clock, renewal, the cookie, the CSRF token store |
| `services/api-gateway/.../config/SessionStoreConfig.kt` | the session store: a connection to `gateway-redis` that is deliberately not the application's Redis connection, the session repository and manager |
| `services/api-gateway/.../session/SessionTokenStore.kt` | what a session keeps of its tokens: values and times, never the client registration (which carries the client secret); "signed in" means this attribute exists |
| `services/api-gateway/.../session/SessionAccessTokens.kt` | header or session → bearer token; one renewal per session at a time, stored before release; refused renewal → signed out, unreachable IdP → 503 |
| `services/api-gateway/.../session/SignIn.kt` | PKCE and the return path at the start (`SignInRequests`, `ReturnPath`); at the end the new session id first, then CSRF token and redirect, the session ended if any of it fails (`SignedIn`); failure redirect that leaves a signed-in session alone (`SignInFailed`) |
| `services/api-gateway/.../controller/SessionController.kt` | `GET /auth/session`, `POST /auth/logout` |
| `services/api-gateway/.../config/SecurityConfig.kt` | the one chain: no security context kept between requests, CSRF rule (signed-in sessions only), Spring's `/logout` off, `oauth2Login`, resource server with `SessionAccessTokens` |
| `terraform/modules/zitadel/project/main.tf` (`web_session`), `scripts/lib/zitadel_env.sh` | the confidential client; its id and secret into `config/zitadel/gateway.env` |
| `docker-compose.yml` (`gateway-redis`) | the session store: network `gateway-session`, `SESSION_REDIS_PASSWORD`, no volume, `volatile-ttl` eviction |

### Browser: untrusted answers and the page's policy

The idea to own: an answer is attacker-influenced text (a document can tell the model to emit
markup), and the browser holds the user's tokens. Two layers keep markup in an answer from
running: the answer is reduced to a fixed set of elements before it is inserted, and the page is
served with a Content-Security-Policy under which no inline script runs and scripts, images,
requests and form posts go to no origin other than the app (requests also to the API and the
IdP). The policy does not govern navigation: a link in an answer can still carry data out when
clicked, which is why a link always shows its destination.

| Layer | What it does | Where |
|---|---|---|
| sanitiser | `marked` output through DOMPurify with an allow-list of text elements; the only attribute kept is `href` (https without credentials, or mailto reduced to the address); a link shows its host after its text; one whose target was refused or is empty becomes text; citation badges are built from the sanitised DOM, not taken from the answer, and only for a number the answer has a source for | `services/web-ui/src/lib/markdown.ts` |
| policy | `script-src 'self'` plus the hash of the one inline script SvelteKit's static build needs; `connect-src` the gateway's origin (the IdP is only navigated to); no objects, no `<base>`, no framing of the app, frames and form targets same-origin only | `services/web-ui/csp.mjs` |
| serving it | the image build runs `csp.mjs` on the built page and nginx includes the result in every location; `docker-entrypoint.sh` fills `connect-src` from `PUBLIC_API_URL` and refuses to start on a value that is not an http(s) URL | `services/web-ui/Dockerfile`, `nginx.conf`, `docker-entrypoint.sh` |
| tests | run against the build output with the same headers; a fixture fails any test in which the app trips the policy | `services/web-ui/tests/support/serveBuild.mjs`, `tests/support/fixtures.ts` (`csp`) |

Styles keep `'unsafe-inline'` (Svelte sets style attributes). The app has no inline script of
its own: the theme script is `static/theme.js`. Nothing a script could read holds a token
("Browser session at the gateway" above).
