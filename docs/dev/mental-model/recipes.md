# 6. Recipes

Part of the [maintainer mental model](../MENTAL-MODEL.md); section numbers (§N) refer to its outline.

**Add an object-store operation (Kotlin):**
1. Add a method to `StorageService` (or `ProvisioningService`) using the injected `S3Client`.
2. Map the specific SDK exceptions it can raise; never `catch (Exception)`.
3. Add a test in `StorageServiceTest` (real VersityGW through `BaseIntegrationTest`).

**Publish an event from document-service:**
1. Add the payload class and topic to `messaging/StreamTopics.kt`, and the topic to
   `docs/contracts/events.md`.
2. Add a method to `DocumentOutbox` next to `documentReady` and call it inside the transaction
   that makes the change. Never call `DocumentStreamPublisher` from application code. The
   relay adds the envelope from the row (id, creation time, trace); nothing to do for it.
3. Decide what a repeat of the event does at the consumer; delivery is at least once.
4. If the stream needs a bound, add it to `StreamProperties.maxLengthOf` and to the "Stream
   length" table of the contract.
5. Test in `OutboxIntegrationTest`: the row exists exactly when the change committed.

**Consume a stream in document-service:**
1. Add the topic and payload class to `messaging/StreamTopics.kt` and the topic to
   `docs/contracts/events.md`.
2. Write the listener like `IngestionCompleteConsumer`: handle the entry inside
   `EventSpans.handling(topic, envelope.traceparent)`, which makes it a span of the entry's
   trace; unknown version or unreadable payload → `DeadLetters`; tenant
   context, then the effect inside `StreamInbox.once` keyed by `StreamInbox.keyOf`, then
   acknowledge; on any other failure log and return without acknowledging.
3. Add a `StreamBinding` in `StreamConsumerStarter.bindings()`; that gives it the group,
   the subscription and redelivery.
4. Keep ten effects (one read batch) well under `messaging.streams.redeliver-after`.
5. Test the listener in `StreamConsumerTest`, a repeat in `StreamInboxIntegrationTest`.

**Change an event's payload:** an optional field is added in place (payload class, contract
table, producer, a test at each end). Removing or re-typing a field, or changing what one
means, is a new `v`: raise `ENVELOPE_VERSION` / `EventEnvelope.VERSION` only after every
consumer reads both versions, because a consumer dead-letters a version it does not know.

**Publish an event from a Python service:** `RedisStreamBus.publish(topic, payload,
traceparent=envelope_of(cause).traceparent)` when it answers a delivered entry, and a fixed
`event_id` if the same event may be published twice (`_publish_complete` in
`services/ingestion-service/src/stream_worker.py`). A service that keeps its own Redis client
takes the fields from `envelope_fields` (`services/data-loader/src/stream_publisher.py`).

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

**Change retrieval (chunking, embedding, hybrid weights, reranking, thresholds):** with the stack
up, run `cd tests/integration && uv run --frozen python run_tests.py --retrieval-only --gate
--compare-baseline` before and after. A regression names the question that lost its document. When
the change is meant to move the numbers, run it with `--update-baseline` and commit
`baseline.json` in the same PR, so the diff of that file is the change's measured effect.

**Add a question to the golden set:** add it to a `Golden:` suite of
`tests/integration/queries.yaml` with `relevant_docs` (filename substrings of the documents that
answer it) or `relevant_text` (a phrase the retrieved passage must hold); never the domain name.
A `relevant_text` phrase comes from the answering passage, is not a word of the question (a
passage that repeats the question would count), and lies in the passage's first 600 characters
(all a source carries). Write the question as a user would ask and keep it if the pipeline misses
it. Then `--update-baseline`: a changed question set fails `--compare-baseline` until the baseline
is measured again; it is not written while a request fails or the gate is breached.
A follow-up question goes to a `Follow-ups:` suite with `after`, the question or questions asked
before it in the same conversation; those are answered in full, so it takes several seconds.
Give it `evidence`: one or two verbatim spans of the passage that answers, from a document in
`relevant_docs`, at least four words each and not words of the question; where the document does
not hold the answer, leave `evidence` out and say why in a comment. Check the spans against a
corpus dump with `uv run --frozen python check_evidence.py --corpus <dir>`; set `element` when
the answer sits in something other than prose.

