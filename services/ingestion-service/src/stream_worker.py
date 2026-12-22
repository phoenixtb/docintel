"""
Redis Streams consumer worker for the ingestion-service.

Listens on [documents.ready] and runs the full Haystack ingestion pipeline for
each event. On completion (or failure) publishes an [ingestion.complete] event so
document-service can update the document record without needing a direct DB
connection from ingestion-service.

Consumer group: ingestion-service
Stream:         documents.ready  (published by document-service FilesAvailableConsumer
                                  or DocumentService.processDocument after Phase 1)
Publishes to:   ingestion.complete (consumed by document-service IngestionCompleteConsumer)

Concurrency model:
  - At most DOCLING_MAX_WORKERS documents at a time, each in a thread of the pool.
  - Backpressure: the worker reads only as many entries as it has free slots. An entry's idle
    time in Redis starts at the read, so an entry read and left waiting would look abandoned
    and be claimed a second time.
  - Heartbeat: entries in flight are refreshed every STREAM_HEARTBEAT_S, so a long ingestion
    is never taken for a dead worker.
  - Retry: a failed entry is not acknowledged; it is claimed again after STREAM_CLAIM_IDLE_S,
    by this or another instance. The document is reported FAILED only when the last allowed
    delivery fails; the entry then goes to documents.ready.dlq.
  - Entries are taken in stream order. There is no per-tenant fairness.
  - documents.ready is a work queue: an acknowledged entry is deleted from the stream.
  - What is published because of an entry carries that entry's trace and, in
    ingestion.complete, its attemptId; document-service applies a result only to the run
    it is waiting for.
  - A run owns its writes. An entry names its run (attemptId); chunk ids and vector points
    are that run's. A run the document no longer waits for (reprocessed, uploaded again,
    being deleted) is not started, or stops at its next chunk write: its points are removed,
    the entry acknowledged, nothing reported. A run that finishes removes the points earlier
    runs left.
"""

import asyncio
import logging
import random
import shutil
import time
import uuid
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from docintel_common.messaging import (
    RedisStreamBus,
    TOPIC_DOCUMENTS_PROGRESS,
    TOPIC_DOCUMENTS_READY,
    TOPIC_INGESTION_COMPLETE,
    consumer_name,
    envelope_of,
)
from docintel_common.object_store import ObjectNotFoundError
from docintel_common.telemetry import handling_event, thread_pool
from docintel_common.vector_store import VectorSchemaMismatchError
from docintel_common.security import Classification, DocumentACL

from .adapters import ObjectStoreAdapter, default_object_store
from .archive_guard import UnsafeDocumentError, refuse_unsafe_archive
from .config import Settings
from .document_client import ChunkPayload, DocumentServiceClient, SupersededRunError
from .pipeline import run_ingestion
from .stores import delete_points, delete_run_points, points_not_of_run

logger = logging.getLogger(__name__)

_CONSUMER_GROUP = "ingestion-service"
_READ_BLOCK_MS = 2000
_FORGET_CONSUMERS_IDLE_MS = 24 * 3600 * 1000
# Namespace of result ids: one id per (documents.ready entry, outcome), whoever publishes it.
_RESULT_NAMESPACE = uuid.UUID("6f1d1c7e-2a5b-4f0e-9c0a-6c2f4d8b9e10")


async def run_stream_worker(settings: Settings) -> None:
    """
    Consume documents.ready until cancelled. Launched as an asyncio Task during lifespan and
    cancelled on shutdown; in-flight documents are waited for as long as the container's stop
    grace period allows, and one cut short is taken over after STREAM_CLAIM_IDLE_S.
    """
    bus = RedisStreamBus(
        host=settings.redis_host,
        port=settings.redis_port,
        password=settings.redis_password,
    )
    consumer = consumer_name(_CONSUMER_GROUP)
    await bus.ensure_group(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP)
    try:
        removed = await bus.forget_idle_consumers(
            TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, keep=consumer, idle_ms=_FORGET_CONSUMERS_IDLE_MS
        )
        if removed:
            logger.info("Forgot %d consumer(s) of earlier instances: %s", len(removed), removed)
    except Exception as e:
        logger.warning("Could not tidy up old consumers: %s", e)

    # Parsing, embedding and indexing run here; the pool carries the entry's trace into its threads.
    process_pool = thread_pool(max_workers=settings.docling_max_workers)
    worker = StreamWorker(bus, settings, process_pool, consumer)
    logger.info(
        "Stream worker started — consuming '%s' as '%s' in group '%s' (max_workers=%d)",
        TOPIC_DOCUMENTS_READY, consumer, _CONSUMER_GROUP, settings.docling_max_workers,
    )
    try:
        await worker.run()
    finally:
        process_pool.shutdown(wait=False, cancel_futures=True)
        await bus.close()


