"""
Async message bus abstraction for DocIntel pipeline stages.

Provides a transport-agnostic interface so pipeline stages are not locked into
Redis Streams. A Kafka, Pulsar, or in-process bus can be substituted without
changing any business logic.

Usage (publisher):
    bus = RedisStreamBus.from_env()
    await bus.publish("documents.ready", {"document_id": ..., "tenant_id": ...})

Usage (consumer — background task):
    bus = RedisStreamBus.from_env()
    await bus.ensure_group("documents.ready", "ingestion-service")
    async for msg_id, payload in bus.consume("documents.ready", "ingestion-service", "worker-1"):
        await handle(payload)
        await bus.ack("documents.ready", "ingestion-service", msg_id)
"""

import asyncio
import json
import logging
import os
import re
import secrets
import socket
import uuid
from abc import ABC, abstractmethod
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import AsyncIterator

from docintel_common.telemetry import current_traceparent

logger = logging.getLogger(__name__)

# Redis Stream topics — centralised here so all services import from one place
TOPIC_FILES_AVAILABLE    = "files.available"
TOPIC_DOCUMENTS_READY    = "documents.ready"
TOPIC_INGESTION_COMPLETE = "ingestion.complete"
TOPIC_DOCUMENTS_PROGRESS = "documents.progress"   # per-shard SSE progress events
TOPIC_ANALYTICS_QUERY    = "analytics.query"      # rag-service query telemetry (A7)

# Entries a stream keeps (XADD MAXLEN ~). Redis trims by length whether or not an entry was
# consumed, so each bound is far above the backlog its consumer can build up: the first three
# are consumed in milliseconds per entry. documents.ready is consumed slowly, so its consumer
# deletes what it acknowledges and the bound is only a ceiling on the waiting backlog
# (document-service publishes it; the number is here for tools and tests).
# A stream not listed is not trimmed by publish().
DEFAULT_MAXLEN: dict[str, int] = {
    TOPIC_FILES_AVAILABLE:    20_000,
    TOPIC_INGESTION_COMPLETE: 20_000,
    TOPIC_DOCUMENTS_PROGRESS: 5_000,
    TOPIC_DOCUMENTS_READY:    50_000,
}
DEAD_LETTER_MAXLEN = 10_000

# Streams with one consumer group, used as a queue of work: acknowledging an entry also deletes
# it, so the stream holds what waits or is being worked on and its length is the backlog.
# Never add a stream a second group reads: that group would lose the entry.
WORK_QUEUES: frozenset[str] = frozenset({TOPIC_DOCUMENTS_READY})

# The envelope: stream fields beside `payload` (docs/contracts/events.md). ENVELOPE_VERSION is
# the major version of envelope and payload together; an entry without `v` predates the
# envelope and is version 1.
ENVELOPE_VERSION = 1
_TRACEPARENT = re.compile(r"^00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}$")


def new_traceparent() -> str:
    """
    A W3C trace context for an event published outside any span and caused by no other event:
    a new trace id and a span id for this publish, sampled. Nothing is stored for that span;
    the trace begins, in the trace store, with the consumer's handling.
    """
    return f"00-{secrets.token_hex(16)}-{secrets.token_hex(8)}-01"


def traceparent_for_new_event(caused_by: str | None = None) -> str:
    """
    The `traceparent` of an event published now.

    - Under a span (a request being served, a stream entry being handled): that span's, so the
      consumer's work becomes its child. If `caused_by` names another trace, `caused_by` wins:
      the caller said which event this one answers.
    - Else `caused_by`, the trace of the event that caused this one, when it is well formed.
    - Else a new trace.
    """
    current = current_traceparent()
    cause = trace_id_of(caused_by)
    if current and (cause is None or cause == trace_id_of(current)):
        return current
    if cause:
        return caused_by  # type: ignore[return-value]
    return new_traceparent()


def trace_id_of(traceparent: str | None) -> str | None:
    """The trace id of a well-formed `traceparent`, else None. All zeros is not an id (W3C)."""
    match = _TRACEPARENT.match(traceparent or "")
    if not match or set(match.group(1)) == {"0"} or set(match.group(2)) == {"0"}:
        return None
    return match.group(1)


