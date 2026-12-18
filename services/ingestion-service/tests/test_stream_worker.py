"""
Unit tests for the ingestion-service Redis stream worker.

Tests _handle_message directly with a mocked bus, object-store adapter,
ingestion pipeline and persistence client — no real Redis or Docker required.
"""

import asyncio
import uuid
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from docintel_common.messaging import (
    TOPIC_DOCUMENTS_PROGRESS,
    TOPIC_DOCUMENTS_READY,
    TOPIC_INGESTION_COMPLETE,
    Delivered,
    Envelope,
    RedisStreamBus,
)
from docintel_common.object_store import ObjectNotFoundError, ObjectStoreError
from docintel_common.vector_store import VectorSchemaMismatchError

from src.stream_worker import _CONSUMER_GROUP, StreamWorker, _handle_message

_DOCUMENT_ID = str(uuid.uuid4())
_TENANT_ID = "test-tenant"

READY_PAYLOAD = {
    "documentId": _DOCUMENT_ID,
    "tenantId": _TENANT_ID,
    "bucket": f"docintel-{_TENANT_ID}",
    "objectPath": "docs/abc/original.txt",
    "filename": "test.txt",
    "domainHint": "auto",
    "metadata": {},
}

MOCK_RESULT = {
    "chunk_count": 3,
    "domain": "contracts",
    "chunks": [
        {
            "chunk_id": str(uuid.uuid4()),
            "content": f"Chunk {i}",
            "chunk_index": i,
            "start_char": i * 100,
            "end_char": (i + 1) * 100,
            "token_count": 10,
            "metadata": {},
        }
        for i in range(3)
    ],
    "embedded_count": 3,
    "collection": f"documents_{_TENANT_ID}",
}


# What the worker reads from Settings. Three deliveries: two retries, then terminal.
SETTINGS = SimpleNamespace(
    docling_max_workers=2,
    stream_max_deliveries=3,
    stream_heartbeat_s=20.0,
    stream_claim_idle_s=120.0,
    stream_claim_every_s=30.0,
    stream_document_deadline_s=7200.0,
)


@pytest.fixture
def bus():
    # Spec'd: a call to a method the bus does not have fails the test instead of passing
    # every "was not called" assertion.
    b = AsyncMock(spec=RedisStreamBus)
    b.delivery_count = AsyncMock(return_value=1)
    return b


@pytest.fixture
def pool():
    executor = ThreadPoolExecutor(max_workers=1)
    yield executor
    executor.shutdown(wait=True)


@pytest.fixture
def mock_paths(tmp_path):
    f = tmp_path / "test.txt"
    f.write_text("sample content")
    return [f]


@pytest.mark.asyncio
async def test_handle_message_success_publishes_completed_and_acks(bus, pool, mock_paths):
    mock_doc_client = MagicMock()

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", return_value=MOCK_RESULT),
        patch("src.stream_worker.DocumentServiceClient", return_value=mock_doc_client),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "1-1", READY_PAYLOAD.copy(), SETTINGS, pool)

    bus.publish.assert_called_once()
    topic_arg, payload_arg = bus.publish.call_args.args
    assert topic_arg == TOPIC_INGESTION_COMPLETE
    assert payload_arg["status"] == "COMPLETED"
    assert payload_arg["chunkCount"] == 3
    assert payload_arg["documentId"] == _DOCUMENT_ID
    assert payload_arg["tenantId"] == _TENANT_ID

    bus.ack.assert_called_once_with(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, "1-1")
    mock_doc_client.persist_chunks.assert_called_once()


@pytest.mark.asyncio
async def test_handle_message_fetches_bucket_and_object_path_from_payload(bus, pool, mock_paths):
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", return_value=MOCK_RESULT),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "1-2", READY_PAYLOAD.copy(), SETTINGS, pool)

    mock_adapter_cls.return_value.fetch.assert_awaited_once_with(
        {
            "bucket": f"docintel-{_TENANT_ID}",
            "object_path": "docs/abc/original.txt",
            "filename": "test.txt",
        }
    )


@pytest.mark.asyncio
async def test_handle_message_persists_correct_chunk_count(bus, pool, mock_paths):
    mock_doc_client = MagicMock()

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", return_value=MOCK_RESULT),
        patch("src.stream_worker.DocumentServiceClient", return_value=mock_doc_client),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "2-1", READY_PAYLOAD.copy(), SETTINGS, pool)

    # persist_chunks is called as (document_id, tenant_id, chunk_payloads)
    doc_id_arg, tenant_id_arg, chunk_payloads_arg = mock_doc_client.persist_chunks.call_args.args
    assert doc_id_arg == _DOCUMENT_ID
    assert tenant_id_arg == _TENANT_ID
    assert len(chunk_payloads_arg) == 3


