# 4. Flows

Part of the [maintainer mental model](../MENTAL-MODEL.md); section numbers (§N) refer to its outline.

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
  DOC->>DOC: one transaction: document PROCESSING + outbox row
  DOC-->>GW: 201 (PROCESSING)
  DOC->>R: relay: documents.ready {bucket, objectPath}
  R->>ING: documents.ready
  ING->>OS: GET object → temp file
  ING->>ING: parse, chunk, embed, write Qdrant
  ING->>DOC: persist chunks (REST)
  ING->>R: ingestion.complete
  R->>DOC: ingestion.complete → COMPLETED / FAILED
```

1. document-service checks the upload's `acl`, if any, against the uploader's signed role,
   clearance and user id (`DocumentAcl.requested`; [contract](../../contracts/document-acl.md)),
   then refuses a file whose name ends in an extension outside `AcceptedFileTypes` with 415
   `UNSUPPORTED_FILE_TYPE` before it reads the bytes, so such a file is never answered as a
   duplicate of the same bytes under an accepted name. It hashes tenant id + bytes; the hash is
   the document id. A known document that is not
   FAILED or DELETING is returned as is (dedup) before anything is stored, or refused with 409
   `ACL_CONFLICT` if the upload asks for another ACL than it has or the uploader may not read
   it. A FAILED or DELETING one is refused here, too, for an uploader its ACL shuts out
   (`refuseStartingOver`), so a refusal stores no object. An upload that would add a document
   (new, or DELETING) beyond the tenant's document quota is refused with 403
   `DOCUMENT_QUOTA_EXCEEDED` (`DocumentQuota`; [Quotas](mechanisms.md#quotas)).
2. `StorageService.storeFile` ensures the tenant bucket and PUTs at the content-addressable key,
   with no database transaction open.
3. One transaction: lock the row (`findForUpdate`), decide again (both refusals of step 1; the
   quota under the tenant's advisory lock, taken before the row lock), insert the document or reset a
   FAILED/DELETING one on the same row (a queued deletion is cancelled), move it to PROCESSING
   (a start from PENDING gets a new attempt id) and insert its `documents.ready` event, which
   names that attempt, into `document_outbox` (`processDocument`). If the move is refused nothing is queued.
4. After the commit `OutboxRelay` puts the event on the stream and deletes the row (§3 Outbox).
5. The data-loader path joins at step 3: data-loader uploads with
   `docintel_common.object_store` and publishes `files.available`; `FilesAvailableConsumer` calls
   `registerFromPath`, which registers and queues in one transaction.
6. ingestion-service works on the entry as the run it names (`attemptId`). It asks
   document-service whether the document still waits for that run
   (`DocumentServiceClient.run_is_current`), downloads through `ObjectStoreAdapter`, refuses a
   zip archive too large to unpack (`archive_guard`, below) and runs the pipeline: every chunk gets the metadata `chunk_meta` builds (upload metadata first, then the
   keys the document, its run and its ACL own, which it cannot replace) and, from
   `ChunkIdentity`, an id derived from document, run and position. Vectors go to Qdrant, chunk
   rows to document-service (`/chunks/bulk` once, or `/chunks/append` per PDF shard), which
   accepts them only from the document's run and removes the rows other runs left. A PDF is
   ingested in shards of pages; after each the run saves a checkpoint (pages and chunks written,
   the domain it classified) to document-service (`PUT …/ingest-runs/{attemptId}/checkpoint`),
   and a delivery of the same run continues after the last saved shard with the same chunk
   positions and domain (`_load_checkpoint`). It publishes `documents.progress` on the way.
   After the last write it removes the document's points of earlier runs
   (`_remove_points_of_earlier_runs`) and publishes `ingestion.complete`.
7. `DocumentProgressConsumer` forwards progress to SSE, with the document's ACL so that only
   its readers are sent it (`SseEmitterRegistry`), and restarts the document's stale window
   (`touchProcessing`, at most one write per 30 s per document). `IngestionCompleteConsumer` moves
   PROCESSING to COMPLETED or FAILED, and FAILED to COMPLETED (a document failed by the
   sweeper's attempt limit can still be completed by the ingestion it was waiting for); any
   other current status leaves the row alone, and so does a result whose `attemptId` is not
   the run the document waits for (it was reprocessed since, or finished or failed and was uploaded again). ingestion-service reports FAILED once, after its last
   delivery (§3 Messaging).
8. `PendingDocumentSweeper` (every 5 min) claims PENDING/PROCESSING documents untouched for
   `docintel.ingestion.stale-after` and queues them again (a new outbox row replaces a waiting
   one; the attempt id stays, it is the same run); after `max-attempts` queueings it fails the document instead.

**Which file types are read, and how.** The upload form offers .txt, .md, .docx, .pdf, .pptx
and .xlsx. Each of those has a sample in the ingestion suite that is read from upload to a cited
answer. document-service also accepts .doc, .rtf, .odt and .csv (`AcceptedFileTypes`). Of
those, only .csv is proven, by the hard-page set. A .pdf takes the sharded path below. A .txt
is read as text. Anything else goes to Docling, which picks its reader from the content, not
the name: a PowerPoint file named notes.md is read as PowerPoint. Docling is therefore limited
in two ways:
- to the formats of the other accepted extensions (`pipeline.DOCLING_FORMATS`; by default it
  would also read images, HTML, e-mail, audio, and a PDF without page routing);
- by `DOCLING_CONVERT_LIMITS`, so that it never unpacks a zip it does not recognise and
  converts its members one by one.

Office files are zip archives of XML, and their readers (python-docx, python-pptx, openpyxl)
load parts whole. Before anything reads a file, `archive_guard.refuse_unsafe_archive` checks
every zip, whatever its name, and refuses one that:
- has more than `ARCHIVE_MAX_MEMBERS` (10 000) parts;
- declares more than `ARCHIVE_MAX_UNPACKED_MB` (256) in all;
- has a part that is encrypted, packed other than stored or deflated, or that unpacks to a
  size other than the one it declares (measured by inflating it here, 1 MiB at a time);
- lacks the structure by which Docling recognises a Word, Excel or PowerPoint file, and is not
  an OpenDocument text file;
- is named .docx/.pptx/.xlsx/.odt and is not a zip.

Declared sizes alone bound no memory. Python's zipfile trims a part to its declared size only
after inflating it in one step, so a 400 KiB part that declares 100 bytes takes 800 MiB to read.
The guard runs in ingestion, not at upload, because data-loader writes objects without
document-service. Docling's Office readers have looser archive limits of their own.

**How a PDF page is read.** Each page of a shard is probed (`pdf_probe.probe_pages`: text
density, ink coverage, table and maths hints) and sent down one path by `page_router.initial_path`;
the path is stored on its chunks as `extraction_path`. The VLM is only a second opinion on a
Tesseract read, because it is the slowest step and the one most likely to be unavailable: its
failure must cost quality, never text.

| `extraction_path` | When | Extractor |
|---|---|---|
| `digital` | dense text layer, little ink | `extractors/digital.py`, the PDFium text layer |
| `layout`, `layout_fallback` | text with a table hint, mixed pages; a digital page whose text layer reads empty | `extractors/layout.py`, Docling layout + TableFormer, no OCR; its text includes what Docling files under a picture region |
| `tesseract` | mostly ink, no text layer; Tesseract's read passes `should_escalate_to_vlm` | `extractors/ocr_tesseract.py` |
| `vlm` | the Tesseract read fails a check (confidence, dictionary-word ratio, noise marks, table or maths hint) and the VLM answers | `extractors/vlm.py`, LMForge, one page image per call |
| `tesseract_fallback` | as `vlm`, but the VLM gives no text | the Tesseract text is kept (`pipeline.escalated_page_text`), WARNING |

LMForge answers 503 when it is at its concurrency limit (`Retry-After: 1`), when it refuses a
load for now because busy models hold the slots or memory, and when the model's weights are not
on disk; its 503s carry no error code. "Not on disk" ("Model directory not found … Pull the
model first", matched in `vlm._model_not_on_disk`) is the one no wait cures: `VlmAvailability`
marks the VLM unavailable and the document's later escalated pages keep their Tesseract text
without asking. The next document asks again, so a model pulled meanwhile is used from then on.
Any other 503 waits `Retry-After` (at least 1 s, else 5 s) out of a budget the document's pages
share (`VLM_BUSY_WAIT_S`, 180 s), spending none of the three error retries. The matching is
LMForge's wording: another server behind `LLM_VLM_URL` gets the busy treatment for every 503.
Errors (timeout, other 5xx, network) back off 1 s, 2 s outside the semaphore.

| When things go wrong | Effect |
|---|---|
| the VLM is not loaded, refuses, or keeps failing on an escalated page | the page keeps its Tesseract text as `tesseract_fallback` (none is lost unless Tesseract read nothing); the run goes on |
| the VLM model is not pulled on the LMForge host | one request, an ERROR with LMForge's reason; the document's escalated pages are `tesseract_fallback` |
| LMForge stays busy, or keeps refusing the load, past the document's busy budget | each later escalated page of the document asks once and falls back; the next document gets a new budget |
| object store down during upload | upload request fails (5xx); nothing registered, nothing queued |
| Redis down during upload | upload succeeds after the gateway's bounded wait for Redis (ADR-0012); the event waits in `document_outbox` and is published when Redis returns |
| the registering transaction fails after the PUT | the object stays at its content-addressed key; the same upload overwrites it |
| a file with an extension outside `AcceptedFileTypes` (or none) | 415 `UNSUPPORTED_FILE_TYPE`; nothing read, stored or registered |
| object missing at ingest | `FAILED` + ack, no retry (`ObjectNotFoundError`) |
| a zip past a limit, with a part that is not as it declares, or that is not a Word, PowerPoint, Excel or OpenDocument text file; a file named as an Office file that is not a zip | `FAILED` + ack at once with the reason (e.g. `The .docx file would unpack to 300.1 MiB; at most 256 MiB is read.`), no retry, no dead letter; no reader opened it |
| a file whose content is a format outside `DOCLING_FORMATS` under an accepted name (a PDF named .md) | Docling refuses it (`File format not allowed`); retried as any pipeline error, then `FAILED` |
| the tenant's Qdrant collection has another schema | `FAILED` + ack with `Vector collection schema mismatch: …`, no retry, no dead letter; every document of the tenant until an operator re-creates the collection (§9 runbook) |
| other object-store / pipeline error at ingest | not acked, not reported; retried after 120 s, three deliveries; then `FAILED` and `documents.ready.dlq` |
| ingestion-service stops mid-document | its entries lose their heartbeat and are taken over after 120 s; a PDF continues after its last saved shard, on any instance (the checkpoint is in `processing_checkpoints`, removed when the document completes or fails) |
| document-service does not answer a checkpoint read or save | the run starts at page one, or goes on without saving (WARNING); pages written again keep their chunk ids |
| a failed document is reprocessed while a late delivery of its failed run still ingests | both run; the earlier one's result is ignored, the document finishes with the new run's |
| a reprocess is requested while the document is PENDING or PROCESSING | a new run starts with the requested hint (stored in `metadata.domain_hint`, so a later sweep re-queues with it) and the attempts reset; the earlier run is not started if its entry still waits, or is refused at its next chunk write (409 `INGEST_RUN_SUPERSEDED`): it removes its own points, acknowledges its entry and reports nothing |
| a document is deleted while it is ingested | the run is refused at its next chunk write or at its last question and removes its points; the deletion removes the rest |
| removing the points of earlier runs fails after a finished run | logged at WARNING; the document is `COMPLETED`, retrieval can return the earlier run's chunks as well until it is ingested again |
| a `documents.ready` entry names no run | `documents.ready.dlq`; the document is queued again by the sweep |
| the sweeper queues a document again while its entry still waits or runs | both entries are ingested; the first result finishes the document, the second changes nothing |
| more than 50 000 documents wait for ingestion | Redis drops the oldest `documents.ready` entries; their documents are queued again after the stale window, at the cost of an attempt |
| `files.available` without `objectPath` | moved to `files.available.dlq`, nothing registered |
| data-loader cannot store or queue a file | the load goes on and its result counts the file under `failed`; after three in a row, or when no file got through, the whole job ends as failed and says how many files were queued and which datasets to load again. Loading a dataset again adds the missing files; the others are recognised by their content |
| document-service stops between commit and publish | the outbox row survives; the relay publishes it on the next poll after restart |
| the relay stops between publish and delete | the event is published twice; ingestion overwrites its own result (at least once) |
| ingestion worker dies mid-document | no progress events, so the sweeper queues it again (the same run, so it continues from its checkpoint); third time → `FAILED` |
| `ingestion.complete` arrives after a DELETE | refused by the transition guard; the document stays `DELETING` |
| two uploads of the same new content at once | one inserts, the other gets 409 `DOCUMENT_CONFLICT` (`documents_pkey`) |
| tenant row missing | 404 `TENANT_NOT_FOUND` (constraint name mapping in `GlobalExceptionHandler`) |

**Reprocessing** runs ingestion again from the stored file: after a failure, or after ingestion
changed. A tenant admin (`documents:rw`, as for uploading) uses the Reprocess button of a
finished or failed document; one still being ingested is left to its run and the sweeper. The
web UI sends `POST /api/v1/documents/{id}/reprocess` with the domain the document was ingested
with, because a reprocess without one drops it: an upload's `metadata.domain_hint`, a sample
dataset's `metadata.domain`. The gateway route `document-service-reprocess` forwards it; a
reprocess adds no document, so no quota applies. Document-service checks the ACL on the locked row.

Demo: upload in the UI, then find the object in the WebUI at `http://localhost:19001`. Every
file type the upload form offers end to end (text, Markdown, Word, PDF with a text layer, scanned
PDF, PowerPoint, Excel), from upload to a cited answer, a reprocess of the text file, deletion,
then the refusals: a file of another type (415) and an oversized Word file (FAILED at once):
`cd tests/integration && uv run --frozen python run_ingestion_suite.py` (`--only Refusals` for the last).