**Add a hard page:** a generator in `tests/integration/hard_pages.py` returning a `Document`
(content made up here, markers without 0 or 1; text drawn into images also in `image_text`), its parse checks (`present`, `absent`, `order`,
`near`) and questions whose evidence sits only in it; add it to `documents()` and to the
expectations of `test_hard_pages.py`. The owner's own pages go in a manifest outside the repo,
run with `--private-hard-pages <manifest>`; their baseline is written beside the manifest.

**Accept another file type:**
1. Add the extension to `AcceptedFileTypes.EXTENSIONS` (document-service), with its test
   `AcceptedFileTypesTest`, and to the 415 row of `docs/contracts/document-lifecycle.md`.
2. If Docling reads it, add its `InputFormat` to `pipeline.DOCLING_FORMATS`. If it is a zip,
   `archive_guard` already covers it.
3. Prove it: a sample in `tests/integration/sample_documents.py` (`all_samples`, with a test in
   `test_ingestion_suite.py`) or a hard page.
4. Offer it in the upload form (`accept` in `services/web-ui/src/routes/documents/+page.svelte`
   and its test in `tests/documents.spec.ts`) only once step 3 passes.

**Try another escalation VLM** ([ADR-0019](../../adr/0019-escalation-vlm.md)):
1. `lmforge pull <model>`, then check `lmforge models list`. LMForge refuses images for a model
   type it does not list as vision.
2. `cd tests/integration && uv run --frozen python vlm_trial.py --model <id> --prompt
   <docintel|ocr|text|docling> --out reports/vlm-trial-<name>.json` reads every PDF hard page.
   It sends ingestion-service's sampling (`--sampling greedy` for temperature 0). Compare checks,
   evidence, numbers not in the source, and first-run times: a repeat run hits LMForge's image
   cache, which unloading the model does not clear.
3. Set `LLM_VLM_MODEL=<id>` in `.env`, recreate ingestion-service, and run the retrieval check
   with `--compare-baseline`. Only the check decides.

**Add a check to CI:** `.github/workflows/ci.yml` is the only workflow that runs on pull
requests; a module gets one job there, never a workflow of its own (two path-filtered copies
drifted from it and were removed). A test file added under `tests/scripts/` (`.py` or `.bats`)
needs no workflow change: the `scripts` job runs the directory. A new Python service joins the
`python-service-tests` matrix and the `docker-build` matrix. No job signs in to Docker Hub
(gotchas, "Signing CI in to Docker Hub").

**Add or upgrade a dependency:** after changing a lock, run `scripts/scan-vulnerabilities.sh
locks` (Docker only; Trivy runs from its pinned image). A HIGH or CRITICAL finding that has a
fix fails CI unless `.trivyignore.yaml` excuses that exact package version until a date. An
upgrade that removes a finding also removes its entries from that file.

**Move a library Spring Boot manages (Kotlin services):** set its version property next to the
others in the service's `build.gradle.kts` (`extra["tomcat.version"] = "…"`; the property names
are in Spring Boot's "Dependency Versions" appendix), in every service that ships the library,
and update `docs/versions.md`. A library Boot does not manage gets a `constraints` entry, as
`bcprov-jdk18on` has in api-gateway. Then rebuild the image and run
`scripts/scan-vulnerabilities.sh image <tag>`.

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
- check a problem document with `assertProblemRequestIdMatchesHeader(response, code)`;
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

**Add a compose service:** give it `networks:` with only the groups it talks to (table in
[mechanisms](mechanisms.md), Config and secrets), a memory limit, and add it to `MEMBERS` in
`tests/scripts/test_compose_networks.py`; that file fails when a host named in the service's
environment is not on a shared network. A new published port binds to `DATA_PLANE_BIND`
(`test_compose_exposure.py`). Example: `langfuse-redis` in `docker-compose.yml`.

