# ADR-0009 — A tenant's deletion is a recorded task; its creation stays one request

- Status: accepted
- Date: 2026-12-19

## Context

`DELETE /tenants/{id}` ran every removal inside the request, in a fixed sequence with no
record of how far it got:

| Step, in the old order | What went wrong |
|---|---|
| ask document-service to delete all documents | asynchronous there; the request went on at once |
| delete the tenant row | document, chunk, data-source and conversation rows refer to it without `ON DELETE CASCADE`, so with any document or data source left the delete failed and the request answered 500, after the organisation was deactivated and conversations were gone |
| delete the analytics data | the route did not exist (added since); the failure was logged and ignored |
| drop the collection, delete the bucket | ran after the row was gone, so a failure left nothing to retry from; the bucket was almost always non-empty and stayed |

Access tokens issued before the organisation's deactivation stay valid for up to 15 minutes
(the gateway validates them locally), so data could also be written behind a finished step.

Tenant creation had the opposite history: it once held a transaction across three remote
calls, and has since been reordered so that it holds none and converges when repeated (the
organisation id is reserved first; a retry finds the organisation it created).

## Decision

1. **Deletion is a row in `admin.tenant_deletion_tasks`.** The request marks the tenant
   `DELETING`, writes the task in the same transaction and answers 202.
   `TenantDeletionWorker` runs the steps.
2. **The steps run in one order, one at a time**, `step` naming the next:
   `DEACTIVATE_ORGANISATION` → `PURGE_DOCUMENTS` → `PURGE_CONVERSATIONS` → `PURGE_ANALYTICS`
   → `PURGE_CACHE` → `DROP_COLLECTION` → `PURGE_BUCKET` → `REMOVE_TENANT`. Every step can be
   run again after it succeeded; that is the only guarantee the worker needs from a step.
3. **Nothing is removed until the tokens have expired.** After the deactivation the next
   step is due one quiet period later (16 minutes: token lifetime plus a margin).
4. **`PURGE_DOCUMENTS` is complete when document-service reports no document row left**
   (`DELETE /internal/tenant-data`, repeated every 15 seconds). At zero that route also
   removes the tenant's data sources, so nothing in the documents schema refers to the tenant.
5. **The tenant row goes last**, in one transaction with its users, the id's retirement and
   the task's completion. A row that still refers to the tenant fails that transaction: the
   foreign keys are the final check that the removal was complete. The task then goes back
   to `PURGE_DOCUMENTS` after the longest wait (15 minutes) and runs the removals again,
   because retrying the delete alone would fail the same way for ever.
6. **A step is claimed with a lease** (one `UPDATE … FOR UPDATE SKIP LOCKED … RETURNING`),
   run with no transaction open, and its result recorded by a statement that names the
   lease. A worker that overran records nothing.
7. **A failed step is retried for as long as it fails**: 30 seconds, doubled per failure,
   at most 15 minutes, plus jitter; each failure is logged at ERROR. There is no dead
   state: what remains is other people's data, and a deletion that stops is worse than one
   that keeps asking. The one exception is a refusal no retry changes (the organisation is
   not a tenant organisation): the task becomes `BLOCKED` until the deletion is requested
   again.
8. **Creation stays synchronous.** It already holds no transaction across a remote call and
   converges on retry; a failed creation leaves no tenant row for anyone to use. A
   `PROVISIONING` state and a second worker would add a state every reader of `tenants`
   must handle, for no failure they would repair that a repeated request does not.

## Consequences

- A deletion takes at least the quiet period. The tenant stays listed as `DELETING` with
  `GET /tenants/{id}/deletion` showing the step, the failure count and the last reason.
- `DELETE /tenants/{id}` no longer answers 502 or 409 `TENANT_ORG_PROTECTED`: a Zitadel
  failure is a retried step, a protected organisation a `BLOCKED` task.
- A tenant's bucket is emptied and removed; the open decision "tenant deletion leaks
  buckets" is closed.
- During the quiet period the tenant's users with a valid token can still read and write.
  Requests of a `DELETING` tenant are not refused at the gateway (it holds no tenant state).
- Metrics `docintel.tenant_deletions.pending` and `.blocked`; alerting on them is not set up.

## Not covered

- The quiet period covers user tokens. A backend holding a service token (a data-loader job
  already running for the tenant) can still write a document after `PURGE_DOCUMENTS`; the
  last step then fails and the removals run again (decision 5). document-service does not
  refuse writes for a `DELETING` tenant, and an object such a job stores after
  `PURGE_BUCKET` in a round that then succeeds stays in a recreated bucket.
- No test runs the worker as `docintel_admin` under row-level security; the test database
  role bypasses it. The worker fails the last step when it cannot see the tenant row, and
  the run on the development stack is the evidence that it can.
- An ingestion run in flight when `DROP_COLLECTION` runs can recreate an empty collection;
  its document is gone by then, so it writes no chunk rows. The collection stays.
- Incomplete multipart uploads and object versions in the bucket are not removed; neither
  is used by the services.
- A tenant created before this change and deleted half-way by the old sequence has no task;
  asking for its deletion again creates one if its row still exists.