@dataclass(frozen=True)
class Envelope:
    """What an entry says about its event besides the payload. Every part may be missing."""

    id: str | None = None
    occurred_at: str | None = None
    traceparent: str | None = None
    version: int | None = ENVELOPE_VERSION   # None: the entry's `v` is not a number

    @property
    def trace_id(self) -> str | None:
        return trace_id_of(self.traceparent)


class Delivered(dict):
    """
    A delivered payload: the JSON object, plus the entry's envelope. A dict, so code that only
    reads the payload is unchanged.
    """

    envelope: Envelope = Envelope()


def envelope_of(payload: dict) -> Envelope:
    """The envelope a payload was delivered with; an empty one for a plain dict."""
    return payload.envelope if isinstance(payload, Delivered) else Envelope()


def dead_letter_topic(topic: str) -> str:
    """Where entries of [topic] go that will never be processed."""
    return f"{topic}.dlq"


def consumer_name(service: str) -> str:
    """
    This process's name inside a consumer group: the service and the host (container id in
    compose, pod name in Kubernetes), so two replicas never share a name and the pending list
    says which instance holds an entry.
    """
    return f"{service}-{socket.gethostname()}"


def envelope_fields(now: datetime, *, event_id: str | None = None, traceparent: str | None = None) -> dict[str, str]:
    """
    The envelope of an event published now, as stream fields. For publishers that cannot use
    RedisStreamBus.publish (a synchronous client); the caller adds `payload`.
    """
    return {
        "v": str(ENVELOPE_VERSION),
        "id": event_id or str(uuid.uuid4()),
        "occurredAt": now.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
        "traceparent": traceparent_for_new_event(traceparent),
    }


def _envelope_of_fields(fields: dict) -> Envelope:
    """The envelope of a stream entry; what is missing or unusable is left out."""
    traceparent = fields.get("traceparent")
    return Envelope(
        id=fields.get("id") or None,
        occurred_at=fields.get("occurredAt") or None,
        traceparent=traceparent if trace_id_of(traceparent) else None,
        version=_version_of(fields),
    )


def _version_of(fields: dict) -> int | None:
    """The entry's version; 1 when it has none (written before the envelope); None if unreadable."""
    raw = fields.get("v")
    if raw is None:
        return ENVELOPE_VERSION
    return int(raw) if raw.isascii() and raw.isdigit() else None


class MessageBus(ABC):
    """Transport-agnostic async message bus interface."""

    @abstractmethod
    async def publish(
        self,
        topic: str,
        message: dict,
        *,
        maxlen: int | None = None,
        event_id: str | None = None,
        traceparent: str | None = None,
    ) -> str:
        """
        Publish a message to a topic. Returns the message ID.

        maxlen: if given, approximately trims the stream to this many entries
        (bounds memory for high-volume topics with no durability requirement
        beyond "survives a brief consumer outage").
        event_id: identity of the event. A caller that may publish the same event twice (a
        retry after a timeout) passes the same id both times, so a consumer can tell.
        traceparent: the trace this event belongs to: that of the event that caused it.
        """
        ...

    @abstractmethod
    async def ensure_group(self, topic: str, group: str) -> None:
        """
        Ensure the consumer group exists for the topic.
        Creates the group (and the stream if needed) if absent.
        Safe to call multiple times (idempotent).
        """
        ...

    @abstractmethod
    async def consume(
        self,
        topic: str,
        group: str,
        consumer: str,
        *,
        block_ms: int = 5000,
        batch_size: int = 10,
    ) -> AsyncIterator[tuple[str, dict]]:
        """
        Async generator that yields (message_id, payload) tuples.

        Reads new messages for the consumer group. After processing each message
        the caller must call ack(). Uses blocking read with timeout so the
        consumer loop remains responsive to shutdown signals.
        """
        ...

    @abstractmethod
    async def ack(self, topic: str, group: str, message_id: str) -> None:
        """
        Acknowledge a message so it is removed from the PEL (pending-entry list). On a work
        queue (WORK_QUEUES) the entry is also removed from the stream.
        """
        ...

    @abstractmethod
    async def close(self) -> None:
        """Release underlying resources."""
        ...