@pytest.mark.asyncio
async def test_missing_source_object_fails_document_and_acks_without_retry(bus, pool):
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(
            side_effect=ObjectNotFoundError("get docintel-test-tenant/docs/abc: NoSuchKey")
        )

        await _handle_message(bus, "3-1", READY_PAYLOAD.copy(), SETTINGS, pool)

    _, payload_arg = bus.publish.call_args.args
    assert payload_arg["status"] == "FAILED"
    assert payload_arg["chunkCount"] == 0
    assert "missing from object store" in payload_arg["errorMessage"]
    bus.ack.assert_called_once_with(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, "3-1")


@pytest.mark.asyncio
async def test_a_collection_with_another_schema_fails_the_document_at_once_with_the_reason(bus, pool, mock_paths):
    refusal = VectorSchemaMismatchError("documents_test-tenant", ["sparse vector 'text-sparse' has no IDF modifier"])
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", side_effect=refusal),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "3-9", READY_PAYLOAD.copy(), SETTINGS, pool)

    topic_arg, payload_arg = bus.publish.call_args.args
    assert topic_arg == TOPIC_INGESTION_COMPLETE
    assert payload_arg["status"] == "FAILED"
    assert payload_arg["errorMessage"] == (
        "Vector collection schema mismatch: sparse vector 'text-sparse' has no IDF modifier"
    )
    # A redelivery would find the collection unchanged: not retried, not dead-lettered.
    bus.ack.assert_called_once_with(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, "3-9")
    bus.dead_letter.assert_not_called()


@pytest.mark.asyncio
async def test_object_store_outage_leaves_message_for_redelivery_without_reporting_failure(bus, pool):
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(
            side_effect=ObjectStoreError("get docintel-test-tenant/docs/abc failed: InternalError")
        )

        await _handle_message(bus, "3-2", READY_PAYLOAD.copy(), SETTINGS, pool)

    # A retry may still succeed: the document must not show FAILED in between.
    assert [call.args[0] for call in bus.publish.call_args_list] == [TOPIC_DOCUMENTS_PROGRESS]
    bus.ack.assert_not_called()
    bus.dead_letter.assert_not_called()


@pytest.mark.parametrize("delivery", [1, 2])
@pytest.mark.asyncio
async def test_a_pipeline_error_before_the_last_delivery_is_retried_silently(bus, pool, mock_paths, delivery):
    bus.delivery_count = AsyncMock(return_value=delivery)
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", side_effect=RuntimeError("GPU OOM")),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "4-1", READY_PAYLOAD.copy(), SETTINGS, pool)

    # No result is reported; progress says the document is still being worked on, which
    # keeps the sweeper from queueing it a second time while it is retried.
    (topic, notice), = [call.args for call in bus.publish.call_args_list]
    assert topic == TOPIC_DOCUMENTS_PROGRESS
    assert notice["documentId"] == _DOCUMENT_ID
    assert notice["stage"] == f"Retrying (attempt {delivery + 1} of 3)"
    bus.ack.assert_not_called()
    bus.dead_letter.assert_not_called()


@pytest.mark.asyncio
async def test_a_pipeline_error_on_the_last_delivery_fails_the_document_and_dead_letters_the_entry(
    bus, pool, mock_paths
):
    bus.delivery_count = AsyncMock(return_value=3)
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", side_effect=RuntimeError("GPU OOM")),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "4-2", READY_PAYLOAD.copy(), SETTINGS, pool)

    topic, payload_arg = bus.publish.call_args.args
    assert topic == TOPIC_INGESTION_COMPLETE
    assert payload_arg["status"] == "FAILED"
    assert "GPU OOM" in payload_arg["errorMessage"]
    args = bus.dead_letter.call_args.args
    assert args[:3] == (TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, "4-2")
    assert args[3]["documentId"] == _DOCUMENT_ID
    assert args[4].startswith("failed on delivery 3 of 3: GPU OOM")
    assert args[5] == 3
    # dead_letter acknowledges; the worker does not do it a second time.
    bus.ack.assert_not_called()


