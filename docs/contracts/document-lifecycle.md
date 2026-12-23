# Document lifecycle and document-service error codes

What a caller of document-service may rely on: the statuses a document can have, which moves
between them happen, and the error codes the service puts in its problem documents
([errors](errors.md)).

## Statuses

`status` is a string, constrained in the database (`documents_status_check`).

| Status | Meaning |
|---|---|
| `PENDING` | registered, not yet queued; since the outbox only inside the registering transaction, so callers do not normally see it |
| `PROCESSING` | queued (its `documents.ready` event is stored and will be published) or being ingested; the status an upload answers with |
| `COMPLETED` | chunks and vectors written |
| `FAILED` | ingestion failed, could not be queued, or was given up; `error` holds the reason |
| `DELETING` | deletion accepted (202); stores are being cleaned, then the row is removed |

## Moves

A move not listed does not happen: the writer changes nothing and no event is sent.

| To | From | Caused by |
|---|---|---|
| `PROCESSING` | `PENDING`, `PROCESSING` | upload queued; stale document queued again; `POST /documents/{id}/reprocess` of an unfinished document |
| `COMPLETED` | `PROCESSING`, `FAILED` | `ingestion.complete` with status `COMPLETED` for the run the document waits for; from `FAILED` when that run succeeds after a failure was reported |
| `FAILED` | `PENDING`, `PROCESSING` | `ingestion.complete` with status `FAILED` for the run the document waits for; queueing failed; attempts used up |
| `PENDING` | `FAILED`, `DELETING` | the same content uploaded again |
| `PENDING` | `COMPLETED`, `FAILED` | `POST /documents/{id}/reprocess` |
| `DELETING` | `PENDING`, `PROCESSING`, `COMPLETED`, `FAILED` | `DELETE` of the document or of all documents |

Consequences a caller can rely on:

- A document whose deletion was accepted is never reported `COMPLETED`, `PROCESSING` or `FAILED`
  afterwards, whatever ingestion was doing.
- A completion is final for that ingestion: a failure report that arrives after it changes
  nothing. A failure is not: `FAILED` becomes `COMPLETED` if the ingestion succeeds on a retry.
- Every start of a document (upload, upload over a failed or deleting one, reprocess) is a run
  with its own id (`attemptId` in [`documents.ready`](events.md)). Once a document is started
  again, the result of an earlier run changes nothing, whatever it says. An unfinished document
  queued again by the stale-document sweep stays in the same run: the first result finishes it.
  A result that names no attempt is judged by status alone.
- Uploading the same content again while it is `DELETING` cancels the deletion; the document keeps
  its id and is ingested again.
- Uploading content whose document is `PENDING`, `PROCESSING` or `COMPLETED` returns that document
  unchanged (a duplicate).
