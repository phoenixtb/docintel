# Document lifecycle and document-service error codes

What a caller of document-service may rely on: the statuses a document can have, which moves
between them happen, and the error codes of the service's envelope
(`{"error": {"code", "message", "requestId"}}`).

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
  document is `PENDING` or `PROCESSING`. The run in progress is not stopped: its result no
  longer changes the status, but it still writes its chunks and vectors under the same ids:
  the stored content is that of whichever run wrote last, possibly the earlier one, also
  after the document is `COMPLETED`. The hint is kept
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
| 404 | `TENANT_NOT_FOUND` | the tenant of the request has no row in `tenants` |
| 404 | `DATA_SOURCE_NOT_FOUND` | a document names a data source that does not exist |
| 404 | `DOCUMENT_NOT_FOUND` | chunks were sent for a document that does not exist |
| 404 | `NOT_FOUND` | the addressed resource does not exist |
| 409 | `DOCUMENT_CONFLICT` | two requests changed the same document at once (retry), or a document with this content already exists or is being created |
| 409 | `CONFLICT` | a cleanup job is already running for the tenant |
| 403 | `FORBIDDEN` | the caller may not perform the operation (see [internal-auth.md](internal-auth.md)) |
| 413 | `PAYLOAD_TOO_LARGE` | the upload exceeds the size limit |
| 500 | `INTERNAL_ERROR` | anything else; details are in the log under `requestId` |

The three `*_NOT_FOUND` codes and `DOCUMENT_CONFLICT` for a creation are mapped from the name of
the database constraint that refused the write; a constraint without a mapping is a 500.

## Schema (Flyway V7, V8)

| Column / constraint | Purpose |
|---|---|
| `documents.version` | optimistic lock; bumped by every status move |
| `documents.ingest_attempts` | times queued; reset by a re-upload or reprocess |
| `documents.ingest_attempt_id` | the run the document waits for; new on every start, kept by the stale-document sweep's re-queue, never reused |
| `documents_status_check`, `deletion_tasks_status_check` | status strings limited to the known sets |
| `idx_documents_unfinished` | partial index on `updated_at` for the stale-document sweep |
| `deletion_tasks.claimed_until` | lease of the worker that holds the task |
| trigger `documents_updated_at` | dropped (V8): `updated_at` is written by the application only |