class StreamWorker:
    """The consume loop: how many entries are taken, when, and who keeps them alive."""

    def __init__(
        self,
        bus: RedisStreamBus,
        settings: Settings,
        process_pool: ThreadPoolExecutor,
        consumer: str,
        monotonic=time.monotonic,
    ) -> None:
        self._bus = bus
        self._settings = settings
        self._pool = process_pool
        self._consumer = consumer
        self._monotonic = monotonic
        self._slots = settings.docling_max_workers
        self._in_flight: dict[str, asyncio.Task] = {}
        self._started_at: dict[str, float] = {}
        # In flight, but no longer this instance's: claimed elsewhere, or past the deadline.
        self._lost: set[str] = set()
        self._next_claim_at = 0.0

    @property
    def in_flight(self) -> set[str]:
        return set(self._in_flight)

    async def run(self) -> None:
        heartbeat = asyncio.create_task(self._heartbeat_loop())
        try:
            while True:
                await self.fill_free_slots()
        except asyncio.CancelledError:
            logger.info("Stream worker shutting down — waiting for %d in-flight document(s)", len(self._in_flight))
            if self._in_flight:
                await asyncio.gather(*self._in_flight.values(), return_exceptions=True)
            raise
        finally:
            heartbeat.cancel()
            await asyncio.gather(heartbeat, return_exceptions=True)

    async def fill_free_slots(self) -> None:
        """
        One turn of the loop: with no slot free, wait for a document to finish; otherwise take
        at most as many entries as there are free slots and start them.
        """
        free = self._slots - len(self._in_flight)
        if free <= 0:
            await asyncio.wait(list(self._in_flight.values()), return_when=asyncio.FIRST_COMPLETED)
            return
        try:
            messages = await self._take(free)
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.warning("Could not read %s: %s — retrying", TOPIC_DOCUMENTS_READY, e)
            await _pause(2)
            return
        for msg_id, payload in messages:
            if msg_id in self._in_flight:
                # Claimed back while a thread here still works on it (it ran past the deadline,
                # or heartbeats failed for a while). Not started a second time; given up once
                # its deliveries are used, or it would be claimed and skipped for ever.
                await self._give_up_if_exhausted(msg_id, payload)
                continue
            self._lost.discard(msg_id)
            self._started_at[msg_id] = self._monotonic()
            self._in_flight[msg_id] = asyncio.create_task(self._run_one(msg_id, payload))

    async def _give_up_if_exhausted(self, msg_id: str, payload: dict) -> None:
        try:
            deliveries = await self._bus.delivery_count(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id)
            if deliveries <= self._settings.stream_max_deliveries:
                return
            self._lost.add(msg_id)   # whatever the thread still returns is not reported
            reason = f"not processed after {self._settings.stream_max_deliveries} deliveries"
            tenant_id = _message_tenant(payload)
            if tenant_id:
                await _publish_complete(
                    self._bus, payload.get("documentId") or payload.get("document_id", ""),
                    tenant_id, 0, "general", "FAILED", f"Ingestion {reason}.", cause=(msg_id, payload),
                )
            await self._bus.dead_letter(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id, payload, reason, deliveries)
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.warning("Could not settle entry %s: %s", msg_id, e)

    async def _take(self, free: int) -> list[tuple[str, dict]]:
        """Entries to retry first (when it is time to look), else new ones."""
        now = self._monotonic()
        if now >= self._next_claim_at:
            self._next_claim_at = now + self._settings.stream_claim_every_s
            # First refresh what is in flight here: after a Redis outage these entries look
            # abandoned, and the claim below would take this instance's own work.
            await self.beat()
            claimed = await self._bus.claim_idle(
                TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, self._consumer,
                min_idle_ms=int(self._settings.stream_claim_idle_s * 1000),
                batch_size=free,
            )
            if claimed:
                logger.info("Taking over %d unacknowledged entr(ies): %s", len(claimed), [m for m, _ in claimed])
                return claimed
        return await self._bus.read(
            TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, self._consumer, count=free, block_ms=_READ_BLOCK_MS,
        )

    async def _run_one(self, msg_id: str, payload: dict) -> None:
        try:
            # One span per entry, child of the span that queued it: the calls made for the
            # document and the events published about it belong to the upload's trace.
            with handling_event(TOPIC_DOCUMENTS_READY, envelope_of(payload).traceparent, message_id=msg_id):
                await _handle_message(
                    self._bus, msg_id, payload, self._settings, self._pool,
                    owned=lambda: msg_id not in self._lost,
                )
        except asyncio.CancelledError:
            raise
        except Exception:
            # Redis failed around the processing (delivery count, publish, ack). The entry
            # stays pending and is retried.
            logger.exception("documents.ready entry %s left pending", msg_id)
        finally:
            self._in_flight.pop(msg_id, None)
            self._started_at.pop(msg_id, None)
            self._lost.discard(msg_id)

    async def beat(self) -> None:
        """
        Tell Redis which entries are being worked on here. Two kinds are left out and lose
        their claim to the outcome: one that has run longer than STREAM_DOCUMENT_DEADLINE_S
        (a hung parser would otherwise hold its entry for ever), and one Redis says another
        instance has taken.
        """
        now = self._monotonic()
        for msg_id, started in self._started_at.items():
            if msg_id not in self._lost and now - started > self._settings.stream_document_deadline_s:
                self._lost.add(msg_id)
                logger.error(
                    "Entry %s has run for more than %.0f s; its heartbeat stops and whatever it returns is "
                    "discarded. The thread still occupies a slot; the entry is failed once its deliveries are used.",
                    msg_id, self._settings.stream_document_deadline_s,
                )
        mine = [msg_id for msg_id in self._in_flight if msg_id not in self._lost]
        owned = set(await self._bus.heartbeat(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, self._consumer, mine))
        for msg_id in mine:
            # Still in flight: one that finished during the call above was acknowledged here,
            # and marking it would outlive the task and discard a later delivery's result.
            if msg_id not in owned and msg_id in self._in_flight:
                self._lost.add(msg_id)
                logger.warning("Entry %s was taken over by another instance; its result here will be discarded", msg_id)

    async def _heartbeat_loop(self) -> None:
        while True:
            await asyncio.sleep(self._settings.stream_heartbeat_s)
            try:
                await self.beat()
            except asyncio.CancelledError:
                raise
            except Exception as e:
                logger.warning("Heartbeat for %d entr(ies) failed: %s", len(self._in_flight), e)


