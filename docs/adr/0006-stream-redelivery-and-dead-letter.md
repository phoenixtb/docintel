# ADR-0006 — Unacknowledged stream entries are redelivered, processed once, then dead-lettered

- Status: accepted. Covers document-service's consumers. The Python consumers already claim
  pending entries; bringing their limit and dead-letter handling in line is a separate change.
- Date: 2026-12-16

## Context

document-service consumes `files.available`, `ingestion.complete` and `documents.progress`
through Redis consumer groups. A consumer that could not process an entry did not acknowledge
it, on the assumption that it would be delivered again. Nothing did that: a group hands each
entry out once, and an unacknowledged entry stays in the group's pending list until somebody
claims it.

| Weakness | Consequence |
|---|---|
| A failed entry was never retried | a database blip during `ingestion.complete` left the document PROCESSING until the stale-document sweep re-ingested it; a failed `files.available` lost the file's registration for good |
| An entry held by an instance that stopped was never taken over | the same, for every entry in flight at a restart |
| An unreadable payload was logged and acknowledged | the evidence was gone; a producer bug showed only as a log line |
| One read took every waiting entry | harmless while nothing redelivered; with redelivery, entries queued in memory would pass the idle time and be processed twice |

## Decision

1. **Redelivery by claiming.** `PendingEntryReclaimer` reads each group's pending list every
   30 s (`messaging.streams.reclaim-interval`). An entry idle for
   `messaging.streams.redeliver-after` (60 s) is claimed with that idle time as the `XCLAIM`
   condition and handed to the stream's listener again. Redis grants the claim to one caller, so
   several replicas need no coordination.
2. **Delivery limit.** An entry already delivered `messaging.streams.max-deliveries` times (5)
   is not handed to the listener again; it is dead-lettered.
3. **Dead-letter stream per stream.** `<stream>.dlq` receives a copy (`payload`, `stream`,
   `group`, `originalId`, `reason`, `deliveries`, `deadAt`) in one `XADD` that also trims the
   stream to about `messaging.streams.dead-letter-max-length` (10 000); then the original is
   acknowledged. Counter `docintel.stream.dead_lettered{stream}`, one ERROR log line per entry.
4. **Retry or dead-letter is decided by error type.** A payload that cannot be parsed (no
   `payload` field, not JSON of the contract's shape) is dead-lettered on first delivery:
   retrying cannot change it. Every exception after parsing is left unacknowledged and retried
   up to the limit. That includes a parsed payload with an invalid value (a `documentId` that is
   not a UUID): it is not told apart from a transient failure and reaches the dead-letter stream
   after five deliveries instead of one.
5. **Inbox.** `StreamInbox.once` inserts the entry's stream and id into `stream_inbox` in the
   transaction of the entry's effect. A repeat finds the row, skips the effect and is
   acknowledged. A concurrent repeat waits on the primary key for the first transaction. Rows
   are purged after `messaging.streams.inbox-retention` (7 days).
6. **Bounded reads.** The listener container reads `messaging.streams.read-batch-size` (10)
   entries at a time. Redis counts an entry's idle time from the read.
7. **`documents.progress` is not redelivered.** Progress is superseded by the next event, and
   a late one would show a finished document as processing again. Its consumer acknowledges
   whatever happens; an entry left pending by an instance that stopped is acknowledged by the
   reclaimer without being handed to the listener (`StreamBinding.redeliver = false`).

## Why not

| Alternative | Rejected because |
|---|---|
| `XAUTOCLAIM` | Spring Data Redis 3.4 has no API for it; `XPENDING` + `XCLAIM` with a min-idle condition gives the same guarantee and also exposes the delivery count needed for the limit |
| Retry inside the listener (sleep and loop) | blocks the single polling thread of the stream, and does nothing for entries whose instance stopped |
| Rely on the service's own checks instead of an inbox | `registerFromPath` restarts a FAILED or deleted document by design (that is what a new upload means), so a repeated entry would undo a failure or a deletion that happened since its first delivery |
| No limit | one poison entry is retried every minute for ever and hides in the log |
| Create groups at offset `0` so nothing published before the first start is missed | the streams are not trimmed yet; a group re-created on an existing stream would process its whole history. Groups stay at `$` until the streams are bounded |

## Consequences

- `redeliver-after` must exceed the time a listener needs for one read batch (ten entries, one
  short database transaction each), or entries are claimed while still waiting their turn. The
  inbox then keeps the effect single, but the work is done twice.
- The inbox recognises the same entry, not the same fact published twice. `ingestion.complete`
  carries no attempt number: a completion of an earlier attempt that arrives as its own entry
  after the document was queued again still completes it. Open.
- A dead-lettered entry needs an operator: inspect, fix the cause, publish the payload again
  (runbook in the mental model, §9). There is no automatic replay. The dead-letter stream can
  hold an entry twice, when the acknowledgement after the copy failed.
- A pass looks at the 100 oldest pending entries of a stream (`reclaim-batch-size`); `XPENDING`
  cannot be filtered by idle time through this client. A hundred entries that keep failing delay
  newer ones until they are dead-lettered, about five minutes.
- Redelivery runs on the scheduler pool, one stream after the other.
