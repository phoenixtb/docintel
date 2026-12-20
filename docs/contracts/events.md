# Contract — Redis Streams events (document pipeline)

Payloads are JSON in the `payload` field of each stream entry, with camelCase keys. Topic names
live in `docintel_common.messaging` (Python) and `StreamTopics` (Kotlin). This page covers the
three topics that carry document and object-store references. `documents.progress` and
`analytics.query` are not catalogued yet.

## Envelope

Stream fields beside `payload`, the same on every topic
([ADR-0007](../adr/0007-event-envelope-and-attempt-identity.md)). All are strings.

| Field | Written | Meaning |
|---|---|---|
| `v` | always | major version of envelope and payload together; `1`. Absent means 1 (written before the envelope) |
| `id` | always | identity of the event (UUID). The same on every publish of the same event; a different stream entry id each time |
| `occurredAt` | always | ISO-8601 UTC instant the fact happened: outbox row creation for `documents.ready`, publish time elsewhere |
| `traceparent` | by Python publishers always; on `documents.ready` unless the event was queued before the field existed | W3C trace context, `00-<32 hex trace id>-<16 hex span id>-<2 hex flags>`, ids not all zero |
| `payload` | always | the event, JSON |

Rules for a consumer:

- Read `payload` whether or not the other fields are there; ignore fields it does not know.
- `v` other than `1` (a higher number, or not a number): do not read the payload; move the
  entry to `<stream>.dlq` with reason `unsupported version: <v>`.
- A malformed `traceparent` is treated as absent. The trace id is that of what caused the
  event: the request being served or the entry being handled when it was queued; with
  neither, the publisher starts a trace. The span id names the span that queued the event when
  the publisher is traced (ADR-0013), and is otherwise the one of the causing entry or a
  random one: a consumer must not expect a stored span behind it. The flags' lowest bit says
  whether the trace is sampled; a consumer that exports spans follows it.
- An optional payload field can be added without a new version; a removed or re-typed field,
  or a changed meaning, is a new `v`.

Who starts what:

| Topic | `id` | `traceparent` |
|---|---|---|
| `files.available` | new per file | new per file |
| `documents.ready` | the outbox row's id; the relay's republish repeats it (its consumer does not deduplicate) | that of the `files.available` entry being handled; new for an upload or a sweep |
| `ingestion.complete` | derived from the `documents.ready` entry id and the outcome; a retried publish repeats it | that of the `documents.ready` entry |

Proved by `test_an_event_is_read_with_the_envelope_it_was_published_with`,
`test_an_entry_written_before_the_envelope_is_read_as_version_1`,
`test_an_entry_of_a_version_the_reader_does_not_know_is_dead_lettered_unread` (Python);
`EventEnvelopeTest`, `StreamConsumerTest` "an entry of a version the consumer does not know is
dead-lettered unread, on both streams", `OutboxIntegrationTest` "the published entry carries the
outbox row's id, time and trace, and names the document's attempt" and "an event queued while a
stream entry is handled continues that entry's trace" (Kotlin);
`test_files_available_starts_the_pipeline_with_an_event_id_a_time_and_a_trace`,
`test_the_result_names_the_attempt_and_continues_the_trace_of_its_entry`,
`test_a_result_published_again_has_the_same_event_id_another_outcome_or_entry_another`.

## `files.available` — data-loader → document-service