async def _handle_message(
    bus: RedisStreamBus,
    msg_id: str,
    payload: dict,
    settings: Settings,
    process_pool: ThreadPoolExecutor,
    owned: Callable[[], bool] = lambda: True,
) -> None:
    """
    Process one documents.ready event end-to-end in a thread pool worker. [owned] says whether
    this instance still holds the entry when the work is done.
    """
    document_id = payload.get("documentId") or payload.get("document_id", "")
    tenant_id   = _message_tenant(payload)
    max_deliveries = settings.stream_max_deliveries

    # Raises if Redis cannot answer: taking that for a first delivery would lift the limit.
    deliveries = await bus.delivery_count(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id)
    if deliveries == 0:
        logger.debug("documents.ready entry %s is no longer pending; skipped", msg_id)
        return

    if not tenant_id:
        # Poison message: there is no tenant to ingest under, to fail the document for
        # (ingestion.complete is applied under its tenant), or to retry with. Never
        # processed under a substitute tenant; kept for inspection, not redelivered.
        await bus.dead_letter(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id, payload, "no tenant", deliveries)
        return
    attempt_id = payload.get("attemptId")
    if not attempt_id:
        # Without a run there is nothing to write as: chunk writes are accepted per run. The
        # document stays as it is and the stale-document sweep queues it again, with one.
        await bus.dead_letter(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id, payload, "no attemptId", deliveries)
        return
    bucket      = payload.get("bucket", f"docintel-{tenant_id}")
    object_path = payload.get("objectPath") or payload.get("object_path", "")
    filename    = payload.get("filename", "document")
    domain_hint = payload.get("domainHint") or payload.get("domain_hint", "auto")
    metadata    = payload.get("metadata", {})

    trace_id = envelope_of(payload).trace_id
    logger.info(
        "Processing documents.ready: document_id=%s tenant=%s file=%s msg_id=%s trace=%s",
        document_id, tenant_id, filename, msg_id, trace_id or "-",
        extra={"traceId": trace_id} if trace_id else None,
    )

    if deliveries > max_deliveries:
        # Every allowed delivery ended without an outcome, not even a caught failure: the
        # worker was stopped or killed each time. Not tried again.
        reason = f"not processed after {max_deliveries} deliveries"
        # One of those deliveries may have been refused as superseded and stopped before its
        # points were removed; nothing would remove them after this entry is gone.
        await _remove_points_if_superseded(document_id, tenant_id, attempt_id)
        await _publish_complete(
            bus, document_id, tenant_id, 0, "general", "FAILED", f"Ingestion {reason}.", cause=(msg_id, payload),
        )
        await bus.dead_letter(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id, payload, reason, deliveries)
        return

    try:
        acl = message_acl(payload)
    except UnreadableAclError as e:
        # A redelivery reads the same event. The document is failed, not ingested under a
        # default: that would make it readable by the whole tenant.
        logger.error("documents.ready with an unreadable acl (terminal): document_id=%s: %s", document_id, e)
        await _publish_complete(
            bus, document_id, tenant_id, 0, "general", "FAILED",
            "The document's access list could not be read, so it was not ingested.", cause=(msg_id, payload),
        )
        await bus.dead_letter(
            TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id, payload, f"unreadable acl: {e}", deliveries
        )
        return

    adapter    = ObjectStoreAdapter(default_object_store())
    tmp_paths: list[Path] = []
    failure: Exception | None = None
    missing = False
    refused: VectorSchemaMismatchError | None = None
    unsafe: UnsafeDocumentError | None = None
    superseded = False
    result: dict = {}
    doc_client = DocumentServiceClient()
    loop = asyncio.get_running_loop()

    try:
        # Asked before the work: a reprocess leaves the earlier run's entry in the stream.
        if not await loop.run_in_executor(None, doc_client.run_is_current, document_id, tenant_id, attempt_id):
            raise SupersededRunError(document_id, attempt_id)

        tmp_paths = await adapter.fetch({
            "bucket":      bucket,
            "object_path": object_path,
            "filename":    filename,
        })
        # Before any reader opens it: what a zip would unpack to (archive_guard).
        await loop.run_in_executor(None, lambda: refuse_unsafe_archive(
            tmp_paths[0],
            max_unpacked_bytes=settings.archive_max_unpacked_mb * 1024 * 1024,
            max_members=settings.archive_max_members,
        ))

        result = await loop.run_in_executor(
            process_pool,
            _ingestion_worker,
            tmp_paths,
            document_id,
            tenant_id,
            filename,
            domain_hint,
            metadata,
            attempt_id,
            acl,
        )

        # Text path: the rows are written here, replacing the document's. Sharded PDF path:
        # written shard by shard already (result["chunks"] is None).
        raw_chunks = result.get("chunks")
        if raw_chunks is not None:
            chunk_payloads = [
                ChunkPayload(
                    chunk_id    = c["chunk_id"],
                    chunk_index = c["chunk_index"],
                    content     = c["content"],
                    start_char  = c["start_char"],
                    end_char    = c["end_char"],
                    token_count = c["token_count"],
                    metadata    = c["metadata"],
                )
                for c in raw_chunks
            ]
            await loop.run_in_executor(
                None, doc_client.persist_chunks, document_id, tenant_id, attempt_id, chunk_payloads
            )

        await _remove_points_of_earlier_runs(loop, doc_client, document_id, tenant_id, attempt_id)

    except SupersededRunError:
        superseded = True
    except ObjectNotFoundError:
        missing = True
    except VectorSchemaMismatchError as e:
        refused = e
    except UnsafeDocumentError as e:
        unsafe = e
    except Exception as e:
        failure = e
    finally:
        for p in tmp_paths:
            try:
                shutil.rmtree(p.parent, ignore_errors=True)
            except Exception:
                pass

    if superseded:
        # Not a failure and not a result: the document belongs to a newer run, or to nobody.
        # What this run wrote goes, whoever holds the entry by now: only this run wrote points
        # with its id. If that fails the entry stays pending and the next delivery, refused at
        # its first question, tries again.
        logger.info(
            "Ingestion run %s of document %s is no longer the one the document waits for; "
            "its points are removed and nothing is reported (entry %s)", attempt_id, document_id, msg_id,
        )
        await loop.run_in_executor(None, delete_run_points, tenant_id, document_id, attempt_id)

    # The outcome is reported outside the block above: a Redis error while reporting is not an
    # ingestion failure and must not turn a finished document into a retry-then-FAILED.
    if not owned():
        # Another instance claimed the entry (this one stopped answering Redis, or ran past
        # the deadline). It reports the outcome; two reports could contradict each other.
        logger.warning(
            "Result for document %s discarded: entry %s is no longer held by this instance (%s)",
            document_id, msg_id,
            "superseded" if superseded else "failed" if failure or missing or refused or unsafe else "succeeded",
        )
        return

    if superseded:
        await _with_retries(lambda: bus.ack(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id))
        return

    if missing:
        # Missing bucket or key: a redelivery would see the same answer. Terminal at once.
        logger.warning(
            "Source object missing (terminal): document_id=%s bucket=%s path=%s",
            document_id, bucket, object_path,
        )
        await _with_retries(lambda: _publish_complete(
            bus, document_id, tenant_id, 0, "general", "FAILED",
            f"Source file missing from object store: {object_path}", cause=(msg_id, payload),
        ))
        await _with_retries(lambda: bus.ack(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id))
        return

    if refused is not None:
        # The tenant's collection has another schema than readers and writers agree on. A
        # redelivery would find it unchanged, and so will every other document of the tenant
        # until an operator re-creates it (runbook: vector schema). Terminal at once.
        logger.error(
            "Vector collection refused (terminal): document_id=%s tenant=%s: %s",
            document_id, tenant_id, refused,
        )
        await _with_retries(lambda: _publish_complete(
            bus, document_id, tenant_id, 0, "general", "FAILED",
            f"Vector collection schema mismatch: {'; '.join(refused.problems)}", cause=(msg_id, payload),
        ))
        await _with_retries(lambda: bus.ack(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id))
        return

    if unsafe is not None:
        # The same bytes would be refused on every delivery. Terminal at once; the reason is
        # the uploader's to read, and holds no content of the file.
        logger.warning("Document refused before reading (terminal): document_id=%s: %s", document_id, unsafe)
        await _with_retries(lambda: _publish_complete(
            bus, document_id, tenant_id, 0, "general", "FAILED", str(unsafe), cause=(msg_id, payload),
        ))
        await _with_retries(lambda: bus.ack(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id))
        return

    if failure is None:
        # Both calls a few times: losing either means the whole document is ingested again,
        # and on the last delivery a finished document would end FAILED. A second COMPLETED
        # changes nothing at document-service.
        await _with_retries(lambda: _publish_complete(
            bus, document_id, tenant_id,
            result["chunk_count"], result["domain"], "COMPLETED", cause=(msg_id, payload),
        ))
        logger.info(
            "Ingestion complete (stream): document_id=%s chunks=%d domain=%s",
            document_id, result["chunk_count"], result["domain"],
        )
        await _with_retries(lambda: bus.ack(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id))
        return

    if deliveries < max_deliveries:
        # Not acknowledged and not reported as failed: the entry is claimed again after
        # STREAM_CLAIM_IDLE_S and the document stays PROCESSING. Reporting FAILED here would
        # show a failure that the retry may turn into COMPLETED.
        logger.warning(
            "Ingestion of document %s failed on delivery %d of %d, will be retried: %s",
            document_id, deliveries, max_deliveries, failure, exc_info=failure,
        )
        await _publish_retrying(
            bus, document_id, tenant_id, filename, deliveries + 1, max_deliveries,
            traceparent=envelope_of(payload).traceparent,
        )
        return

    logger.error(
        "Ingestion of document %s failed on its last delivery (%d)", document_id, deliveries, exc_info=failure
    )
    # The document may have been reprocessed while this delivery was at work and failed for
    # another reason: no later delivery will ask, so the question is put here.
    await _remove_points_if_superseded(document_id, tenant_id, attempt_id)
    await _publish_complete(
        bus, document_id, tenant_id, 0, "general", "FAILED", str(failure), cause=(msg_id, payload),
    )
    await _with_retries(lambda: bus.dead_letter(
        TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, msg_id, payload,
        f"failed on delivery {deliveries} of {max_deliveries}: {str(failure)[:300]}", deliveries,
    ))


