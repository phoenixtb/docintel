"""
docintel_common.messaging against a real Redis (the image the compose stack runs): pending
lists, claims, idle times and delivery counts are Redis behaviour, not something a fake proves.
Requires Docker; Testcontainers starts and removes the container.

"Idle for N minutes" is produced by telling Redis the idle time (XCLAIM … IDLE … JUSTID, which
changes neither the owner nor the delivery count), never by waiting.
"""

import uuid
from collections.abc import AsyncIterator, Iterator
from datetime import datetime, timezone

import pytest
import redis.asyncio as aioredis
from redis.exceptions import ResponseError
from testcontainers.core.container import DockerContainer
from testcontainers.core.wait_strategies import LogMessageWaitStrategy

from docintel_common import messaging
from docintel_common.messaging import RedisStreamBus, consumer_name, dead_letter_topic

# Keep in sync with the redis service in docker-compose.yml.
REDIS_IMAGE = "redis:7.4.0-alpine"
GROUP = "test-group"
NOW = datetime(2026, 12, 16, 10, 0, 0, tzinfo=timezone.utc)
FIVE_MINUTES_MS = 300_000


@pytest.fixture(scope="module")
def redis_address() -> Iterator[tuple[str, int]]:
    container = (
        DockerContainer(REDIS_IMAGE)
        .with_exposed_ports(6379)
        .waiting_for(LogMessageWaitStrategy("Ready to accept connections"))
    )
    with container:
        yield container.get_container_host_ip(), int(container.get_exposed_port(6379))


@pytest.fixture
async def bus(redis_address) -> AsyncIterator[RedisStreamBus]:
    host, port = redis_address
    instance = RedisStreamBus(host=host, port=port, clock=lambda: NOW)
    yield instance
    await instance.close()


@pytest.fixture
async def raw(redis_address) -> AsyncIterator[aioredis.Redis]:
    host, port = redis_address
    client = aioredis.Redis(host=host, port=port, decode_responses=True)
    yield client
    await client.aclose()


@pytest.fixture
async def topic(bus) -> str:
    """A stream of its own per test, with the group created."""
    name = f"test.{uuid.uuid4()}"
    await bus.ensure_group(name, GROUP)
    return name


async def make_idle(raw, topic: str, message_id: str, idle_ms: int) -> None:
    owner = (await raw.xpending_range(topic, GROUP, min=message_id, max=message_id, count=1))[0]["consumer"]
    await raw.xclaim(topic, GROUP, owner, min_idle_time=0, message_ids=[message_id], idle=idle_ms, justid=True)


async def pending(raw, topic: str) -> list[dict]:
    return await raw.xpending_range(topic, GROUP, min="-", max="+", count=100)


# ── read ─────────────────────────────────────────────────────────────────────


async def test_read_takes_no_more_than_asked_and_leaves_the_rest_undelivered(bus, raw, topic):
    for n in range(5):
        await bus.publish(topic, {"n": n})

    first = await bus.read(topic, GROUP, "c1", count=2, block_ms=10)

    assert [payload["n"] for _, payload in first] == [0, 1]
    assert len(await pending(raw, topic)) == 2
    rest = await bus.read(topic, GROUP, "c1", count=10, block_ms=10)
    assert [payload["n"] for _, payload in rest] == [2, 3, 4]


async def test_read_returns_nothing_when_the_stream_has_nothing_new(bus, topic):
    assert await bus.read(topic, GROUP, "c1", count=5, block_ms=10) == []


async def test_read_raises_instead_of_hiding_a_redis_error(bus):
    with pytest.raises(ResponseError):  # NOGROUP: neither stream nor group exists
        await bus.read(f"test.{uuid.uuid4()}", GROUP, "c1", count=1, block_ms=10)


async def test_an_entry_that_is_not_json_is_dead_lettered_and_not_handed_out(bus, raw, topic):
    bad_id = await raw.xadd(topic, {"payload": "{not json"})
    await bus.publish(topic, {"n": 1})

    messages = await bus.read(topic, GROUP, "c1", count=10, block_ms=10)

    assert [payload for _, payload in messages] == [{"n": 1}]
    dead = (await raw.xrange(dead_letter_topic(topic)))[0][1]
    assert dead["payload"] == "{not json"
    assert dead["originalId"] == bad_id
    assert dead["reason"] == "malformed payload"
    assert [entry["message_id"] for entry in await pending(raw, topic)] == [messages[0][0]]