@pytest.mark.asyncio
async def test_an_entry_delivered_more_often_than_allowed_is_failed_and_dead_lettered_without_fetching(bus, pool):
    bus.delivery_count = AsyncMock(return_value=4)

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
    ):
        await _handle_message(bus, "6-1", READY_PAYLOAD.copy(), SETTINGS, pool)

    mock_adapter_cls.assert_not_called()
    _, payload_arg = bus.publish.call_args.args
    assert payload_arg["status"] == "FAILED"
    assert bus.dead_letter.call_args.args[4] == "not processed after 3 deliveries"
    bus.ack.assert_not_called()


@pytest.mark.asyncio
async def test_a_failed_delivery_count_lookup_stops_the_entry_instead_of_counting_as_a_first_delivery(bus, pool):
    bus.delivery_count = AsyncMock(side_effect=ConnectionError("redis down"))

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        pytest.raises(ConnectionError),
    ):
        await _handle_message(bus, "6-2", READY_PAYLOAD.copy(), SETTINGS, pool)

    mock_adapter_cls.assert_not_called()
    bus.publish.assert_not_called()
    bus.ack.assert_not_called()


@pytest.mark.asyncio
async def test_an_entry_acknowledged_meanwhile_is_not_processed_again(bus, pool):
    bus.delivery_count = AsyncMock(return_value=0)

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
    ):
        await _handle_message(bus, "6-3", READY_PAYLOAD.copy(), SETTINGS, pool)

    mock_adapter_cls.assert_not_called()
    bus.publish.assert_not_called()
    bus.ack.assert_not_called()


@pytest.mark.parametrize("tenant_fields", [{}, {"tenantId": ""}, {"tenant_id": ""}])
@pytest.mark.asyncio
async def test_a_message_without_a_tenant_is_dead_lettered_not_processed_under_default(
    bus, pool, tenant_fields
):
    payload = {k: v for k, v in READY_PAYLOAD.items() if k != "tenantId"} | tenant_fields

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion") as mock_run,
    ):
        await _handle_message(bus, "7-1", payload, SETTINGS, pool)

    mock_adapter_cls.assert_not_called()
    mock_run.assert_not_called()
    bus.publish.assert_not_called()
    bus.dead_letter.assert_called_once_with(TOPIC_DOCUMENTS_READY, _CONSUMER_GROUP, "7-1", payload, "no tenant", 1)


@pytest.mark.asyncio
async def test_a_snake_case_tenant_is_still_read(bus, pool, mock_paths):
    payload = {k: v for k, v in READY_PAYLOAD.items() if k != "tenantId"} | {
        "tenant_id": _TENANT_ID
    }

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", return_value=MOCK_RESULT) as mock_run,
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)
        await _handle_message(bus, "8-1", payload, SETTINGS, pool)

    assert mock_run.call_args.kwargs["tenant_id"] == _TENANT_ID


@pytest.mark.asyncio
async def test_handle_message_uses_camelcase_payload_keys(bus, pool, mock_paths):
    """Payload from document-service uses camelCase keys."""
    camel_payload = {
        "documentId": _DOCUMENT_ID,
        "tenantId": _TENANT_ID,
        "bucket": f"docintel-{_TENANT_ID}",
        "objectPath": "docs/camel/original.txt",
        "filename": "camel.txt",
        "domainHint": "hr_policy",
        "metadata": {"source": "stream"},
    }

    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", return_value=MOCK_RESULT) as mock_run,
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "5-1", camel_payload, SETTINGS, pool)

    _, payload_arg = bus.publish.call_args.args
    assert payload_arg["status"] == "COMPLETED"
    assert payload_arg["documentId"] == _DOCUMENT_ID
    assert mock_run.call_args.kwargs["domain_hint"] == "hr_policy"


# ---------------------------------------------------------------------------
# The consume loop: how much is taken, and when
# ---------------------------------------------------------------------------