async def _remove_points_if_superseded(document_id: str, tenant_id: str, attempt_id: str) -> None:
    """
    For an entry that is given up: if the document no longer waits for its run, remove the
    run's points. Best effort; the entry is dead-lettered either way.
    """
    loop = asyncio.get_running_loop()
    try:
        client = DocumentServiceClient()
        if not await loop.run_in_executor(None, client.run_is_current, document_id, tenant_id, attempt_id):
            await loop.run_in_executor(None, delete_run_points, tenant_id, document_id, attempt_id)
            logger.info("Removed the points of superseded run %s of document %s", attempt_id, document_id)
    except Exception as e:
        logger.warning(
            "Could not check or remove the points of run %s of document %s (%s); if the run "
            "was superseded they stay until the document is ingested again", attempt_id, document_id, e,
        )


async def _remove_points_of_earlier_runs(
    loop: asyncio.AbstractEventLoop,
    doc_client: DocumentServiceClient,
    document_id: str,
    tenant_id: str,
    attempt_id: str,
) -> None:
    """
    After a finished run: remove the document's points that are not this run's (an earlier
    run with another domain or chunking, a run from before runs were recorded).

    The order is the safeguard. The points are listed first, then document-service is asked
    whether this run is still the document's, then the listed ids are deleted. Every listed
    point existed before an instant at which this run was the current one, so none belongs to
    a newer run: a newer run would have made the answer no. Deleting by "not this run" after
    the answer could remove a newer run's points written in between.

    Raises SupersededRunError when the answer is no. Any other failure is logged and leaves
    duplicates behind, not a failed document: the run's own chunks and points are complete.
    """
    try:
        stale = await loop.run_in_executor(None, points_not_of_run, tenant_id, document_id, attempt_id)
        if not await loop.run_in_executor(None, doc_client.run_is_current, document_id, tenant_id, attempt_id):
            raise SupersededRunError(document_id, attempt_id)
        if stale:
            await loop.run_in_executor(None, delete_points, tenant_id, stale)
            logger.info("Removed %d point(s) of earlier runs of document %s", len(stale), document_id)
    except SupersededRunError:
        raise
    except Exception as e:
        logger.warning(
            "Points of earlier runs of document %s were not removed (%s); retrieval may return "
            "duplicates until it is ingested again", document_id, e,
        )


