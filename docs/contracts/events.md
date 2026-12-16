# Contract — Redis Streams events (document pipeline)

Payloads are JSON in the `payload` field of each stream entry, with camelCase keys. Topic names
live in `docintel_common.messaging` (Python) and `StreamTopics` (Kotlin). This page covers the
three topics that carry document and object-store references. `documents.progress` and
`analytics.query` are not catalogued yet.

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
| `metadata` | object of strings | no (`{}`) | free-form |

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

Delivery: at least once. The event is stored with the status change and published by a relay
([ADR-0005](../adr/0005-document-outbox-polling-relay.md)); the same event can arrive twice, and
a stale document is announced again with a new entry. The consumer must reach the same result
for a repeat: ingestion overwrites the document's chunks and vectors, whose ids derive from the
document id and chunk index. An event may arrive for a document deleted meanwhile; its
`ingestion.complete` is then ignored. Proved by `OutboxIntegrationTest` (producer side).

Missing object (`NoSuchKey`/`NoSuchBucket`) is terminal: ingestion publishes `ingestion.complete`
with `FAILED` and acks. Any other object-store error publishes `FAILED` without acking, so the
entry is redelivered up to the retry limit. Proved by:
- `test_missing_source_object_fails_document_and_acks_without_retry`;
- `test_object_store_outage_fails_document_but_leaves_message_for_redelivery`.

## `ingestion.complete` — ingestion-service → document-service

| Field | Type | Required | Meaning |
|---|---|---|---|
| `documentId` | UUID string | yes | document row id |
| `tenantId` | string | yes | owning tenant |
| `chunkCount` | integer | yes | chunks indexed |
| `domain` | string | yes | classified domain |
| `status` | `COMPLETED` \| `FAILED` | yes | outcome |
| `errorMessage` | string | no | failure reason |

## Redelivery and dead letters (document-service consumers)

Applies to `files.available` and `ingestion.complete` as consumed by document-service
([ADR-0006](../adr/0006-stream-redelivery-and-dead-letter.md)). `documents.progress` is
acknowledged whatever happens and never redelivered.

| Outcome at the consumer | What happens to the entry |
|---|---|
| processed | acknowledged |
| the same entry delivered again after its effect committed | acknowledged; the effect is not repeated (`stream_inbox`) |
| `payload` field missing, or not JSON of the contract's shape | copied to `<stream>.dlq`, acknowledged; never retried |
| any other failure (including a parsed payload with an invalid value), or the instance stopped | stays pending; delivered again after 60 s idle, at most 5 deliveries in all, then copied to `<stream>.dlq` and acknowledged |

"The same entry" is the same stream entry id. The same payload published twice is two entries
and is processed twice; producers that may publish twice rely on the consumer's own rules
([document lifecycle](document-lifecycle.md)).

Dead-letter entry (`files.available.dlq`, `ingestion.complete.dlq`; flat string fields, trimmed
to about 10 000 entries):

| Field | Meaning |
|---|---|
| `payload` | the original `payload` field, unchanged (empty if there was none) |
| `stream`, `group` | where it was consumed |
| `originalId` | the entry's id in `stream`; the original is not deleted |
| `reason` | `no payload`, `malformed payload: …`, or `not processed after N deliveries` |
| `deliveries` | deliveries counted by Redis when it was given up; `1` for an unreadable payload |
| `deadAt` | ISO-8601 UTC instant |

Nothing consumes the dead-letter streams; replay is manual (mental model, §9). A dead-letter
stream can hold the same `originalId` twice. Proved by `PendingEntryReclaimerIntegrationTest`,
`StreamInboxIntegrationTest` and the "dead-letters" tests of `StreamConsumerTest`.

Shape checks for all three topics: `tests/contract/test_contracts.py` (`TestStreamEventContracts`).