### Document status

Every status write goes through one table, `domain/DocumentLifecycle`, applied in the `WHERE`
clause of the update, so a writer that lost a race changes nothing instead of overwriting.
Contract: [contracts/document-lifecycle.md](../../contracts/document-lifecycle.md).

```mermaid
stateDiagram-v2
  [*] --> PENDING: upload / files.available
  PENDING --> PROCESSING: queued
  PROCESSING --> PROCESSING: queued again (sweeper) / reprocess (new run)
  PROCESSING --> COMPLETED: ingestion.complete
  PROCESSING --> FAILED: ingestion.complete / attempts used up
  FAILED --> COMPLETED: a retry succeeded
  PENDING --> FAILED: could not be queued
  FAILED --> PENDING: uploaded again
  DELETING --> PENDING: uploaded again (deletion cancelled)
  COMPLETED --> PENDING: reprocess
  PENDING --> DELETING: DELETE
  PROCESSING --> DELETING: DELETE
  COMPLETED --> DELETING: DELETE
  FAILED --> DELETING: DELETE
  DELETING --> [*]: stores cleaned, row removed
```

| File | Role |
|---|---|
| `domain/DocumentLifecycle.kt` | the table: `allowedFrom(target)`, `UNFINISHED`, `RESTARTED_BY_UPLOAD`, `REPROCESSABLE`, `STARTED_BY_REPROCESS` |
| `repository/DocumentRepository.kt` | `markProcessing/Completed/Failed` (guarded updates), `findForUpdate` (row lock), `claimStale`, `touchProcessing`, `deleteIfDeleting` |
| `service/DocumentService.kt` | `register` (upload and re-upload), `reprocessDocument`, `mark*` returning whether the move happened, `markForDeletion`, `deleteAllDocuments` |
| `entity/Document.kt` | `@Version`, `ingestAttempts`, `Persistable` so a new document always INSERTs |