async def _pause(seconds: float) -> None:
    await asyncio.sleep(seconds)


async def _with_retries(call, attempts: int = 3):
    """
    Run a Redis call that is safe to repeat, again after a short growing pause if it fails.
    Repeating dead_letter can leave a second copy in the dead-letter stream, which is allowed.
    """
    for attempt in range(1, attempts + 1):
        try:
            return await call()
        except asyncio.CancelledError:
            raise
        except Exception:
            if attempt == attempts:
                raise
            await _pause(0.2 * 2 ** (attempt - 1) + random.uniform(0, 0.1))


async def _publish_retrying(
    bus: RedisStreamBus, document_id: str, tenant_id: str, filename: str, next_delivery: int, max_deliveries: int,
    traceparent: str | None = None,
) -> None:
    """
    Tell document-service the document is still being worked on. Progress restarts the
    document's stale window; without it the sweeper would queue a second entry for a document
    whose retries take longer than that window. Best effort.
    """
    try:
        await bus.publish(TOPIC_DOCUMENTS_PROGRESS, {
            "documentId":  document_id,
            "tenantId":    tenant_id,
            "filename":    filename,
            "currentPage": 0,
            "totalPages":  0,
            "stage":       f"Retrying (attempt {next_delivery} of {max_deliveries})",
        }, traceparent=traceparent)
    except Exception as e:
        logger.debug("Retry notice for document %s not published: %s", document_id, e)