**Call Qdrant from a new place:** never build a client without the key. Kotlin: inject
`QdrantProperties` and use `restTemplate()` (example: `QdrantRestClient` in document-service).
rag-service: `create_qdrant_client(settings)` or `open_tenant_store` from `src/stores.py`; a client built
elsewhere in Python also takes `**connection_options()`.
Shell: source `scripts/lib/qdrant.sh` and call `qdrant_curl` (example: `scripts/backup.sh`). A
new compose service that gets `QDRANT_URL` must get `QDRANT_API_KEY` too, and
`tests/scripts/test_qdrant_api_key.py` lists the services that do.

**Add a gateway route:** add it to the one table in `application.yml`, before any glob route that
would also match it. A synchronous call that can outlast 60 s (large upload, LLM generation,
tenant provisioning) gets metadata `response-timeout: <ms>`; to give one method of a catch-all a
longer timeout, add a route ahead of it with the same URI and rewrite (`admin-tenants-lifecycle`).
An SSE stream gets `response-timeout: -1` (no bound on the wait for its headers), which also
keeps it out of the circuit breaker. Add the path's rule to `docintel.rego`. Give the route
`metadata.audience` = the backend its URI points at (one of `InternalIdentityFilter.AUDIENCES`):
the identity token is issued for that name, the gateway does not start without it
(`RouteAudienceCheck`), and `tests/scripts/test_internal_identity_wiring.py` checks it against
the URI. Add a row for the path to `matrix()` in
`tests/integration/run_authz_suite.py` with the verdict for no token, the tenant user and the
tenant admin, using a request that changes nothing when it is allowed (a read, an empty body, an
id that does not exist); leave a cell `None` where no such request exists.

**Add an outbound HTTP client to the gateway:** take its `HttpClient` from
`BackendAddresses.client()` (as `GatewayConfig.opaWebClient` does) and give it a connect and a
response timeout. One made with `HttpClient.create()` keeps a resolved address for as long as
the DNS record allows; `BackendAddressesTest` fails on it.

**Add an outbound HTTP client to a Kotlin backend:** give it the `ObservationRegistry` as a
constructor parameter defaulting to `ObservationRegistry.NOOP` and hand it to the client
(`RestTemplate.observationRegistry`, `WebClient.Builder.observationRegistry`), as
`DocumentServiceClient` and `VectorStoreClient` do; without it the call is in no trace. Pass ids
as URI template variables (`.uri("/vectors/{tenantId}", tenantId)`): the template is the `uri`
label of the client timer, and a built string makes one series per id. Add the client to that
service's `OutboundTraceTest`.

**Make an outbound call from a Python service:** use httpx; every httpx client of the process
is instrumented once `configure_tracing` ran, so there is nothing to pass. If the call runs
on a worker thread, the service's lifespan must call `carry_trace_into_executor_threads()`
(rag-service and ingestion-service do), and the work must go through `loop.run_in_executor(None, …)`; a thread or
pool of its own starts outside the trace.

**Add or change a package rule in a Kotlin service:** `ArchitectureTest` in the service's test
root, one `@ArchTest @JvmField val` per rule, named as the sentence it enforces. Add a rule
only when the code holds it; prove it bites by breaking it once locally. The rules that
name packages to keep out (repositories, services) know only the packages listed in them: a
new top-level package is not covered until it is added.

**Refuse a request with a new error code:** pick an upper-snake-case code that names the cause
the caller can act on. Kotlin handler: an exception class and an `@ExceptionHandler` returning
`problemResponse(status, code, sentence)` (`GlobalExceptionHandler.handleTenantNotFound`);
controller branch: `refused(...)` (`DocumentController.aclRefused`), or `throw notFound(code,
sentence)` where the method returns the resource (`DocumentController.noDocument`); servlet filter:
`writeProblem` (`TenantContextFilter`); gateway: `writeProblem(exchange, ...)`
(`TenantFilter`). Python: `raise ApiError(status, code, sentence)`
(`services/rag-service/src/api/dependencies.py`). The sentence never repeats an exception or
a value sent. Add the code to its catalogue in `docs/contracts/` (index:
[errors.md](../../contracts/errors.md)) and assert the code, not the sentence, in a test.

**Add an alert:** add the rule to `config/prometheus/rules/docintel.yml` and, in the same
change, a firing and a non-firing case (and a low-traffic case for a ratio) to `config/prometheus/tests/docintel_test.yml` with
series named and labelled as the service exports them (copy them from Prometheus, not from
the code); run `scripts/check-alert-rules.sh`; add the row to §3 Alerting.