class FakeBus:
    """A stream with entries waiting; records what the worker asked for."""

    def __init__(self, waiting=(), idle=()):
        self.waiting = list(waiting)
        self.idle = list(idle)
        self.read_counts: list[int] = []
        self.claim_counts: list[int] = []
        self.heartbeats: list[list[str]] = []
        self.taken_by_others: set[str] = set()
        self.deliveries: dict[str, int] = {}
        self.published: list[tuple[str, dict]] = []
        self.dead: list[tuple[str, str, int]] = []

    async def read(self, topic, group, consumer, *, count, block_ms):
        self.read_counts.append(count)
        taken, self.waiting = self.waiting[:count], self.waiting[count:]
        return taken

    async def claim_idle(self, topic, group, consumer, *, min_idle_ms, batch_size):
        self.claim_counts.append(batch_size)
        taken, self.idle = self.idle[:batch_size], self.idle[batch_size:]
        return taken

    async def heartbeat(self, topic, group, consumer, message_ids):
        self.heartbeats.append(sorted(message_ids))
        return [m for m in message_ids if m not in self.taken_by_others]

    async def delivery_count(self, topic, group, message_id):
        return self.deliveries.get(message_id, 1)

    async def publish(self, topic, message, *, maxlen=None, event_id=None, traceparent=None):
        self.published.append((topic, message))

    async def dead_letter(self, topic, group, message_id, payload, reason, deliveries=1, *, envelope=None):
        self.dead.append((message_id, reason, deliveries))


class Documents:
    """Stands in for _handle_message: a document runs until the test lets it finish."""

    def __init__(self):
        self.started: list[str] = []
        self.owned: dict = {}
        self.running = 0
        self.most_at_once = 0
        self._gates: dict[str, asyncio.Event] = {}

    async def handle(self, bus, msg_id, payload, settings, pool, owned=lambda: True):
        self.owned[msg_id] = owned
        self.started.append(msg_id)
        self.running += 1
        self.most_at_once = max(self.most_at_once, self.running)
        await self._gates.setdefault(msg_id, asyncio.Event()).wait()
        self.running -= 1

    def finish(self, msg_id):
        self._gates.setdefault(msg_id, asyncio.Event()).set()


def entries(n, prefix="1"):
    return [(f"{prefix}-{i}", {"documentId": str(i), "tenantId": "t"}) for i in range(n)]


async def settle():
    """Let started tasks run up to their next wait."""
    for _ in range(5):
        await asyncio.sleep(0)


@pytest.fixture
def documents():
    docs = Documents()
    with patch("src.stream_worker._handle_message", docs.handle):
        yield docs


def worker_for(fake_bus, clock=lambda: 0.0):
    worker = StreamWorker(fake_bus, SETTINGS, None, "ingestion-service-test", monotonic=clock)
    worker._next_claim_at = float("inf")   # tests that are about claiming set it back
    return worker


async def test_the_worker_takes_only_as_many_entries_as_it_has_free_slots(documents):
    fake = FakeBus(waiting=entries(10))
    worker = worker_for(fake)

    await worker.fill_free_slots()
    await settle()

    assert fake.read_counts == [2]
    assert documents.started == ["1-0", "1-1"]
    assert len(fake.waiting) == 8   # still in the stream, not delivered: nothing to go idle


async def test_with_every_slot_busy_the_worker_reads_nothing_until_a_document_finishes(documents):
    fake = FakeBus(waiting=entries(10))
    worker = worker_for(fake)
    await worker.fill_free_slots()
    await settle()

    turn = asyncio.create_task(worker.fill_free_slots())
    await settle()
    assert not turn.done()
    assert fake.read_counts == [2]

    documents.finish("1-0")
    await turn
    await worker.fill_free_slots()
    await settle()

    assert fake.read_counts == [2, 1]
    assert documents.started == ["1-0", "1-1", "1-2"]
    assert worker.in_flight == {"1-1", "1-2"}


async def test_a_burst_starts_every_entry_once_and_never_more_than_the_slots_at_a_time(documents):
    fake = FakeBus(waiting=entries(300))
    worker = worker_for(fake)

    while len(documents.started) < 300 or worker.in_flight:
        turn = asyncio.create_task(worker.fill_free_slots())
        await settle()
        for msg_id in list(worker.in_flight):
            documents.finish(msg_id)
        await turn
        await settle()

    assert sorted(documents.started) == sorted(msg_id for msg_id, _ in entries(300))
    assert len(documents.started) == len(set(documents.started))
    assert documents.most_at_once == 2
    assert max(fake.read_counts) <= 2


async def test_unacknowledged_entries_are_taken_over_before_new_ones_when_it_is_time_to_look(documents):
    fake = FakeBus(waiting=entries(5), idle=entries(1, prefix="0"))
    now = [100.0]
    worker = worker_for(fake, clock=lambda: now[0])
    worker._next_claim_at = 0.0

    await worker.fill_free_slots()
    await settle()

    assert fake.claim_counts == [2]
    assert fake.read_counts == []           # this turn went to the retry
    assert documents.started == ["0-0"]

    await worker.fill_free_slots()          # not time to look again: reads new entries
    await settle()
    assert fake.claim_counts == [2]
    assert fake.read_counts == [1]

    documents.finish("0-0")
    await settle()
    now[0] += SETTINGS.stream_claim_every_s
    await worker.fill_free_slots()
    assert fake.claim_counts == [2, 1]