class UnreadableAclError(ValueError):
    """The `acl` of a documents.ready event is not the ACL document-service writes."""


_ACL_KEYS = {"classification", "allowedRoles", "allowedUsers"}


def message_acl(payload: dict) -> DocumentACL:
    """
    Who may read the document, as document-service stored it (docs/contracts/document-acl.md).

    An event without `acl` was queued before the field existed, when every document was
    internal and open, so it gets that default. An `acl` that is present but not the
    documented object raises: guessing would stamp chunks with an ACL nobody chose, and the
    default is the widest one a tenant has.
    """
    acl = payload.get("acl")
    if acl is None:
        return DocumentACL()
    if not isinstance(acl, dict) or set(acl) - _ACL_KEYS:
        raise UnreadableAclError("acl is not an object of classification, allowedRoles, allowedUsers")
    classification = acl.get("classification")
    if not isinstance(classification, str) or classification not in Classification._value2member_map_:
        raise UnreadableAclError(f"unknown classification {classification!r}")
    lists = {}
    for key in ("allowedRoles", "allowedUsers"):
        value = acl.get(key, [])
        if not isinstance(value, list) or not all(isinstance(v, str) and v for v in value):
            raise UnreadableAclError(f"{key} is not a list of names")
        lists[key] = value
    return DocumentACL(
        classification=Classification(classification),
        allowed_roles=lists["allowedRoles"],
        allowed_users=lists["allowedUsers"],
    )


