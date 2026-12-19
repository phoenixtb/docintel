# ADR-0007 — Events carry an envelope; an ingestion result names its run; `documents.ready` is a work queue

- Status: accepted. The trace part is a bridge: no service has a tracer yet (decision 4).
- Date: 2026-12-17

## Context

A pipeline stream entry was one field, `payload`. After
[ADR-0005](0005-document-outbox-polling-relay.md) and
[ADR-0006](0006-stream-redelivery-and-dead-letter.md) four things were still missing.

| Weakness | Consequence |
|---|---|
| An event had no identity | document-service's inbox recognised the same stream entry delivered again, not the same event published twice (a producer's retry after a timeout) |
| An event had no version | a producer changing the meaning of a payload could not be told from one that had not; consumers would misread instead of refusing |
| Nothing linked the hops of one document | following a file from data-loader through document-service to ingestion-service meant matching document ids and times across three logs |
| `ingestion.complete` did not say which ingestion it answered | the late result of an ingestion from before a finished document was reprocessed or uploaded again completed or failed the document on behalf of the new one, and removed the new one's waiting `documents.ready` |
| `documents.ready` was never trimmed | it grew by one entry per queueing for ever, in a Redis that rejects writes when full; its consumer is slow, so a length bound alone would drop unconsumed work |

## Decision

1. **Envelope as stream fields beside `payload`**: `v`, `id`, `occurredAt`, `traceparent`.
   Fields, not a JSON wrapper: a consumer that reads only `payload` is unaffected, so producers
   and consumers can be deployed in either order and old entries stay readable. Every field is
   optional on the read side.
2. **`v` is the major version of envelope and payload together**, `1` today; an entry without
   it predates the envelope and is version 1. A consumer dead-letters an entry whose `v` it
   does not know (`unsupported version: …`) instead of reading it. Adding an optional payload
   field is not a new version.
3. **`id` identifies the event, not the entry.** The outbox row id for `documents.ready`; a
   UUID derived from (`documents.ready` entry id, outcome) for `ingestion.complete`, so every
   publish of that outcome has the same id; a new UUID per file for `files.available`.
   document-service's inbox keys on `id` when the entry has one and on the entry id otherwise.
   ingestion-service has no inbox: a `documents.ready` event on the stream twice is ingested
   twice, as before.
4. **`traceparent` is the W3C trace context, propagated by hand.** The first publisher of a
   chain starts a trace (data-loader per file; the outbox for an upload or a sweep). A consumer
   publishes what it publishes because of an entry with that entry's `traceparent`, and puts
   the trace id in its log context (`traceId` in document-service's log pattern, `trace=` in
   ingestion-service's processing line). `EventTrace` (Kotlin) and `new_traceparent` (Python)
   exist only until a tracer supplies the context.
5. **Attempt identity is per run, not per queueing.** A run starts when a document goes from
   PENDING to PROCESSING (upload, upload over a failed or deleting document, reprocess of a
   completed or failed one) and when a reprocess is requested for an unfinished document:
   `documents.ingest_attempt_id` gets a new UUID. A document already PROCESSING that the
   sweeper queues again after a silent stale window keeps it. The id is sent as
   `documents.ready.attemptId` and echoed in `ingestion.complete.attemptId`. A result that
   names an attempt is applied only if the document still waits for that run (the condition is
   in the `WHERE` clause of the status update); a result without one is judged by status
   alone, as before. `documents.ready` always carries the id; ingestion-service dead-letters
   an entry without one.
6. **`documents.ready` is a work queue.** It has one consumer group; ingestion-service deletes
   an entry in the transaction that acknowledges it (`WORK_QUEUES` in
   `docintel_common.messaging`). The stream holds what waits or is being ingested, and its
   length is the backlog. The publisher still trims with `MAXLEN ~ 50 000`
   (`messaging.streams.documents-ready-max-length`) as a ceiling.
7. **Alert on Redis memory** at 70 % of `maxmemory` for 5 minutes (`RedisMemoryHigh`).

## Why not

| Alternative | Why not |
|---|---|
| Envelope as a JSON object around the payload | every consumer breaks until it is upgraded; producers and consumers must then deploy together |
| A `type` field | each stream carries one type and the stream name says it; add the field with the first stream that carries two |
| `ingest_attempts` as the attempt identity | the counter restarts on a reprocess, and a deleted document uploaded again is a new row starting at 1: two different runs would share a number |
| A new id on every queueing, the sweeper's included | waiting in `documents.ready` counts as silence for the sweeper, so with a backlog longer than the stale window every document is queued again before its first entry is reached. Each re-queue would make the previous entry's result out of date: every document ingested up to `max-attempts` times and shown FAILED until the last entry is reached. A re-queue is the same document under the same run, so either result may finish it (the sweeper re-queues with the hint stored in the document's metadata, `auto` if none was stored) |
| Accept the result of any run (the vectors are written either way) | a reprocess of a failed document may use another domain hint while the failed run's last delivery still writes the same points; the document would read COMPLETED with the earlier run's chunk count while its vectors are being replaced |
| A length bound alone for `documents.ready` | the bound drops the oldest entries, which are the ones waiting longest; sized to never drop, it does not bound memory |
| Hold the relay back while the stream is full | a sweep replaces a waiting outbox row with a newer one, so under a long backlog a document would keep moving to the back; needs the sweeper redesigned first |
| Adopt OpenTelemetry now | its own change across seven services; the envelope field is what the tracer will need and can be filled from then on |

## Consequences

- A completed or failed document that is reprocessed or uploaded again while an earlier
  ingestion of it has not reported yet (a redelivery, a run the sweeper gave up on) stays
  PROCESSING until the new run reports; the earlier result, COMPLETED or FAILED, is ignored.
- A reprocess requested while the document is PENDING or PROCESSING starts a run as well
  (amended after acceptance; first it queued the current run again, so with another domain
  hint the first result, from the earlier hint, finished the document). `reprocessDocument`
  drops the attempt id under the row lock and the queueing assigns a new one; the hint asked
  for is stored in the document's metadata, which is what the sweeper queues the run again
  with. The earlier run is not stopped: it ingests to the end and its result does not change
  the status. (Amended again: chunk ids, vector points and the shard checkpoint are keyed by
  run; document-service refuses the chunk writes of a run the document no longer waits for,
  and ingestion-service then stops that run and removes its points. A finished run removes
  the points of earlier ones. See `docs/contracts/vector-store.md`, Runs.)
- Within a run nothing changes: a document the sweeper queued again is finished by whichever
  entry reports first, and one failed by the sweeper's limit is still completed by a late
  success of that run.
- Results of two queueings of one run can still contradict each other (FAILED from one,
  COMPLETED from the other); COMPLETED wins, as before.
- A sweep or an upload starts a new trace; the trace of the entry that first registered the
  document is not continued across a re-queue.
- `XLEN documents.ready` is the ingestion backlog plus what is in flight.
- If the backlog passes the ceiling, Redis drops the oldest entries, in flight or not. A dropped
  entry in flight loses its pending record at the next heartbeat or claim; from the heartbeat
  after that its result is discarded, and the sweeper queues the document again after the
  stale window, which uses one of the document's queueings.
- Entries acknowledged before this decision stay in `documents.ready` until removed by hand
  (mental model, §9).
- `documents.progress` and `analytics.query` get the envelope from `RedisStreamBus.publish` but
  their consumers ignore it; per-page progress published from the pipeline thread has none.