async def test_an_entry_without_a_payload_field_is_dead_lettered(bus, raw, topic):
    await raw.xadd(topic, {"something": "else"})

    assert await bus.read(topic, GROUP, "c1", count=10, block_ms=10) == []

    assert (await raw.xrange(dead_letter_topic(topic)))[0][1]["reason"] == "no payload"
    assert await pending(raw, topic) == []


# ── claim, heartbeat, delivery count ─────────────────────────────────────────


async def test_claim_takes_an_entry_idle_long_enough_and_leaves_a_fresh_one(bus, raw, topic):
    old = await bus.publish(topic, {"n": "old"})
    await bus.publish(topic, {"n": "fresh"})
    await bus.read(topic, GROUP, "stopped", count=10, block_ms=10)
    await make_idle(raw, topic, old, 2 * FIVE_MINUTES_MS)

    claimed = await bus.claim_idle(topic, GROUP, "survivor", min_idle_ms=FIVE_MINUTES_MS)

    assert claimed == [(old, {"n": "old"})]
    owners = {entry["message_id"]: entry["consumer"] for entry in await pending(raw, topic)}
    assert owners[old] == "survivor"
    assert set(owners.values()) == {"survivor", "stopped"}


async def test_claim_continues_where_it_stopped_instead_of_rescanning_the_start(bus, raw, topic):
    # XAUTOCLAIM examines ten entries per requested one. Twenty-five entries that are held and
    # not idle come first; restarting at 0-0 every time would never get past them.
    for n in range(25):
        await bus.publish(topic, {"n": n})
    last = await bus.publish(topic, {"n": "abandoned"})
    await bus.read(topic, GROUP, "busy", count=100, block_ms=10)
    await make_idle(raw, topic, last, 2 * FIVE_MINUTES_MS)

    calls = [await bus.claim_idle(topic, GROUP, "survivor", min_idle_ms=FIVE_MINUTES_MS, batch_size=1) for _ in range(3)]

    assert calls[0] == [] and calls[1] == []
    assert calls[2] == [(last, {"n": "abandoned"})]


async def test_claim_raises_instead_of_reporting_nothing_to_claim(bus):
    with pytest.raises(ResponseError):
        await bus.claim_idle(f"test.{uuid.uuid4()}", GROUP, "c1")


async def test_delivery_count_follows_redis_and_is_zero_once_acknowledged(bus, raw, topic):
    message_id = await bus.publish(topic, {"n": 1})
    await bus.read(topic, GROUP, "c1", count=1, block_ms=10)
    assert await bus.delivery_count(topic, GROUP, message_id) == 1

    await make_idle(raw, topic, message_id, 2 * FIVE_MINUTES_MS)
    await bus.claim_idle(topic, GROUP, "c2", min_idle_ms=FIVE_MINUTES_MS)
    assert await bus.delivery_count(topic, GROUP, message_id) == 2

    await bus.ack(topic, GROUP, message_id)
    assert await bus.delivery_count(topic, GROUP, message_id) == 0


async def test_delivery_count_raises_instead_of_answering_first_delivery(bus):
    with pytest.raises(ResponseError):
        await bus.delivery_count(f"test.{uuid.uuid4()}", GROUP, "1-0")


async def test_a_heartbeat_keeps_an_entry_from_being_claimed_and_counts_no_delivery(bus, raw, topic):
    message_id = await bus.publish(topic, {"n": 1})
    await bus.read(topic, GROUP, "worker", count=1, block_ms=10)
    await make_idle(raw, topic, message_id, 2 * FIVE_MINUTES_MS)

    owned = await bus.heartbeat(topic, GROUP, "worker", [message_id])

    assert owned == [message_id]
    assert await bus.claim_idle(topic, GROUP, "other", min_idle_ms=FIVE_MINUTES_MS) == []
    entry = (await pending(raw, topic))[0]
    assert entry["consumer"] == "worker"
    assert entry["times_delivered"] == 1


async def test_a_heartbeat_for_an_acknowledged_entry_does_not_bring_it_back(bus, raw, topic):
    message_id = await bus.publish(topic, {"n": 1})
    await bus.read(topic, GROUP, "worker", count=1, block_ms=10)
    await bus.ack(topic, GROUP, message_id)

    assert await bus.heartbeat(topic, GROUP, "worker", [message_id]) == []
    assert await bus.heartbeat(topic, GROUP, "worker", []) == []

    assert await pending(raw, topic) == []


