# ADR-0005 — Events leave document-service through an outbox table and a polling relay

- Status: accepted
- Date: 2026-12-16

## Context

document-service tells ingestion-service to ingest a document by adding `documents.ready` to a
Redis stream. It did so directly, after the transaction that changed the document's status had
committed, and for uploads from a background coroutine started by the controller.

| Weakness | Consequence |
|---|---|
| Status change and publish were two steps | a stop, or a Redis outage, between them left a document registered and never ingested until the stale-document sweep ten minutes later |
| A failed publish marked the document FAILED | a short Redis outage failed every upload made during it |
| The upload held a database transaction, and the document's row lock, across the object-store PUT | a slow store pinned a connection and blocked every other writer of that row for minutes |

The object-store PUT cannot be part of the database transaction either way; the event can.

## Decision

1. **Outbox table.** `document_outbox` in document-service's schema. The row is inserted in the
   transaction that moves the document to PROCESSING (`DocumentOutbox.documentReady`,
   `Propagation.MANDATORY` on the insert). Application code never publishes to a stream.
2. **Polling relay with a wake-up.** `OutboxRelay` claims due rows with
   `FOR UPDATE SKIP LOCKED` and a lease, commits, publishes with no transaction open, and deletes
   the row under the lease. It polls every 2 s and is also run right after each commit that
   queued an event (`@TransactionalEventListener(AFTER_COMMIT)`), so the usual latency is
   milliseconds and the poll only covers restarts, failures and lost wake-ups.
3. **At least once.** A relay that stops between publishing and deleting publishes again after
   its lease. Consumers tolerate the repeat: ingestion overwrites the document's chunks and
   vectors (deterministic ids), and a second `ingestion.complete` is refused by the document
   lifecycle.
4. **No dead letter.** A failed publish is retried with back-off (2^attempts s, at most 60) for
   as long as it takes. The row is the only thing that gets the document ingested; the bound on a
   document that cannot be ingested is the sweeper's attempt cap. An operator sees a stuck relay
   in `docintel.outbox.pending` and `docintel.outbox.oldest.age.seconds`, which are read on every
   poll, also while the relay is paused.
5. **One waiting event per document.** Queueing again replaces the waiting row; a deletion or a
   completion drops it. An outage therefore does not end in several ingestions of one document.
   This covers rows that wait; a row a relay has already claimed is still published once.
6. **A pass ends at its first failed publish.** The failed row is counted, the rest of the batch
   is given back unattempted, and the relay pauses (2 s doubling to 30 s). During an outage the
   relay costs one command timeout per pause on one thread; trying every row would outlast the
   lease and occupy the scheduler's threads. One pass runs per instance at a time; commits
   queue at most one wake-up, on the relay's own thread.
7. **Waiting for Redis is not an ingestion attempt.** The stale-document sweep skips a document
   whose event is still in the outbox, so a long outage neither uses up its attempts nor fails
   it.
8. **Rows are deleted when published.** The table holds what is pending, not a history; the
   stream and the document row are the record.
9. **Upload order.** Object PUT first, outside any transaction; then one transaction that locks
   the row, registers the document and queues it. A failed transaction leaves an object at a
   content-addressed key, which the same upload overwrites and a deletion removes.

## Alternatives

| Option | Why not |
|---|---|
| Change data capture (Debezium) on the outbox table | a Kafka Connect runtime and a replication slot to operate, for one topic and tens of events per second at most |
| `LISTEN/NOTIFY` instead of polling | notifications are lost while no listener is connected, so a poll is needed anyway; needs a dedicated connection outside the pool |
| Publish in the transaction (XADD before commit) | the event can exist for a change that rolls back, and the transaction is held across a remote call |
| Keep direct publish and rely on the sweeper | the 10-minute repair window, and FAILED uploads during a Redis outage, stay |
| Redis transaction / Lua to make publish idempotent | does not remove the gap between the database commit and the publish |
| A shared outbox library module | one producer today; extracted when a second Kotlin service needs it (CLAUDE.md §5: one module per concern, not before the concern is shared) |

## Consequences

- An upload answers with the document already PROCESSING; PENDING is now a state inside the
  registering transaction and of documents written before this change.
- Redis being down no longer fails uploads; they are ingested when it returns.
- Every Redis command of document-service has a timeout (5 s); a pass that meets a dead Redis
  ends after one of them, well inside the relay's 1-minute lease.
- data-loader still publishes `files.available` directly; it has no database. Out of scope.
- The table needs no cleanup job. A row older than a few minutes is an alert condition.
