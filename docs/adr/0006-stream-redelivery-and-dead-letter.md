# ADR-0006 — Unacknowledged stream entries are redelivered, processed once, then dead-lettered

- Status: accepted. Decisions 1–7 are document-service's consumers; 8–11 the Python consumers
  (`docintel_common.messaging`, ingestion-service, analytics-service).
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

8. **Python: same dead-letter stream and fields.** `RedisStreamBus.dead_letter` writes
   `<topic>.dlq` as `DeadLetters` does. Payloads that are not a JSON object go there from
   `read`/`claim_idle`. Lookups that used to hide a Redis error (`delivery_count` answering 1,
   `claim_idle` answering "nothing") raise: a hidden error lifted the retry limit.
9. **ingestion-service takes what it can work on.** One `XREADGROUP COUNT <free slots>` at a
   time, and a heartbeat every 20 s for the entries in flight. An entry without a heartbeat
   for 120 s is claimed (`XAUTOCLAIM`, cursor kept) by whichever instance looks next. Before,
   entries were read ahead and queued behind a semaphore, went idle while waiting, and were
   claimed and ingested a second time.
   - **The heartbeat is conditional on ownership** (a Lua script: `XPENDING` says this
     consumer holds the entry, then `XCLAIM … JUSTID`). An instance that lost an entry, to
     another instance after a Redis outage or a hung connection, stops refreshing it and does
     not report its result; the new holder does. An unconditional claim would hand the entry
     back and forth while both ingest.
   - An instance refreshes its own entries before it looks for abandoned ones, so after an
     outage it does not claim its own work.
   - A document running longer than `STREAM_DOCUMENT_DEADLINE_S` (2 h) loses its heartbeat:
     a hung parser must not hold an entry for ever. The thread cannot be stopped and keeps
     its slot.
10. **A document is reported FAILED once.** Three deliveries; a failure on the first two is
    neither acknowledged nor reported as failed, the third reports `FAILED` and dead-letters
    the entry. A missing source object is terminal on the first. Before, every failed attempt
    reported `FAILED` and a later success turned it into `COMPLETED`. A retry is announced as
    `documents.progress` ("Retrying (attempt 2 of 3)"), which restarts the document's stale
    window in document-service; otherwise the sweeper would queue a second entry for a
    document whose retries outlast that window.
11. **Consumer names carry the host**, and consumers of earlier instances that hold nothing are
    removed at start. **Streams are trimmed by the publisher** (`MAXLEN ~`): `files.available`,
    `ingestion.complete` 20 000, `documents.progress` 5 000.

## Why not

| Alternative | Rejected because |
|---|---|
| `XAUTOCLAIM` | Spring Data Redis 3.4 has no API for it; `XPENDING` + `XCLAIM` with a min-idle condition gives the same guarantee and also exposes the delivery count needed for the limit |
| Retry inside the listener (sleep and loop) | blocks the single polling thread of the stream, and does nothing for entries whose instance stopped |
| Rely on the service's own checks instead of an inbox | `registerFromPath` restarts a FAILED or deleted document by design (that is what a new upload means), so a repeated entry would undo a failure or a deletion that happened since its first delivery |
| No limit | one poison entry is retried every minute for ever and hides in the log |
| Per-tenant fairness in the ingestion worker | the previous "round-robin" dispatched every queue at once and did nothing. A real one needs a look-ahead buffer (entries held and idle) or a stream per tenant; entries are taken in stream order until that is designed |
| An inbox for ingestion-service | ingestion overwrites its own chunks and vectors (ids derive from document id and chunk index); a repeat costs work, not correctness |
| Trim by consumption (`XTRIM MINID` at the group's position) | exact, but a second moving part per stream; a length far above the consumer's backlog is enough for streams consumed in milliseconds. Not for `documents.ready`, which stays untrimmed until sized |
| Create groups at offset `0` so nothing published before the first start is missed | a group re-created on an existing stream would process everything the stream still holds: up to 20 000 old entries where it is trimmed, all of `documents.ready`. Groups stay at `$` |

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
- Two instances can still ingest one document at the same time for a while: the one that lost
  the entry finishes its thread. Only the holder reports. Both are deliveries of one run:
  chunk and vector ids derive from the document id, the run and the chunk index, so both
  write the same rows and points, and neither removes what the other wrote (amended; see
  `docs/contracts/vector-store.md`, Runs, also for where extraction is not repeatable).
- A retry starts 100–150 s after the failure (idle time runs from the last heartbeat; claims
  are looked for every 30 s), later when every slot is busy: claims are only made with a free
  slot.
- A length bound drops the oldest entries whether or not they were consumed. With
  document-service down while more than 20 000 entries arrive: lost `ingestion.complete`
  entries are made up for by the stale-document sweep; lost `files.available` entries are not:
  the files are in the object store and never registered, and the load has to be run again.
- A failed acknowledgement after a reported success is retried three times; if all fail the
  entry is delivered again and the document ingested a second time, with the same result.
- A worker whose slots are all held by hung threads reads nothing. It logs an error per entry
  at the deadline; there is no readiness signal for it yet.