async def test_an_entry_claimed_back_while_still_in_flight_is_not_started_twice(documents):
    fake = FakeBus(waiting=entries(1))
    worker = worker_for(fake)
    await worker.fill_free_slots()
    await settle()
    fake.idle = entries(1)                  # the same id, e.g. after heartbeats failed
    worker._next_claim_at = 0.0

    await worker.fill_free_slots()
    await settle()

    assert documents.started == ["1-0"]


async def test_the_heartbeat_names_exactly_the_entries_in_flight(documents):
    fake = FakeBus(waiting=entries(2))
    worker = worker_for(fake)
    await worker.beat()
    await worker.fill_free_slots()
    await settle()
    await worker.beat()
    documents.finish("1-0")
    await settle()
    await worker.beat()

    assert fake.heartbeats == [[], ["1-0", "1-1"], ["1-1"]]


def test_the_fake_bus_has_the_signatures_of_the_real_one():
    import inspect

    for name in ("read", "claim_idle", "heartbeat", "delivery_count", "publish", "dead_letter"):
        real = inspect.signature(getattr(RedisStreamBus, name))
        fake = inspect.signature(getattr(FakeBus, name))
        def shape(signature):
            return [(p.name, p.kind) for p in signature.parameters.values()]

        assert shape(real) == shape(fake), name


async def test_an_entry_another_instance_took_is_no_longer_heartbeated_and_loses_its_say(documents):
    fake = FakeBus(waiting=entries(2))
    worker = worker_for(fake)
    await worker.fill_free_slots()
    await settle()
    assert documents.owned["1-0"]() and documents.owned["1-1"]()
    fake.taken_by_others = {"1-0"}

    await worker.beat()
    await worker.beat()

    assert fake.heartbeats == [["1-0", "1-1"], ["1-1"]]
    assert not documents.owned["1-0"]()
    assert documents.owned["1-1"]()


async def test_a_document_running_past_the_deadline_loses_its_heartbeat(documents):
    fake = FakeBus(waiting=entries(2))
    now = [0.0]
    worker = worker_for(fake, clock=lambda: now[0])
    await worker.fill_free_slots()
    await settle()
    documents.finish("1-1")
    await settle()

    now[0] = SETTINGS.stream_document_deadline_s + 1
    await worker.beat()

    assert fake.heartbeats == [[]]
    assert not documents.owned["1-0"]()
    assert worker.in_flight == {"1-0"}      # the thread cannot be stopped: the slot stays taken


async def test_in_flight_entries_are_refreshed_before_looking_for_abandoned_ones(documents):
    # After a Redis outage this instance's own entries look abandoned too.
    fake = FakeBus(waiting=entries(1))
    order = []
    real_heartbeat, real_claim = fake.heartbeat, fake.claim_idle

    async def heartbeat(*args, **kwargs):
        order.append("heartbeat")
        return await real_heartbeat(*args, **kwargs)

    async def claim_idle(*args, **kwargs):
        order.append("claim")
        return await real_claim(*args, **kwargs)

    fake.heartbeat, fake.claim_idle = heartbeat, claim_idle
    worker = worker_for(fake)
    await worker.fill_free_slots()
    await settle()
    worker._next_claim_at = 0.0

    await worker.fill_free_slots()

    assert order == ["heartbeat", "claim"]


async def test_an_entry_claimed_back_with_its_deliveries_used_up_is_failed_and_dead_lettered(documents):
    fake = FakeBus(waiting=entries(1))
    worker = worker_for(fake)
    await worker.fill_free_slots()
    await settle()
    fake.idle = entries(1)
    fake.deliveries = {"1-0": 4}
    worker._next_claim_at = 0.0

    await worker.fill_free_slots()
    await settle()

    assert documents.started == ["1-0"]
    assert [(topic, message["status"]) for topic, message in fake.published] == [(TOPIC_INGESTION_COMPLETE, "FAILED")]
    assert fake.dead == [("1-0", "not processed after 3 deliveries", 4)]
    assert not documents.owned["1-0"]()     # the hung thread's result is not reported later