def stream_client(
    host: str,
    port: int,
    password: str | None = None,
    db: int = 0,
    *,
    socket_timeout_s: float = 15.0,
    connect_timeout_s: float = 5.0,
):
    """
    The asyncio Redis client for streams: every command is bounded and survives a connection
    that died while it was idle.

    The client repeats a command after a connection error or a timeout, on a new connection.
    uvloop (uvicorn's event loop) reports a write to a connection the other side has reset as a
    RuntimeError, which the client would pass on instead: the event was then lost. A repeated
    XADD can add an entry twice. Both carry the same envelope id, by which document-service
    skips the second; analytics counts it.
    """
    import redis.asyncio as aioredis

    return aioredis.Redis(
        host=host,
        port=port,
        password=password or None,
        db=db,
        decode_responses=True,
        # Without it a half-open connection holds a heartbeat or an acknowledgement for ever.
        # Above the longest blocking read (block_ms).
        socket_timeout=socket_timeout_s,
        socket_connect_timeout=connect_timeout_s,
        health_check_interval=30,
        retry_on_error=[RuntimeError],
    )


class RedisStreamBus(MessageBus):
    """
    Redis Streams implementation of MessageBus.

    Requires redis-py >= 5.0 with async support (aioredis-compatible interface
    built into redis-py since v4.2).
    """

    def __init__(
        self,
        host: str,
        port: int,
        password: str | None = None,
        db: int = 0,
        clock: Callable[[], datetime] | None = None,
        socket_timeout_s: float = 15.0,
        connect_timeout_s: float = 5.0,
    ) -> None:
        self._clock = clock or (lambda: datetime.now(timezone.utc))
        # Where XAUTOCLAIM continues, per (topic, group): starting at 0-0 every time would
        # look at the same first entries for ever when they cannot be claimed.
        self._claim_cursor: dict[tuple[str, str], str] = {}

        self._redis = stream_client(
            host, port, password, db,
            socket_timeout_s=socket_timeout_s, connect_timeout_s=connect_timeout_s,
        )

    @classmethod
    def from_env(cls) -> "RedisStreamBus":
        """Construct from standard environment variables."""
        host = os.environ.get("REDIS_HOST", "redis")
        port = int(os.environ.get("REDIS_PORT", "6379"))
        password = os.environ.get("REDIS_PASSWORD") or None
        return cls(host=host, port=port, password=password)

    async def publish(
        self,
        topic: str,
        message: dict,
        *,
        maxlen: int | None = None,
        event_id: str | None = None,
        traceparent: str | None = None,
    ) -> str:
        kwargs = {}
        if maxlen is None:
            maxlen = DEFAULT_MAXLEN.get(topic)
        if maxlen is not None:
            kwargs = {"maxlen": maxlen, "approximate": True}
        fields = envelope_fields(self._clock(), event_id=event_id, traceparent=traceparent)
        fields["payload"] = json.dumps(message)
        msg_id: str = await self._redis.xadd(topic, fields, **kwargs)
        logger.debug("Published to %s: %s", topic, msg_id)
        return msg_id

    async def ensure_group(self, topic: str, group: str) -> None:
        try:
            await self._redis.xgroup_create(
                name=topic,
                groupname=group,
                # Only what is published from now on: the streams keep history, and a group
                # created at 0 on an existing stream would process all of it again.
                id="$",
                mkstream=True,   # create the stream if it doesn't exist
            )
            logger.info("Created consumer group '%s' on stream '%s'", group, topic)
        except Exception as e:
            if "BUSYGROUP" in str(e):
                pass   # group already exists — idempotent
            else:
                raise

    async def consume(
        self,
        topic: str,
        group: str,
        consumer: str,
        *,
        block_ms: int = 5000,
        batch_size: int = 10,
    ) -> AsyncIterator[tuple[str, dict]]:
        """
        Infinite async generator that reads from a Redis Stream consumer group.

        Yields (message_id, payload) pairs. The caller must await ack() after
        processing each message.
        """
        while True:
            try:
                messages = await self.read(topic, group, consumer, count=batch_size, block_ms=block_ms)
            except asyncio.CancelledError:
                return
            except Exception as e:
                logger.warning("Redis consume error on %s/%s: %s — retrying", topic, group, e)
                await asyncio.sleep(2)
                continue

            if not messages:
                # block_ms elapsed with no messages → yield control and loop
                await asyncio.sleep(0)
                continue

            for message in messages:
                yield message

    async def read(
        self,
        topic: str,
        group: str,
        consumer: str,
        *,
        count: int,
        block_ms: int = 2000,
    ) -> list[tuple[str, dict]]:
        """
        One read of at most [count] new entries; empty after [block_ms] without any.

        For a consumer that must not take more than it can work on at once: an entry's idle
        time starts when it is read, so entries read and left waiting look abandoned and are
        claimed by someone else. Errors are raised. An entry whose payload is not JSON is
        dead-lettered and left out.
        """
        entries = await self._redis.xreadgroup(
            groupname=group,
            consumername=consumer,
            streams={topic: ">"},   # ">" = only undelivered messages
            count=count,
            block=block_ms,
        )
        messages: list[tuple[str, dict]] = []
        for _stream, raw_messages in entries or []:
            messages.extend(await self._decode(topic, group, raw_messages))
        return messages

    async def _decode(self, topic: str, group: str, raw_messages) -> list[tuple[str, dict]]:
        decoded: list[tuple[str, dict]] = []
        for msg_id, fields in raw_messages or []:
            if fields is None:
                continue   # claimed id whose entry was deleted from the stream
            raw = fields.get("payload")
            try:
                payload = json.loads(raw) if raw is not None else None
            except json.JSONDecodeError:
                payload = None
            reason = None
            version = _version_of(fields)
            if version != ENVELOPE_VERSION:
                # Written by a newer producer: its payload may mean something else, so it
                # is kept for inspection, not guessed at.
                reason = f"unsupported version: {str(fields.get('v'))[:40]}"
            elif not isinstance(payload, dict):
                reason = "no payload" if raw is None else "malformed payload"
            if reason is not None:
                try:
                    await self.dead_letter(topic, group, msg_id, raw or "", reason, envelope=_envelope_of_fields(fields))
                except Exception as e:
                    # Stays pending and comes back with a later claim; the readable entries
                    # of this batch are already delivered and must not be lost with it.
                    logger.error("Could not dead-letter %s entry %s (%s): %s", topic, msg_id, reason, e)
                continue
            delivered = Delivered(payload)
            delivered.envelope = _envelope_of_fields(fields)
            decoded.append((msg_id, delivered))
        return decoded

    async def ack(self, topic: str, group: str, message_id: str) -> None:
        if topic not in WORK_QUEUES:
            await self._redis.xack(topic, group, message_id)
            return
        # One transaction: an entry acknowledged and not deleted would stay in the stream
        # until the length bound reaches it.
        async with self._redis.pipeline(transaction=True) as pipe:
            pipe.xack(topic, group, message_id)
            pipe.xdel(topic, message_id)
            await pipe.execute()

    async def claim_idle(
        self,
        topic: str,
        group: str,
        consumer: str,
        *,
        min_idle_ms: int = 300_000,  # 5 minutes
        batch_size: int = 10,
    ) -> list[tuple[str, dict]]:
        """
        Take over entries that were delivered and not acknowledged for [min_idle_ms]
        (XAUTOCLAIM): their consumer stopped, or failed and left them to be retried.

        Each call continues where the previous one stopped and wraps around at the end of the
        pending list. The caller checks delivery_count() and either processes or dead-letters.
        Errors are raised; malformed payloads are dead-lettered and left out.
        """
        key = (topic, group)
        result = await self._redis.xautoclaim(
            name=topic,
            groupname=group,
            consumername=consumer,
            min_idle_time=min_idle_ms,
            start_id=self._claim_cursor.get(key, "0-0"),
            count=batch_size,
        )
        # (next_start_id, entries, deleted_ids); next is 0-0 once the list has been walked.
        self._claim_cursor[key] = result[0] or "0-0"
        return await self._decode(topic, group, result[1])

    # Refresh only what the consumer still owns: a plain XCLAIM would take an entry back from
    # an instance that claimed it after an outage, and both would go on working on it.
    _HEARTBEAT_SCRIPT = """
    local owned = {}
    for i = 3, #ARGV do
        local pending = redis.call('XPENDING', KEYS[1], ARGV[1], ARGV[i], ARGV[i], 1)
        if pending[1] and pending[1][2] == ARGV[2] then
            redis.call('XCLAIM', KEYS[1], ARGV[1], ARGV[2], 0, ARGV[i], 'JUSTID')
            owned[#owned + 1] = ARGV[i]
        end
    end
    return owned
    """

    async def heartbeat(self, topic: str, group: str, consumer: str, message_ids: list[str]) -> list[str]:
        """
        Say that [consumer] is still working on these entries: the idle time of those it still
        owns restarts, so claim_idle() elsewhere leaves them alone. The delivery count does not
        change (XCLAIM … JUSTID).

        Returns the ids it still owns. One that is missing was claimed by another consumer or
        acknowledged: its outcome is no longer this consumer's to report.
        """
        if not message_ids:
            return []
        return list(await self._redis.eval(self._HEARTBEAT_SCRIPT, 1, topic, group, consumer, *message_ids))

    async def dead_letter(
        self,
        topic: str,
        group: str,
        message_id: str,
        payload: dict | str,
        reason: str,
        deliveries: int = 1,
        *,
        envelope: Envelope | None = None,
    ) -> None:
        """
        Move an entry that will never be processed to `<topic>.dlq` and acknowledge it. Copy
        first, then acknowledge: if the copy fails the entry stays pending; the reverse could
        lose it. Same fields as document-service writes (docs/contracts/events.md); the event's
        id and trace go with it: those the payload was delivered with, or [envelope] for an entry
        whose payload could not be read.
        """
        dlq = dead_letter_topic(topic)
        fields = {
            "payload": payload if isinstance(payload, str) else json.dumps(payload),
            "stream": topic,
            "group": group,
            "originalId": message_id,
            "reason": reason,
            "deliveries": str(deliveries),
            "deadAt": self._clock().isoformat().replace("+00:00", "Z"),
        }
        if envelope is None:
            envelope = envelope_of(payload) if isinstance(payload, dict) else Envelope()
        if envelope.id:
            fields["id"] = envelope.id
        if envelope.traceparent:
            fields["traceparent"] = envelope.traceparent
        await self._redis.xadd(dlq, fields, maxlen=DEAD_LETTER_MAXLEN, approximate=True)
        await self.ack(topic, group, message_id)
        logger.error("Dead-lettered %s entry %s to %s: %s", topic, message_id, dlq, reason)

    async def forget_idle_consumers(self, topic: str, group: str, *, keep: str, idle_ms: int) -> list[str]:
        """
        Remove consumers of the group that hold nothing and have not been seen for [idle_ms].
        With a name per host every restarted container leaves one behind. A consumer that
        still holds entries is never removed: deleting it would drop them from the pending list.
        """
        removed: list[str] = []
        for info in await self._redis.xinfo_consumers(topic, group):
            name = info.get("name")
            if name != keep and int(info.get("pending") or 0) == 0 and int(info.get("idle") or 0) > idle_ms:
                await self._redis.xgroup_delconsumer(topic, group, name)
                removed.append(name)
        return removed

    async def group_lag(self, topic: str, group: str) -> int:
        """
        Number of stream entries not yet delivered to this consumer group
        (XINFO GROUPS' `lag` field — Redis >=7.0). Returns 0 if the group/
        stream doesn't exist yet or the server doesn't report lag.
        """
        try:
            groups = await self._redis.xinfo_groups(topic)
            for g in groups:
                if g.get("name") == group:
                    return int(g.get("lag") or 0)
        except Exception as e:
            logger.debug("XINFO GROUPS failed on %s/%s: %s", topic, group, e)
        return 0

    async def delivery_count(self, topic: str, group: str, message_id: str) -> int:
        """
        How many times the entry has been delivered; 0 if it is no longer pending
        (acknowledged meanwhile). Errors are raised: a caller that took a failed lookup for a
        first delivery would never reach its retry limit.
        """
        entries = await self._redis.xpending_range(topic, group, min=message_id, max=message_id, count=1)
        if not entries:
            return 0
        return int(entries[0].get("times_delivered") or 1)

    async def close(self) -> None:
        await self._redis.aclose()