def _message_tenant(payload: dict) -> str:
    """The tenant a documents.ready message names (camelCase or snake_case); "" if none."""
    return payload.get("tenantId") or payload.get("tenant_id") or ""


def _ingestion_worker(
    tmp_paths: list[Path],
    document_id: str,
    tenant_id: str,
    filename: str,
    domain_hint: str,
    metadata: dict,
    attempt_id: str,
    acl: DocumentACL,
) -> dict:
    """Runs run_ingestion in a thread pool worker."""
    return run_ingestion(
        file_paths  = tmp_paths,
        document_id = document_id,
        tenant_id   = tenant_id,
        filename    = filename,
        domain_hint = domain_hint,
        extra_meta  = metadata or None,
        settings    = None,
        acl         = acl,
        attempt_id  = attempt_id,
    )


async def _publish_complete(
    bus: RedisStreamBus,
    document_id: str,
    tenant_id: str,
    chunk_count: int,
    domain: str,
    status: str,
    error_message: str | None = None,
    *,
    cause: tuple[str, dict] | None = None,
) -> None:
    """
    Report an outcome. [cause] is the documents.ready entry it answers (id, payload): the result
    then names that entry's attempt and trace, and has an id of its own that is the same
    however often it is published, so document-service applies a repeat once.
    """
    payload: dict = {
        "documentId": document_id,
        "tenantId":   tenant_id,
        "chunkCount": chunk_count,
        "domain":     domain,
        "status":     status,
    }
    if error_message:
        payload["errorMessage"] = error_message
    if cause is None:
        await bus.publish(TOPIC_INGESTION_COMPLETE, payload)
        return
    entry_id, ready = cause
    attempt_id = ready.get("attemptId")
    if attempt_id:
        payload["attemptId"] = attempt_id
    await bus.publish(
        TOPIC_INGESTION_COMPLETE,
        payload,
        event_id=str(uuid.uuid5(_RESULT_NAMESPACE, f"{entry_id}:{status}")),
        traceparent=envelope_of(ready).traceparent,
    )