async def test_a_heartbeat_does_not_take_back_an_entry_another_consumer_claimed(bus, raw, topic):
    lost = await bus.publish(topic, {"n": "lost"})
    kept = await bus.publish(topic, {"n": "kept"})
    await bus.read(topic, GROUP, "slow", count=2, block_ms=10)
    await make_idle(raw, topic, lost, 2 * FIVE_MINUTES_MS)
    await bus.claim_idle(topic, GROUP, "other", min_idle_ms=FIVE_MINUTES_MS)

    owned = await bus.heartbeat(topic, GROUP, "slow", [lost, kept])

    assert owned == [kept]
    owners = {entry["message_id"]: entry["consumer"] for entry in await pending(raw, topic)}
    assert owners == {lost: "other", kept: "slow"}
    assert await bus.delivery_count(topic, GROUP, lost) == 2   # the claim, not the heartbeat


async def test_a_dead_letter_that_fails_does_not_lose_the_readable_entries_read_with_it(bus, raw, topic, monkeypatch):
    await raw.xadd(topic, {"payload": "{not json"})
    good = await bus.publish(topic, {"n": 1})

    async def broken(*args, **kwargs):
        raise ConnectionError("redis went away")

    monkeypatch.setattr(bus, "dead_letter", broken)

    assert await bus.read(topic, GROUP, "c1", count=10, block_ms=10) == [(good, {"n": 1})]
    assert len(await pending(raw, topic)) == 2   # the unreadable one waits for another try


# ── dead letters, trimming, consumers ────────────────────────────────────────


async def test_dead_letter_keeps_the_entry_for_inspection_and_acknowledges_it(bus, raw, topic):
    message_id = await bus.publish(topic, {"documentId": "d1"})
    await bus.read(topic, GROUP, "c1", count=1, block_ms=10)

    await bus.dead_letter(topic, GROUP, message_id, {"documentId": "d1"}, "not processed after 3 deliveries", 3)

    assert await pending(raw, topic) == []
    assert (await raw.xrange(dead_letter_topic(topic)))[0][1] == {
        "payload": '{"documentId": "d1"}',
        "stream": topic,
        "group": GROUP,
        "originalId": message_id,
        "reason": "not processed after 3 deliveries",
        "deliveries": "3",
        "deadAt": "2026-12-16T10:00:00Z",
    }


async def test_a_stream_with_a_default_length_is_trimmed_and_one_without_is_not(bus, raw, monkeypatch):
    bounded, unbounded = f"test.{uuid.uuid4()}", f"test.{uuid.uuid4()}"
    monkeypatch.setitem(messaging.DEFAULT_MAXLEN, bounded, 100)

    for n in range(500):
        await bus.publish(bounded, {"n": n})
        await bus.publish(unbounded, {"n": n})

    # Approximate trimming removes whole internal nodes: "about" the length, never all 500.
    assert 100 <= await raw.xlen(bounded) < 400
    assert await raw.xlen(unbounded) == 500


def test_the_pipeline_streams_this_library_publishes_have_a_default_length():
    assert set(messaging.DEFAULT_MAXLEN) == {
        messaging.TOPIC_FILES_AVAILABLE,
        messaging.TOPIC_INGESTION_COMPLETE,
        messaging.TOPIC_DOCUMENTS_PROGRESS,
    }


async def test_forgetting_consumers_removes_the_idle_empty_ones_only(bus, raw, topic):
    await bus.publish(topic, {"n": 1})
    await bus.read(topic, GROUP, "holds-an-entry", count=1, block_ms=10)
    await bus.read(topic, GROUP, "gone", count=1, block_ms=10)
    await bus.read(topic, GROUP, "me", count=1, block_ms=10)

    kept_all = await bus.forget_idle_consumers(topic, GROUP, keep="me", idle_ms=3_600_000)
    removed = await bus.forget_idle_consumers(topic, GROUP, keep="me", idle_ms=-1)

    assert kept_all == []
    assert removed == ["gone"]
    assert {c["name"] for c in await raw.xinfo_consumers(topic, GROUP)} == {"holds-an-entry", "me"}
    assert len(await pending(raw, topic)) == 1


def test_consumer_name_carries_the_host(monkeypatch):
    monkeypatch.setattr(messaging.socket, "gethostname", lambda: "pod-7f9c")

    assert consumer_name("ingestion-service") == "ingestion-service-pod-7f9c"