async def test_a_claim_that_fails_is_survived_without_starting_anything(documents):
    fake = FakeBus(waiting=entries(3))
    fake.claim_idle = AsyncMock(side_effect=ConnectionError("redis down"))
    worker = worker_for(fake)
    worker._next_claim_at = 0.0

    with patch("src.stream_worker._pause", AsyncMock()) as pause:
        await worker.fill_free_slots()
        await worker.fill_free_slots()       # not time to claim again: reads
        await settle()

    pause.assert_awaited_once_with(2)
    assert documents.started == ["1-0", "1-1"]


async def test_shutdown_waits_for_documents_in_flight_and_stops_the_heartbeat(documents):
    fake = FakeBus(waiting=entries(2))
    worker = worker_for(fake)
    running = asyncio.create_task(worker.run())
    await settle()
    assert worker.in_flight == {"1-0", "1-1"}

    running.cancel()
    await settle()
    assert not running.done()                # still waiting for the two documents

    documents.finish("1-0")
    documents.finish("1-1")
    with pytest.raises(asyncio.CancelledError):
        await running

    assert worker.in_flight == set()


async def test_the_heartbeat_loop_survives_a_failed_beat():
    fake = FakeBus()
    worker = worker_for(fake)
    beats = []

    async def beat():
        beats.append(len(beats))
        if len(beats) == 1:
            raise ConnectionError("redis down")
        if len(beats) == 3:
            raise asyncio.CancelledError

    worker.beat = beat
    with patch("src.stream_worker.asyncio.sleep", AsyncMock()) as wait:
        with pytest.raises(asyncio.CancelledError):
            await worker._heartbeat_loop()

    assert beats == [0, 1, 2]
    wait.assert_awaited_with(SETTINGS.stream_heartbeat_s)


async def test_a_document_whose_handling_raises_frees_its_slot():
    fake = FakeBus(waiting=entries(1))
    worker = worker_for(fake)

    async def broken(bus, msg_id, payload, settings, pool, owned=None):
        raise ConnectionError("redis down")

    with patch("src.stream_worker._handle_message", broken):
        await worker.fill_free_slots()
        await settle()

    assert worker.in_flight == set()


async def test_a_failed_read_is_survived_and_tried_again():
    fake = FakeBus()
    fake.read = AsyncMock(side_effect=ConnectionError("redis down"))
    worker = worker_for(fake)

    with patch("src.stream_worker._pause", AsyncMock()) as pause:
        await worker.fill_free_slots()
        fake.read = AsyncMock(return_value=entries(1))
        with patch("src.stream_worker._handle_message", AsyncMock()):
            await worker.fill_free_slots()

    pause.assert_awaited_once_with(2)
    fake.read.assert_awaited_once()


# ---------------------------------------------------------------------------
# Reporting the outcome
# ---------------------------------------------------------------------------


def _ingesting(mock_paths, **run):
    adapter = patch("src.stream_worker.ObjectStoreAdapter")
    return (
        adapter,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", **run),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    )


async def test_a_result_is_not_reported_for_an_entry_this_instance_no_longer_holds(bus, pool, mock_paths):
    adapter, store, run, client = _ingesting(mock_paths, return_value=MOCK_RESULT)
    with adapter as mock_adapter_cls, store, run, client:
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "9-1", READY_PAYLOAD.copy(), SETTINGS, pool, owned=lambda: False)

    bus.publish.assert_not_called()
    bus.ack.assert_not_called()
    bus.dead_letter.assert_not_called()


async def test_a_failure_is_not_reported_for_an_entry_this_instance_no_longer_holds(bus, pool, mock_paths):
    bus.delivery_count = AsyncMock(return_value=3)
    adapter, store, run, client = _ingesting(mock_paths, side_effect=RuntimeError("GPU OOM"))
    with adapter as mock_adapter_cls, store, run, client:
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "9-2", READY_PAYLOAD.copy(), SETTINGS, pool, owned=lambda: False)

    bus.publish.assert_not_called()
    bus.dead_letter.assert_not_called()


async def test_an_acknowledgement_that_fails_is_tried_again_and_the_document_stays_completed(bus, pool, mock_paths):
    bus.ack = AsyncMock(side_effect=[ConnectionError("blip"), None])
    adapter, store, run, client = _ingesting(mock_paths, return_value=MOCK_RESULT)
    with adapter as mock_adapter_cls, store, run, client, patch("src.stream_worker._pause", AsyncMock()) as pause:
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "9-3", READY_PAYLOAD.copy(), SETTINGS, pool)

    assert bus.ack.await_count == 2
    pause.assert_awaited_once()
    assert [call.args[1]["status"] for call in bus.publish.call_args_list] == ["COMPLETED"]