- A reprocess of a `DELETING` document changes nothing and answers with its status. Of any
  other document it starts a new run with the domain hint of the request, also while the
  document is `PENDING` or `PROCESSING`. The run in progress loses the document: its result no
  longer changes the status, its next chunk write is refused, and it removes the vectors it
  wrote ([chunk writes](#chunk-writes-belong-to-a-run)). The hint is kept
  with the document (`metadata.domain_hint`) and used when the stale-document sweep queues the
  run again.
- A document is queued for ingestion at most `docintel.ingestion.max-attempts` times (default 3),
  then `FAILED` with `Ingestion did not finish after N attempts.` A re-upload or reprocess resets the
  count.
- An unfinished document untouched for `docintel.ingestion.stale-after` (default 10 min) is queued
  again; `documents.progress` events count as a touch.

## Error codes

| Status | Code | When |
|---|---|---|
| 403 | `SERVICE_CALLER_REQUIRED` | `DELETE /internal/tenant-data` called by anyone but admin-service |
| 400 | `TENANT_ID_INVALID` | a cleanup names a `targetTenantId` that is not a tenant id ([tenant-id.md](tenant-id.md)) |
| 400 | `ACL_INVALID` | the `acl` of an upload is not the documented object ([document-acl.md](document-acl.md#setting-it-post-apiv1documents)) |
| 400 | `ACL_EXCLUDES_UPLOADER` | the requested ACL would not let the uploader read the document |
| 403 | `ACL_REQUIRES_USER` | an `acl` sent by a caller that is not a user |
| 403 | `CLASSIFICATION_ABOVE_CLEARANCE` | the requested classification is above the uploader's clearance |
| 403 | `DOCUMENT_QUOTA_EXCEEDED` | an upload would add a document beyond the tenant's document quota ([quotas.md](quotas.md#documents)); nothing is registered |
| 409 | `ACL_CONFLICT` | the same content is already stored with another ACL than the one asked for, or with one that does not let the uploader read it; the stored ACL is kept and the document is not returned |
| 404 | `TENANT_NOT_FOUND` | the tenant of the request has no row in `tenants` |
| 404 | `DATA_SOURCE_NOT_FOUND` | the addressed data source does not exist in the caller's tenant; a document names a data source that does not exist |
| 404 | `DOCUMENT_NOT_FOUND` | the addressed document (read, chunks, delete, reprocess) does not exist in the tenant or is not the caller's to read: one answer for both ([document-acl.md](document-acl.md)); chunks were sent for a document that does not exist |
| 404 | `CHECKPOINT_NOT_FOUND` | the ingestion run asked for its checkpoint and has saved none ([Chunk writes belong to a run](#chunk-writes-belong-to-a-run)) |
| 404 | `CLEANUP_JOB_NOT_FOUND` | the addressed cleanup job (status, cancel, event stream) does not exist in the caller's tenant |
| 404 | `NOT_FOUND` | nothing is served at the path |
| 409 | `DOCUMENT_CONFLICT` | two requests changed the same document at once (retry), or a document with this content already exists or is being created |
| 409 | `CONFLICT` | a cleanup job is already running for the tenant |
| 403 | `FORBIDDEN` | the caller may not perform the operation (see [internal-auth.md](internal-auth.md)); another tenant was named with `tenant_id` or `targetTenantId` without the `documents:delete_all` permission |
| 413 | `PAYLOAD_TOO_LARGE` | the upload exceeds the size limit |
| 400 | `MALFORMED_REQUEST` | an id that is not a UUID, a parameter or body field of the wrong form (an unknown status), a missing required parameter or `file` part, a body that is missing or not JSON, a list ordered by a field other than `chunkCount`, `classification`, `contentType`, `createdAt`, `fileSize`, `filename`, `status`, `updatedAt`; the message names the parameter, never the value sent |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | an upload that is not `multipart/form-data`; a JSON operation sent another content type |
| 415 | `UNSUPPORTED_FILE_TYPE` | an upload whose file name has no extension, or one outside `.pdf .docx .doc .txt .csv .md .rtf .odt .pptx .xlsx` (any case); checked before anything else of the file, so nothing is stored and the same bytes under an accepted name are not answered; the detail lists the accepted types and does not repeat the name |
| 405 | `METHOD_NOT_ALLOWED` | the path exists and does not support the method; the `Allow` header names those it does |
| 500 | `INTERNAL_ERROR` | anything else; details are in the log under `requestId` |

For a write the database refused, `TENANT_NOT_FOUND`, `DATA_SOURCE_NOT_FOUND`,
`DOCUMENT_NOT_FOUND` and `DOCUMENT_CONFLICT` are mapped from the name of the constraint; a
constraint without a mapping is a 500.

## Chunk writes belong to a run

Called by ingestion-service only (service token; not routed by the gateway, denied to users
by OPA). `attemptId` is the `attemptId` of the run's `documents.ready` event.

| Request | Effect |
|---|---|
| `POST /internal/documents/{id}/chunks/bulk?attemptId=` | replaces the document's chunks by the body (text path, once per run; an empty body removes them) |
| `POST /internal/documents/{id}/chunks/append?attemptId=` | removes the chunks other runs left (those whose `metadata.attempt_id` is not this run's), then adds the body (sharded PDF path, once per shard; an empty body is valid). The run's own chunks stay: a second delivery of the run starting over does not remove the shards the first one wrote |
| `GET /internal/documents/{id}/ingest-runs/{attemptId}` | `204` while the run owns the document |
| `PUT /internal/documents/{id}/ingest-runs/{attemptId}/checkpoint` | records how far the run got (sharded PDF path, after each shard): `204`. A document that is no longer `PROCESSING` (a second delivery of the run that finished it) saves nothing and still answers `204` |
| `GET /internal/documents/{id}/ingest-runs/{attemptId}/checkpoint` | `200` with the checkpoint the run saved last; `404 CHECKPOINT_NOT_FOUND` when it saved none, or only another run's is stored |

A checkpoint body is `{"lastCompletedPage": int, "chunkCount": int, "totalPages": int,
"domain": string|null}`: pages `0..lastCompletedPage` (0-based; `-1` for none) are written as
`chunkCount` chunks; `domain` is what the run classified the document as (`null` while
undecided, and when the run was given a domain). `totalPages ≥ 1`, `-1 ≤ lastCompletedPage <
totalPages`, `chunkCount ≥ 0` and a non-blank `domain` of at most 64 characters, otherwise
`400 MALFORMED_REQUEST`; the table checks the same. A document holds one checkpoint, of the run
that saved last; it is removed in the transaction that completes or fails the document, and
with the document. A checkpoint lets a run delivered again (its instance stopped) continue
after its last saved shard with the same chunk positions and domain; it is an optimisation,
and a run that cannot read or save it starts at page one or goes on.

Saves of one run are last writer wins, which is right for deliveries one after the other (a
delivery that started over did write the low pages again). Two deliveries of the same run at
once are not told apart: with deterministic extraction they write the same chunks under the
same ids; with sampled extraction (VLM pages) the counts can differ and rows of the run above
the final `chunkCount` can remain.

A run owns the document while `documents.ingest_attempt_id` equals its id and the document is
not `DELETING`: from its start until a reprocess, an upload that starts the document over, or
a delete. A finished document keeps its run, so a second delivery of that run is still
accepted. For any other run, and for a document that does not exist in the caller's tenant,
every request of this table answers `409` with the code `INGEST_RUN_SUPERSEDED` and writes
nothing.

The chunk and checkpoint writes check ownership under the document's row lock, the lock a reprocess, an
upload, a delete and the start of a run take: a write that was accepted has committed before
the document moves on, and the next run's first write removes it. The `GET`s take no lock:
their answer was true at the moment it was read.

Proved by `DocumentLifecycleTest` "a run owns a document's chunk writes while the document
waits for it or was finished by it", "a run does not own the writes of a document that waits
for another run, for none, is being deleted or is gone"; `DocumentLifecycleIntegrationTest`
"the chunks of a run the document was reprocessed away from are refused, and the new run
removes what it left", "a second delivery of a run starting over does not remove the shards the
first one wrote", "every shard of a run removes what other runs and the time before runs left,
an empty shard too", "a second delivery of the run that finished a document may still write
its chunks", "chunks are refused for a document being deleted, one that is gone and another
tenant's", "a chunk write that meets a reprocess in progress waits for it and is then refused";
`DocumentControllerTest` "chunks of another run get 409 INGEST_RUN_SUPERSEDED and nothing is
stored"; `IngestCheckpointTest` (every rule of the checkpoint above).

## Schema (Flyway V7, V8, V13)

| Column / constraint | Purpose |
|---|---|
| `documents.version` | optimistic lock; bumped by every status move |
| `documents.ingest_attempts` | times queued; reset by a re-upload or reprocess |
| `documents.ingest_attempt_id` | the run the document waits for; new on every start, kept by the stale-document sweep's re-queue, never reused |
| `documents_status_check`, `deletion_tasks_status_check` | status strings limited to the known sets |
| `idx_documents_unfinished` | partial index on `updated_at` for the stale-document sweep |
| `deletion_tasks.claimed_until` | lease of the worker that holds the task |
| trigger `documents_updated_at` | dropped (V8): `updated_at` is written by the application only |
| `processing_checkpoints` | one row per document: the checkpoint of the run in `attempt_id` (V13; created unused in V5). `ON DELETE CASCADE` from `documents`; row-level security like `documents` |
