# 10. Glossary

Part of the [maintainer mental model](../MENTAL-MODEL.md); section numbers (§N) refer to its outline.

| Term | Meaning |
|---|---|
| Object store | the S3-compatible blob store; `object-store` compose service locally |
| VersityGW | Versity S3 Gateway: an S3 server over a POSIX filesystem (Apache-2.0) |
| Content hash | SHA-256 of tenant id + file bytes; names the object key and derives the document id |
| OOXML | Office Open XML: the format of .docx, .pptx and .xlsx, a zip archive of XML parts |
| Zip bomb | an archive small on disk whose parts unpack to far more (300 MiB from 298 KiB in the ingestion suite); refused by `archive_guard` |
| ACL (document) | a document's `classification` plus `allowedRoles` and `allowedUsers`; who in the tenant may read it ([contract](../../contracts/document-acl.md)) |
| Classification / clearance | the sensitivity level of a document (`public` < `internal` < `confidential` < `restricted`) and the highest level a caller may read, derived from their role |
| Quota | a tenant's limit on documents held or queries per UTC day, set by a platform admin; refused when used up: queries with 429 `QUOTA_EXCEEDED`, documents with 403 `DOCUMENT_QUOTA_EXCEEDED` ([contract](../../contracts/quotas.md)) |
| TTL (ClickHouse) | an expiry on a column (the value is reset to the column's default) or on a table (the row is deleted), applied when ClickHouse merges the part holding it |
| Path-style addressing | `http://host/bucket/key` rather than `http://bucket.host/key` |
| Outbox (deletion task) | `deletion_tasks` row written with the state change and driven later by a worker |
| Outbox (events) | `document_outbox`: an event stored in the transaction of the change it announces, published afterwards by `OutboxRelay`, at least once |
| Pending list (PEL) | per consumer group: entries delivered and not yet acknowledged, with owner, idle time and delivery count |
| Reclaim | claim a pending entry for another consumer (`XCLAIM`/`XAUTOCLAIM`) so it is processed again |
| Heartbeat (stream) | `XCLAIM … JUSTID` on the entries a worker is processing: resets their idle time without counting a delivery |
| Problem document | the body of every error response: RFC 9457 `application/problem+json` with `type`, `title`, `status`, `detail` and the extensions `code` (what clients branch on) and `request_id` ([contract](../../contracts/errors.md)) |
| Inbox | `stream_inbox`: ids of events whose effect committed (the envelope `id`, or the stream entry id for an entry without one), written in that effect's transaction, so a repeat is skipped |
| Tenant collection | `documents_{tenant}` in Qdrant: a tenant's chunks as points with a dense (`text-dense`) and a sparse (`text-sparse`) vector |
| IDF modifier | a Qdrant sparse-vector setting that weights terms by rarity at query time; without it a BM25 query ranks by term frequency |
| Envelope | the stream fields beside `payload`: `v`, `id`, `occurredAt`, `traceparent` |
| Attempt / run (ingestion) | one start of a document (upload, re-upload, reprocess) up to its result, identified by `attemptId`; the sweeper's re-queues of an unfinished document belong to it. `ingest_attempts` counts queueings, not runs |
| Work queue (stream) | a stream with one consumer group whose entries are deleted when acknowledged: `documents.ready` |
| `traceparent` | W3C trace context `00-<trace id>-<span id>-<flags>`; on HTTP calls written by the tracer; on stream events written from the current span, or carried by hand from the causing entry when there is none (`EventTrace`, `traceparent_for_new_event`) |
| Span, trace | a span is one timed operation of one service (a request served, a call made); a trace is the tree of spans that share a trace id |
| Tempo | Grafana's trace store; the `tempo` compose service, fed over OTLP, read through Grafana |
| OTLP | the OpenTelemetry protocol; here spans over HTTP to `tempo:4318/v1/traces` |
| Observation | Micrometer's unit of instrumentation: one start/stop that yields a timer and, with tracing on, a span |
| Dead-letter stream | `<stream>.dlq`: where an entry goes that is unreadable or exceeded its delivery limit; read by operators only |
| Tenant bucket | `docintel-{tenantId}` |
| PKCE | Proof Key for Code Exchange: the client (the gateway, for the browser session) sends `S256(code_verifier)` with the authorization request and the verifier with the code exchange |
| JWKS | the IdP's published public keys; the gateway verifies JWT signatures against it |
| Issuer (`iss`), audience (`aud`) | who minted a token, and whom it is for; the gateway requires `ZITADEL_ISSUER_URI` and the Zitadel project id |
| Management port | the gateway's second server (9080) for actuator endpoints; unpublished |
| Circuit breaker | per-backend (`host:port`) Resilience4j state machine: after enough failures it answers 503 without calling the backend, then lets trial calls through |
| SSE | server-sent events: a long-lived streamed response (chat answers, progress); no bound on the wait for its headers, no breaker |
| `kid` | key id in a JWT header; names the JWKS key that signed it |
| OPA | Open Policy Agent; answers the gateway's per-request allow/deny question |
| Identity headers | `X-Tenant-*`, `X-User-*`, `X-Org-*`: stripped from client requests and set only by the gateway's `TenantFilter` |
| Identity token | `X-Internal-Identity`: the JWS (ES256) the gateway signs per forwarded request with the user's whole identity, for one backend, valid 60 s; see `contracts/internal-auth.md` |
| Service token | `X-Internal-Service-Token`: the JWS (ES256) a backend signs with its own key per call to another: its name (`iss`), the one backend called (`aud`), the tenant, valid 60 s; no user and no role |
| Issuer (service) | the name a calling service signs under: `admin-service`, `document-service`, `ingestion-service`, `data-loader`, `operator`; a backend accepts those listed in its `INTERNAL_SERVICE_PUBLIC_KEYS` |
| Operator | a person or script outside the containers that calls data-loader's host port (`scripts/seed-data.sh`, `tests/integration`), signing with `SERVICE_KEY_OPERATOR` from `.env` |
| Caller kind | GATEWAY (authenticated by the identity token: a user) or SERVICE (by the service token: another backend acting for a tenant: no user, no permissions, role `tenant_user`) |
| Audience | the backend an identity or service token is for (`aud`); set per gateway route in `metadata.audience`, accepted only by that backend |
| Browser session | the gateway's record of a signed-in browser user (tokens, CSRF token), stored in `gateway-redis` and named by the `DOCINTEL_SESSION` cookie ([contract](../../contracts/browser-session.md)) |
| Clearance | the highest classification a caller may read (`public` < `internal` < `confidential` < `restricted`), derived from the coarse role by the Zitadel action; a caller without one reads no document |
| Coarse role | `platform_admin`, `tenant_admin` or `tenant_user`; the access token's `role` claim, signed into the identity token, used by RLS and analytics scoping, and what a document's `allowedRoles` names |
| Permission | fine-grained right such as `admin.tenants.settings:rw` that a coarse role expands to (`GROUP_ROLES`); the identity token's `roles` claim and OPA's `input.user.roles` |
| Tenant deletion task | the row in `admin.tenant_deletion_tasks` that records how far a tenant's deletion has got: the next step, its failures, when it is tried again (ADR-0009) |
| ntfy | the notification server alerts are delivered to (topic `docintel-alerts`); people subscribe in its phone app or web app ([ADR-0018](../../adr/0018-alerts-to-ntfy.md)) |
| Quiet period | the 16 minutes between the deactivation of a tenant's organisation and the first removal of its data: the lifetime of an access token plus a margin |
| Tenant scope | the rule that a request may name only the caller's own tenant unless the caller is a platform admin |
| Project grant | Zitadel's share of the DocIntel project with a tenant's organisation; it limits which role keys users of that organisation can be granted |
| Instance member | a Zitadel user holding an `IAM_*` role on the whole instance, so its permissions apply in every organisation, including ones created later; both DocIntel machine accounts are instance members |
| PAT | Zitadel personal access token: a long-lived, opaque bearer token of a machine user, usable against the Zitadel API but not at the gateway, which accepts only JWTs |
| Org-id reservation | the Zitadel org id admin-service picks for a tenant and stores before creating the org (`admin.tenant_zitadel_orgs`); the proof that an org of the tenant's name is the tenant's |
| Claim | a scheduler taking rows for itself with `FOR UPDATE SKIP LOCKED`, so a second replica skips them instead of waiting |
| Lease | `deletion_tasks.claimed_until`: how long a claim holds after its transaction committed; an expired lease frees the task |
| Stale window | `docintel.ingestion.stale-after`: how long an unfinished document may go untouched before the sweeper queues it again |
| Guarded update | an UPDATE whose `WHERE` names the statuses it may move from; zero rows updated means the move was refused |

| Golden set | the `Golden:` suites of `tests/integration/queries.yaml`: questions labelled with the document or passage that answers them, measured by the retrieval check; the `Follow-ups:` suites, labelled the same way, are reported as their own set |
| Evidence (span) | a verbatim sentence fragment of the passage that answers a question; judged on the full chunk text read from Qdrant, not the 600-character source preview |
| Evidence preserved | the span is in some chunk of a named document after ingestion; false means parsing or chunking lost the answer before search could find it |
| Hard page | a generated document built to be hard to parse (tables across pages, two columns, a chart whose values are only in its image, scans), in `tests/integration/hard_pages.py` |
| Parse check | an assertion on a hard page's chunks: a text present, absent (running header or footer), in order, or near another within 200 characters in one chunk |
| Word budget | the first 1,000 words of retrieved context in rank order; evidence within it compares parsers whose chunks differ in size |