async def test_a_redis_error_while_reporting_success_is_not_taken_for_an_ingestion_failure(bus, pool, mock_paths):
    bus.delivery_count = AsyncMock(return_value=3)       # last delivery: a failure would be terminal
    bus.ack = AsyncMock(side_effect=ConnectionError("redis down"))
    adapter, store, run, client = _ingesting(mock_paths, return_value=MOCK_RESULT)
    with adapter as mock_adapter_cls, store, run, client, patch("src.stream_worker._pause", AsyncMock()):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        with pytest.raises(ConnectionError):
            await _handle_message(bus, "9-4", READY_PAYLOAD.copy(), SETTINGS, pool)

    assert [call.args[1]["status"] for call in bus.publish.call_args_list] == ["COMPLETED"]
    bus.dead_letter.assert_not_called()


async def test_a_completion_that_cannot_be_published_at_first_is_tried_again(bus, pool, mock_paths):
    bus.delivery_count = AsyncMock(return_value=3)
    bus.publish = AsyncMock(side_effect=[ConnectionError("blip"), "1-1"])
    adapter, store, run, client = _ingesting(mock_paths, return_value=MOCK_RESULT)
    with adapter as mock_adapter_cls, store, run, client, patch("src.stream_worker._pause", AsyncMock()):
        mock_adapter_cls.return_value.fetch = AsyncMock(return_value=mock_paths)

        await _handle_message(bus, "9-5", READY_PAYLOAD.copy(), SETTINGS, pool)

    assert [call.args[1]["status"] for call in bus.publish.call_args_list] == ["COMPLETED", "COMPLETED"]
    bus.ack.assert_awaited_once()
    bus.dead_letter.assert_not_called()


async def test_a_redis_error_while_reporting_a_missing_object_does_not_replace_the_reason(bus, pool):
    bus.delivery_count = AsyncMock(return_value=3)
    bus.ack = AsyncMock(side_effect=ConnectionError("redis down"))
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as mock_adapter_cls,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker._pause", AsyncMock()),
        pytest.raises(ConnectionError),
    ):
        mock_adapter_cls.return_value.fetch = AsyncMock(side_effect=ObjectNotFoundError("NoSuchKey"))
        await _handle_message(bus, "9-6", READY_PAYLOAD.copy(), SETTINGS, pool)

    (_, reported), = [call.args for call in bus.publish.call_args_list]
    assert "missing from object store" in reported["errorMessage"]
    bus.dead_letter.assert_not_called()


async def test_an_entry_that_finished_during_a_heartbeat_is_not_marked_lost_for_its_next_delivery(documents):
    fake = FakeBus(waiting=entries(1))
    worker = worker_for(fake)
    await worker.fill_free_slots()
    await settle()

    async def heartbeat_during_which_the_document_finishes(topic, group, consumer, message_ids):
        documents.finish("1-0")
        await settle()
        return []                        # acknowledged meanwhile: no longer pending

    fake.heartbeat = heartbeat_during_which_the_document_finishes
    await worker.beat()
    assert worker.in_flight == set()

    fake.heartbeat = FakeBus.heartbeat.__get__(fake)
    fake.idle = entries(1)               # the same id comes back later (its holder died)
    worker._next_claim_at = 0.0
    await worker.fill_free_slots()
    await settle()

    assert documents.started == ["1-0", "1-0"]
    assert documents.owned["1-0"]()


def test_settings_refuse_a_heartbeat_too_close_to_the_claim_time_and_zero_workers(monkeypatch):
    from pydantic import ValidationError

    from src.config import Settings

    assert Settings().stream_heartbeat_s * 3 <= Settings().stream_claim_idle_s
    monkeypatch.setenv("STREAM_HEARTBEAT_S", "60")
    monkeypatch.setenv("STREAM_CLAIM_IDLE_S", "120")
    with pytest.raises(ValidationError):
        Settings()
    monkeypatch.delenv("STREAM_HEARTBEAT_S")
    monkeypatch.delenv("STREAM_CLAIM_IDLE_S")
    monkeypatch.setenv("DOCLING_MAX_WORKERS", "0")
    with pytest.raises(ValidationError):
        Settings()
    monkeypatch.delenv("DOCLING_MAX_WORKERS")
    monkeypatch.setenv("STREAM_DOCUMENT_DEADLINE_S", "10")
    with pytest.raises(ValidationError):
        Settings()