| Field | Type | Required | Meaning |
|---|---|---|---|
| `objectPath` | string | yes | key in the tenant bucket: `docs/{contentHash}/original.{ext}` ([object storage](object-storage.md)) |
| `contentHash` | string (64 hex) | yes | SHA-256 of tenant id + bytes; the document id derives from it |
| `tenantId` | string | yes | owning tenant; the bucket is `docintel-{tenantId}` |
| `filename` | string | yes | original file name |
| `contentType` | string | no (`application/octet-stream`) | MIME type |
| `fileSize` | integer | no (`0`) | bytes |
| `dataSourceId` | UUID string | no | data source batch |
| `domainHint` | string | no (`auto`) | routing hint |
| `metadata` | object of strings | no (`{}`) | free-form; copied to the chunks except the keys the pipeline owns ([vector-store.md](vector-store.md#point-payload)) |

A payload without `objectPath`, including the retired `minioPath` shape, is malformed: the consumer
registers nothing and moves the entry to `files.available.dlq` ([dead letters](#redelivery-and-dead-letters-document-service-consumers)).

Producer: `services/data-loader/src/api/main.py` (`_load_dataset_background`).
Consumer: `FilesAvailableConsumer` → `FilesAvailableEvent`.
Proved by:
- `test_publishes_object_path_of_the_uploaded_file` (producer);
- `StreamConsumerTest` "FilesAvailableConsumer carries the data-loader objectPath and domain hint into registration"
  and "FilesAvailableConsumer dead-letters a payload still using the retired minioPath field" (consumer).

## `documents.ready` — document-service → ingestion-service

| Field | Type | Required | Meaning |
|---|---|---|---|
| `documentId` | UUID string | yes | document row id |
| `tenantId` | string | yes | owning tenant |
| `bucket` | string | yes | `docintel-{tenantId}` |
| `objectPath` | string | yes | key of the original file |
| `filename` | string | yes | original name; its suffix selects the parser |
| `domainHint` | string | no (`auto`) | routing hint |
| `metadata` | object | no (`{}`) | copied from the document |
| `acl` | object | no (internal, open) | who may read the document: `classification`, `allowedRoles`, `allowedUsers` ([document-acl.md](document-acl.md)). Stamped on every chunk. Absent only on events queued before the field existed; present but unreadable fails the document |
| `attemptId` | UUID string | yes | the ingestion run this event belongs to: new when the document is started (upload, upload over a failed or deleting document, reprocess), the same when the stale-document sweep queues an unfinished document again. The consumer writes chunks and vectors as this run ([vector-store.md](vector-store.md#runs)) and returns it in `ingestion.complete` |

Delivery: at least once. The event is stored with the status change and published by a relay
([ADR-0005](../adr/0005-document-outbox-polling-relay.md)); the same event can arrive twice, and
a stale document is announced again with a new entry. The consumer must reach the same result
for a repeat: ingestion overwrites the run's chunks and vectors, whose ids derive from the
document id, the run and the chunk index. An event may arrive for a run the document no longer
waits for (reprocessed, uploaded again, being deleted, gone): the consumer writes nothing for
it, removes what it wrote, acknowledges the entry and reports nothing
([vector-store.md](vector-store.md#runs)). Proved by `OutboxIntegrationTest` (producer side).

The stream is a work queue with one consumer group, `ingestion-service`: the consumer deletes
an entry when it acknowledges or dead-letters it, so the stream holds what waits or is being
ingested. A second group must not be added: it would not see the entries the first one finished.
Proved by `test_acknowledging_on_a_work_queue_deletes_the_entry_elsewhere_it_stays`,
`test_documents_ready_is_the_only_work_queue`.

At the consumer (ingestion-service, [ADR-0006](../adr/0006-stream-redelivery-and-dead-letter.md)):

| Outcome | What happens to the entry | `ingestion.complete` |
|---|---|---|
| ingested | acknowledged | `COMPLETED` |
| source object missing (`NoSuchKey`/`NoSuchBucket`) | acknowledged; never retried | `FAILED` |
| any other failure, delivery 1 or 2 | stays pending; delivered again 100–150 s later, when a worker slot is free | none; a `documents.progress` event with stage `Retrying (attempt N of 3)` keeps the document PROCESSING |
| any other failure on delivery 3 | copied to `documents.ready.dlq`, acknowledged | `FAILED` |
| delivered more than 3 times without an outcome (the worker died each time) | copied to `documents.ready.dlq`, acknowledged | `FAILED` |
| no tenant in the payload, or the payload is not a JSON object | copied to `documents.ready.dlq`, acknowledged | none: there is no tenant to report under |
| no `attemptId` in the payload | copied to `documents.ready.dlq`, acknowledged | none: the document stays as it is and the stale-document sweep queues it again |
| the document no longer waits for the entry's run | acknowledged (after the run's vectors are removed; pending and retried while that fails) | none |

`FAILED` is therefore final for that entry. `documents.ready.dlq` has the dead-letter fields
below. Proved by:
- `test_missing_source_object_fails_document_and_acks_without_retry`;
- `test_object_store_outage_leaves_message_for_redelivery_without_reporting_failure`;
- `test_a_pipeline_error_before_the_last_delivery_is_retried_silently`,
  `test_a_pipeline_error_on_the_last_delivery_fails_the_document_and_dead_letters_the_entry`;
- `test_an_entry_delivered_more_often_than_allowed_is_failed_and_dead_lettered_without_fetching`;
- `test_a_message_without_a_tenant_is_dead_lettered_not_processed_under_default`.

## `ingestion.complete` — ingestion-service → document-service

| Field | Type | Required | Meaning |
|---|---|---|---|
| `documentId` | UUID string | yes | document row id |
| `tenantId` | string | yes | owning tenant |
| `chunkCount` | integer | yes | chunks indexed |
| `domain` | string | yes | classified domain |
| `status` | `COMPLETED` \| `FAILED` | yes | outcome |
| `errorMessage` | string | no | failure reason |
| `attemptId` | UUID string | no | `attemptId` of the `documents.ready` event this answers; always sent by ingestion-service |

document-service applies a result that names an attempt only while the document waits for that
run: once a document is reprocessed, or a finished one uploaded again, the earlier run's result changes nothing, whatever its
status. Results of two queueings of one run both name it, and either applies. A result without
`attemptId` is judged by the document's status alone
([document lifecycle](document-lifecycle.md)). In every case the entry is acknowledged.
Proved by `DocumentLifecycleIntegrationTest` "a run queued again keeps its attempt, so the
result of either queueing completes the document", "reprocessing starts a new run and the
result of the earlier one changes nothing, whatever it says", "reprocessing a document that is
still being ingested starts a new run with its attempts reset", "a failure naming the current run
is applied", "a document the sweeper gave up on is still completed by the run it was waiting
for", "a result without an attempt is judged by the status alone"; `StreamConsumerTest`
"IngestionCompleteConsumer passes the attempt the result names".

## Stream length

Publishers trim with `XADD MAXLEN ~`, by length and regardless of consumption:
`files.available` and `ingestion.complete` 20 000 entries, `documents.progress` 5 000,
`documents.ready` 50 000 (`DEFAULT_MAXLEN` in `docintel_common/messaging.py`;
`messaging.streams.documents-ready-max-length` in document-service, which publishes it), every
dead-letter stream 10 000. An entry trimmed before it was consumed is gone.

| Stream | Bytes per entry (measured, with envelope) | At its bound |
|---|---|---|
| `files.available` | about 780 | 16 MB |
| `documents.ready` | about 710 | 35 MB, reached only with 50 000 documents waiting |
| `ingestion.complete` | about 390 | 8 MB |

The first and third are consumed in milliseconds per entry, so their bound is history kept, not
backlog. `documents.ready` is consumed at ingestion speed and holds no history (work queue,
above): its bound is a ceiling on the backlog. Past it the oldest entries are dropped, waiting or
in flight; document-service queues those documents again after the stale window, which uses
one of their attempts. Proved by
`test_a_stream_with_a_default_length_is_trimmed_and_one_without_is_not`,
`test_every_pipeline_stream_has_a_length_bound`,
`test_files_available_is_published_with_the_shared_length_bound`,
`test_progress_is_published_with_the_shared_length_bound`, `EventEnvelopeTest` "documents ready
is trimmed to its bound in the publish, other streams are not trimmed",
`test_a_heartbeat_for_an_entry_the_stream_no_longer_holds_drops_its_pending_record`,
`test_a_deleted_entry_still_pending_elsewhere_is_dropped_by_the_next_claim`.

## Redelivery and dead letters (document-service consumers)

Applies to `files.available` and `ingestion.complete` as consumed by document-service
([ADR-0006](../adr/0006-stream-redelivery-and-dead-letter.md)). `documents.progress` is
acknowledged whatever happens and never redelivered.

| Outcome at the consumer | What happens to the entry |
|---|---|
| processed | acknowledged |
| the same event delivered again after its effect committed | acknowledged; the effect is not repeated (`stream_inbox`) |
| `v` the consumer does not know | copied to `<stream>.dlq`, acknowledged; never retried |
| `payload` field missing, or not JSON of the contract's shape | copied to `<stream>.dlq`, acknowledged; never retried |
| any other failure (including a parsed payload with an invalid value), or the instance stopped | stays pending; delivered again after 60 s idle, at most 5 deliveries in all, then copied to `<stream>.dlq` and acknowledged |

"The same event" is the same envelope `id`, whichever entry carries it; for an entry without
`id`, the same stream entry id. An id is remembered for 7 days
(`messaging.streams.inbox-retention`) and only once its effect committed: a dead-lettered event
was never applied, so replaying it with its `id` processes it. Proved by
`StreamInboxIntegrationTest` "two entries carrying one event id are one event, two without an id
are two" and `StreamConsumerTest` "the event id is what the inbox remembers, the entry id when
the entry has none".

Dead-letter entry (`files.available.dlq`, `ingestion.complete.dlq`, `documents.ready.dlq`; flat
string fields, trimmed to about 10 000 entries; written alike by `DeadLetters` in
document-service and `RedisStreamBus.dead_letter` in Python):

| Field | Meaning |
|---|---|
| `payload` | the original `payload` field, unchanged (empty if there was none) |
| `stream`, `group` | where it was consumed |
| `originalId` | the entry's id in `stream`; the original stays in the stream, except in `documents.ready`, where it is deleted |
| `id`, `traceparent` | the entry's envelope fields, when it had them (also for an entry that could not be read) |
| `reason` | `no payload`, `malformed payload…`, `unsupported version: …`, `not processed after N deliveries`, `failed on delivery N of M: …`, `no tenant` |
| `deliveries` | deliveries counted by Redis when it was given up; `1` for an unreadable payload |
| `deadAt` | ISO-8601 UTC instant |

Nothing consumes the dead-letter streams; replay is manual (mental model, §9). A dead-letter
stream can hold the same `originalId` twice. Proved by `PendingEntryReclaimerIntegrationTest`,
`StreamInboxIntegrationTest` and the "dead-letters" tests of `StreamConsumerTest`.

Shape checks for all three topics: `tests/contract/test_contracts.py` (`TestStreamEventContracts`).