**Find a request's trace:** take `traceId` from any of its log lines, then Grafana
(<http://localhost:3002>) → Explore → data source `Tempo` → paste the id. From a shell, Tempo is
not published: `docker compose exec grafana wget -qO- http://tempo:3200/api/traces/<id>`.

**Add a dependency a request path needs (a store, a service):** add a case to `CASES` in
`tests/integration/run_failure_suite.py` that stops its container with `stopped(...)`, states
what a caller sees meanwhile, and ends with `works_again(...)`.

**Read the caller's identity in a backend:** never from a request header as sent.
- Kotlin (document-service, admin-service): `@RequestHeader("X-Tenant-Id")`, `X-User-Id`,
  `X-User-Role`, `X-User-Roles` on a controller, or `TenantContextHolder`; behind
  `InternalAuthFilter` these are the verified values (`IdentityHeaderRequest`). A new signed
  attribute needs a claim in `InternalIdentitySigner`, a field in `VerifiedIdentity` and a line
  in `IdentityHeaderRequest.of`.
- Python: the `VerifiedCaller` that `require_internal_token` returns (`tenant_id`, `user_id`,
  `role`, `roles`, `clearance`, `kind`). Do not add a `Header(alias="X-User-…")` parameter.
- A route that needs a user refuses a caller without one with 403 `USER_IDENTITY_MISSING`.

**Write a backend test that needs an authenticated request:**
- Kotlin: `asGatewayUser(tenantId, role, …)` and `asService(tenantId, service)` from
  `support/TestIdentity.kt`; the integration base class configures `TestIdentity`'s public key
  and `TestServices`' trust list. `TestIdentity.sign(TestIdentity.claims(…))` builds a token to
  be refused.
- Python: `TestGateway` and `TestService` from `docintel_common.identity_testing`
  (`headers(audience=…, …)`, `claims`, `sign`); set `INTERNAL_IDENTITY_PUBLIC_KEYS` to the
  gateway's `public_keys_value` and `INTERNAL_SERVICE_PUBLIC_KEYS` to each trusted service's
  `public_keys_entry`, as each service's `tests/auth_headers.py` or fixture does.

**Add a backend the gateway routes to:** add its name to `InternalIdentityFilter.AUDIENCES`, fix
the same name as the audience it accepts, pass it `INTERNAL_IDENTITY_PUBLIC_KEYS` (never the
private key) in compose, and add it to `AUDIENCE_SOURCES` in
`tests/scripts/test_internal_identity_wiring.py` and to the audience table in
`docs/contracts/internal-auth.md`.

**Let one backend call another:**
- Caller already signs (it has `INTERNAL_SERVICE_PRIVATE_KEY`): add `<issuer>=${SERVICE_PUBKEYS_<NAME>…}`
  to the callee's `INTERNAL_SERVICE_PUBLIC_KEYS` in `docker-compose.yml`, add the pair to
  `ACCEPTED_CALLERS` in `tests/scripts/test_internal_identity_wiring.py` and to the trust table in
  `docs/contracts/internal-auth.md`.
- Caller signs for the first time: also add its name to `SERVICE_KEY_NAMES`
  (`scripts/lib/setup-common.sh`), to `.env.example` and to the required list in `scripts/start.sh`, and give its container
  `INTERNAL_SERVICE_PRIVATE_KEY`.
- In the caller, sign per call: `ServiceTokenSigner.sign(audience, tenantId)` (Kotlin, as
  `VectorStoreClient` does) or `sign_service_token` (Python, as
  `services/ingestion-service/src/document_client.py` does). Never cache a token: it lives 60 s.
- A route meant for one caller checks the issuer, as rag-service `require_service_caller` does.

**Change the identity token's claims or header:** change `InternalIdentitySigner`,
`InternalIdentityVerifier` (`lib/docintel-identity-kotlin`) and `internal_auth.py` together, regenerate
`docs/contracts/internal-auth.vectors.json` (a token from the gateway's signer and one from
`TestGateway`, with a throwaway key), copy it to the three module copies
(`scripts/check-identity-vector-copies.sh` lists them) and update the contract's claim table.

**Share code between the Kotlin services:** one module per concern under `lib/`, as
`lib/docintel-identity-kotlin`: its own wrapper and `build.gradle.kts` (versions from the Boot
BOM, no Spring Boot plugin applied), no business rules. A service takes it with
`includeBuild("../../lib/<module>")` in `settings.gradle.kts` and
`implementation("com.docintel:<name>")`; add the module to the service's `Dockerfile` (`COPY`)
and `Dockerfile.dockerignore` (`!lib/<module>`), and give it a job in `.github/workflows/ci.yml`.

**Add a tenant-scoped admin endpoint:**
1. Name the path variable `tenantId` in `AdminController`; `TenantScopeInterceptor` then guards
   it with no further code.
2. Add it to `AdminRoute` with the tenant access kind in `TenantAuthorisationMatrixTest`; the
   test "the matrix classifies every admin-service route, and exactly the platform routes are
   @PlatformOnly" fails until you do.
3. Add the gateway route rule to `docintel.rego`; `tenant_scope_satisfied` applies to every
   path under `tenant_path_prefixes` by itself. Add the route to `tenant_admin_routes` or
   `platform_only_routes` in `config/opa/tests/docintel_tenant_scope_test.rego`.
4. A tenant path outside `/api/v1/tenants/` needs its prefix in both `tenant_path_prefixes`
   (`docintel.rego`) and `TENANT_PATH_PREFIXES` (`OpaAuthorizationFilter.kt`), plus a test in
   `OpaAuthorizationFilterTest` that a numeric tenant's decision is not reused for another.

**Add a platform-wide admin endpoint:** annotate the handler `@PlatformOnly` in
`AdminController` and add it to `AdminRoute` with `Access.PLATFORM` in
`TenantAuthorisationMatrixTest`; "the matrix classifies every admin-service route, and exactly
the platform routes are @PlatformOnly" fails until both agree. Add the OPA rule (`admin:rw`).

**Add a rag-service route:** take the identity from a dependency in `src/api/dependencies.py`,
never from a header or the body: `UserContextDep` (tenant, coarse role, permissions, clearance),
`OwnerContextDep` (tenant and signed user), `PathTenantDep` (a `{tenant_id}` path), `PLATFORM_SCOPE`, `ServiceCallerDep`. Each runs
`require_tenant`, which binds the row-level-security variables.

**Write a web-ui e2e test:** import `test`/`expect` from `tests/support/fixtures.ts`. Then:
- `await signIn('/path')` drives the app's sign-in against the fake gateway's session
  (`tests/support/fakeSession.ts`);
- `api.on(method, path, handler)` overrides a gateway response, and `api.requestsTo(...)`
  returns what the UI sent;
- end the page test with `expectNoA11yViolations(page)`;
- every test fails if the app trips the Content-Security-Policy; one that provokes a refusal
  on purpose takes the `csp` fixture and calls `csp.expectSome()`;
- the tests serve `build/`: `npm test` builds first, `npx playwright test` does not;
- `test.use({ user: userWithRole('platform_admin') })` switches role.

Examples: `tests/chat.spec.ts`, `tests/auth.spec.ts`.

**Add a field to log lines:**
- An id that belongs to the request: in a backend `MDC.put` it where it becomes known and remove
  it in the same filter's `finally` (`RequestContextFilter`); in the gateway add the key to
  `LogContext.KEYS` and write it with `contextWrite` in the filter that learns it (`TenantFilter`).
  `MDC.put` in a gateway filter is wrong: the next operator may run on another thread.
- A value of one line only: `log.atInfo().addKeyValue("name", value).log(...)`, as
  `AccessLogFilter` does; in Python `logger.info(..., extra={"name": value})`, which
  is written as `labels.name`; a name that should be a field of its own is added to
  `_EXTRA_FIELDS` in `docintel_common/tracing.py`, as `traceId` is (`stream_worker.py` sets it).
  Use the ECS name when one exists.
- Add the field to `docs/contracts/log-fields.md`; a test that reads the MDC or key-value pairs
  of the line (`LogContextTest`, `AccessLogFilterTest`).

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