def test_progress_is_published_with_the_shared_length_bound():
    from docintel_common.messaging import DEFAULT_MAXLEN

    from src import pipeline

    client = MagicMock()
    with patch("redis.Redis", return_value=client):
        pipeline._publish_progress_sync(
            "d", "t", "f.pdf", 1, 2, "Parsing",
            SimpleNamespace(redis_host="h", redis_port=1, redis_password=None),
        )

    (topic, _fields), kwargs = client.xadd.call_args
    assert topic == TOPIC_DOCUMENTS_PROGRESS
    assert kwargs == {"maxlen": DEFAULT_MAXLEN[TOPIC_DOCUMENTS_PROGRESS], "approximate": True}


# ── attempt, trace and event id of what the worker publishes ────────────────


def _delivered(payload: dict, traceparent: str | None = None) -> Delivered:
    delivered = Delivered(payload)
    delivered.envelope = Envelope(id="ready-1", traceparent=traceparent)
    return delivered


async def _run_successfully(bus, pool, mock_paths, msg_id, payload):
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as adapter,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", return_value=MOCK_RESULT),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        adapter.return_value.fetch = AsyncMock(return_value=mock_paths)
        await _handle_message(bus, msg_id, payload, SETTINGS, pool)


@pytest.mark.asyncio
async def test_the_result_names_the_attempt_and_continues_the_trace_of_its_entry(bus, pool, mock_paths):
    trace = "00-" + "ab" * 16 + "-" + "cd" * 8 + "-01"
    payload = _delivered({**READY_PAYLOAD, "attemptId": "attempt-7"}, trace)

    await _run_successfully(bus, pool, mock_paths, "1-1", payload)

    call = bus.publish.call_args
    assert call.args[1]["attemptId"] == "attempt-7"
    assert call.kwargs["traceparent"] == trace


@pytest.mark.asyncio
async def test_a_result_for_an_entry_without_an_attempt_carries_none(bus, pool, mock_paths):
    await _run_successfully(bus, pool, mock_paths, "1-1", READY_PAYLOAD.copy())

    assert "attemptId" not in bus.publish.call_args.args[1]
    assert bus.publish.call_args.kwargs["traceparent"] is None


@pytest.mark.asyncio
async def test_a_result_published_again_has_the_same_event_id_another_outcome_or_entry_another(bus, pool, mock_paths):
    # The first publish times out after Redis took it: the retry must be recognisable as the
    # same event, or document-service would apply the result twice.
    bus.publish = AsyncMock(side_effect=[ConnectionError("timeout"), "9-1"])
    with patch("src.stream_worker._pause", AsyncMock()):
        await _run_successfully(bus, pool, mock_paths, "1-1", READY_PAYLOAD.copy())
    first, second = [call.kwargs["event_id"] for call in bus.publish.call_args_list]
    assert first == second and uuid.UUID(first)

    bus.publish = AsyncMock(return_value="9-2")
    await _run_successfully(bus, pool, mock_paths, "2-1", READY_PAYLOAD.copy())
    assert bus.publish.call_args.kwargs["event_id"] != first

    bus.publish = AsyncMock(return_value="9-3")
    bus.delivery_count = AsyncMock(return_value=4)
    await _handle_message(bus, "1-1", READY_PAYLOAD.copy(), SETTINGS, pool)
    assert bus.publish.call_args.args[1]["status"] == "FAILED"
    assert bus.publish.call_args.kwargs["event_id"] != first


@pytest.mark.asyncio
async def test_the_retry_notice_continues_the_trace(bus, pool, mock_paths):
    trace = "00-" + "12" * 16 + "-" + "34" * 8 + "-01"
    with (
        patch("src.stream_worker.ObjectStoreAdapter") as adapter,
        patch("src.stream_worker.default_object_store"),
        patch("src.stream_worker.run_ingestion", side_effect=RuntimeError("parser crashed")),
        patch("src.stream_worker.DocumentServiceClient", return_value=MagicMock()),
    ):
        adapter.return_value.fetch = AsyncMock(return_value=mock_paths)
        await _handle_message(bus, "1-1", _delivered(READY_PAYLOAD.copy(), trace), SETTINGS, pool)

    assert bus.publish.call_args.args[0] == TOPIC_DOCUMENTS_PROGRESS
    assert bus.publish.call_args.kwargs["traceparent"] == trace