Who is told: every transition is published as a `DocumentStatusEvent` carrying the document's
ACL, and `SseEmitterRegistry` sends it, like the snapshot on connect, only to subscribers that
ACL admits. A connection is ended at `docintel.status-stream.max-age` (15 min) so the identity
it filters by is renewed ([sse-contracts.md](../../api/sse-contracts.md)).

Which protection applies where: a status move that needs no prior read is a guarded UPDATE; a
read-modify-write of one document (upload, delete, reprocess) takes the row lock, and a
caller's right to read it is checked on the locked row; `@Version` catches any
`save` from a stale read that slipped past both.

### Document deletion

Trigger: `DELETE /internal/documents/{id}` (202), a clean-up job
(`POST /internal/documents/cleanup/jobs`, a filter), or `DELETE /internal/documents/all`.

1. `markForDeletion` locks the row, checks the caller against the row's ACL (a document the
   caller may not read answers 404 and is left alone), sets `DELETING` and inserts a `deletion_tasks` row in one
   transaction, and drops the document's unpublished outbox event. Delete-all drops the tenant's vectors, then marks its documents page by page
   (200 per transaction, so the tenant's rows are not all locked at once), each with a task;
   it is the one deletion that ignores the ACL. A clean-up job (`CleanupJobService`) snapshots
   the ids matching its filter that its caller may read (`DocumentSpecifications.fromFilters`)
   and calls `markForDeletion` for each as that caller.
2. `DeletionTaskWorker` runs every 30 s. It claims due tasks with `FOR UPDATE SKIP LOCKED` and
   sets a lease (`claimed_until`), commits, then works outside any transaction, one task at a
   time. Before each task it renews that task's lease to 15 min (`renewLease`); a task that was
   cancelled or taken over is skipped:
   - deletes the Qdrant vectors (`qdrant_done`);
   - calls `StorageService.deleteDocumentFiles`, which lists `docs/{hash}/` and runs batched
     `DeleteObjects` (`object_store_done`);
   - when both flags are set, deletes the chunks, then the row only if it is still `DELETING`
     (`deleteIfDeleting`); a document uploaded again meanwhile is kept and the task `CANCELLED`.
3. A failed step releases the lease and retries after a backoff (2^attempts min, capped at 60).
   After 10 attempts the task is `DEAD`. Every outcome is written with `release`, which matches
   only a task still PENDING under this worker's lease: an overtaken worker writes nothing.
4. A missing tenant bucket counts as deleted. A per-key failure throws `ObjectDeletionException`
   and is retried.

| When things go wrong | Effect |
|---|---|
| the worker dies holding a task | the lease runs out after 15 min; any replica picks the task up |
| two replicas poll at once | each claims different tasks; neither waits |
| the same content is uploaded during deletion | deletion cancelled, document re-ingested under the same id |

### Browser sign-in (gateway session)

Trigger: a visitor opens a protected page or clicks Sign In; the web UI (`login` in
`services/web-ui/src/lib/auth.ts`) sends the browser to
`GET /oauth2/authorization/zitadel?return=/path` on the gateway.

```mermaid
sequenceDiagram
  participant B as Browser
  participant GW as api-gateway
  participant R as gateway-redis
  participant IDP as Zitadel
  B->>GW: GET /oauth2/authorization/zitadel?return=/documents
  GW->>R: session: request (state, nonce, PKCE verifier), return path, 10 min
  GW-->>B: 302 IdP authorize + cookie
  B->>IDP: sign in
  IDP-->>B: 302 /login/oauth2/code/zitadel?code&state
  B->>GW: callback + cookie
  GW->>IDP: POST token (code, verifier, client secret)
  IDP-->>GW: access, refresh, id token
  GW->>R: session: new id, tokens, CSRF token, 8 h idle
  GW-->>B: 302 UI /documents + new cookie
  B->>GW: GET /api/v1/documents + cookie
  GW->>R: load session
  GW->>GW: validate the access token as any bearer token
```

1. `SignInRequests` builds the authorization request with PKCE and stores the return path
   (`ReturnPath`: a path of the UI or `/`).
2. On the callback Spring Security checks `state`, exchanges the code
   (`authorizationCodeTokenResponseClient`, 2 s connect and 5 s response timeout) and verifies
   the id token (`idTokenDecoderFactory`: signature, issuer, audience, times; then the nonce).
   `SessionTokenStore` puts the tokens into the session.
3. `SignedIn` changes the session id, sets the idle timeout, stores the CSRF token and
   redirects to the UI; if any of that fails the session is ended.
4. Later requests: §3 "Browser session at the gateway".
5. Sign-out: `POST /auth/logout` drops the session, deletes the cookie and answers the IdP's
   end-session address (client id and return address, no token); Zitadel asks the user to
   confirm there.

| When things go wrong | Effect |
|---|---|
| unknown `state`, refused code, id token that does not verify | 302 to `<ui>/?signin=failed`, the session dropped unless it was already signed in; the reason is in the gateway log (`Sign-in failed: <code> (<what was checked>)`) |
| the user never returns from the IdP | the pre-sign-in session expires after 10 min |
| the IdP refuses a renewal | 401; the session is no longer signed in |
| the IdP is unreachable at a renewal | 503 `SERVICE_UNAVAILABLE`; the session is kept and the next request tries again |
| `gateway-redis` is down | the session cannot be loaded: requests by cookie fail; bearer-token requests do not touch the session store |
| `gateway-redis` restarted | it keeps nothing on disk: every user signs in again |
| a request loaded the session just before another request's renewal was stored | it renews with the old refresh token, the IdP refuses, and the removal of its tokens is saved over the renewed ones: the session is signed out and the user signs in again |
| `gateway-redis` does not answer | requests by cookie fail after the 2 s command timeout with 500 `INTERNAL_ERROR` |

Demo: open `http://localhost:3001/documents` signed out, sign in at Zitadel, and look at
`http://localhost:8080/auth/session` and at the browser's storage (no token).

### Tenant deletion

Trigger: `DELETE /internal/tenants/{id}` (platform admin) → 202. Why a task and not a
request: [ADR-0009](../../adr/0009-tenant-deletion-task.md).

```mermaid
sequenceDiagram
    participant A as admin-service
    participant W as TenantDeletionWorker
    participant Z as Zitadel
    participant D as document-service
    participant O as rag, analytics, Qdrant, object store
    A->>A: tenant DELETING + task (one transaction)
    W->>Z: deactivate organisation
    Note over W: quiet period, 16 min: issued tokens expire
    loop every 15 s until 0
        W->>D: DELETE /internal/tenant-data
        D-->>W: documents_remaining
    end
    W->>O: conversations, analytics rows, cache entries, collection, bucket
    W->>A: users, tenant row, id retired, task DONE (one transaction)
```

1. `TenantManagementService.requestDeletion` refuses `default` and an unknown tenant, locks
   the tenant row, sets `status = DELETING` and writes the task (`step =
   DEACTIVATE_ORGANISATION`).
2. `TenantDeletionWorker.runDue` (every 15 s) claims the task that has been due longest with a
   10-minute lease, runs its step through `TenantDeletionSteps` with no transaction open, and
   records what `TenantDeletionPolicy` decides, in a statement that names the lease.
3. After the deactivation the next step is due 16 minutes later.
4. `PURGE_DOCUMENTS` asks document-service until it reports no document row; the per-document
   work there is the document deletion flow above.
5. `REMOVE_TENANT` is one transaction: users, tenant row, `tenant_zitadel_orgs.deleted_at`,
   task `DONE`.

| File | Role |
|---|---|
| `admin-service/.../domain/TenantDeletion.kt` | steps and their order; `TenantDeletionPolicy`: what follows an outcome (advance, poll, back off, block) |
| `.../repository/TenantDeletionTaskRepository.kt` | the task row; claim with lease; lease-guarded writes |
| `.../service/TenantDeletionSteps.kt` | one remote call per step; failure thrown, refusal returned |
| `.../scheduler/TenantDeletionWorker.kt` | claim → run → record; the last step's transaction; `TenantDeletionSchedule` |
| `.../config/TenantDeletionProperties.kt` | `docintel.tenant-deletion.*`: poll interval, quiet period, lease, backoff |
| `document-service/.../controller/TenantDataController.kt` | `DELETE /internal/tenant-data`, admin-service only |
| `analytics-service-py/src/tenant_data.py` | removal of the tenant's ClickHouse rows |

| When | Then |
|---|---|
| a step fails (dependency down, 5xx, timeout) | same step again after 30 s, doubling to 15 min, for as long as it fails; ERROR log per failure; `GET …/deletion` shows `attempts` and `detail` |
| document-service still has documents | not a failure: asked again in 15 s; `detail` says how many remain |
| the organisation owns the DocIntel project or holds no grant of it | task `BLOCKED`, nothing removed; asking for the deletion again makes it due |
| a row still refers to the tenant at the last step (written by a job with a service token after the removal) | the transaction fails, the tenant row stays, and after 15 min the task goes back to `PURGE_DOCUMENTS` and removes again |
| analytics-service has queued the removal and not finished (503 `TENANT_REMOVAL_PENDING`) | not a failure: asked again in 15 s |
| a step has been "not complete yet" for over an hour | WARN log per poll; `detail` says what remains |
| the worker dies mid-step | the lease runs out after 10 min and the step is run again |
| a worker overruns its lease | another worker runs the step; the late result is not recorded |
| the deletion is requested twice | one task; the second request returns it unchanged |

Demo: `DELETE /api/v1/tenants/{id}` as a platform admin, then
`GET /api/v1/admin/tenants/{id}/deletion`; with `TENANT_DELETION_QUIET_PERIOD=PT10S` on
admin-service the whole run takes under a minute.

Tenant creation calls `ProvisioningService.createTenantBucket`, best-effort: document-service
creates the bucket on the first upload anyway.
