"""
Producer side of the files.available contract: what _load_dataset_background
uploads and publishes for each loaded file, and what a load says about files it lost.
"""

from unittest.mock import AsyncMock, patch
from uuid import uuid4

import pytest

from src.adapters import LoadedFile
from src.api.main import LoadResult, LoadStopped, _load_dataset_background, _run_bulk_load
from src.job_registry import JobRegistry
from tests.test_storage import RecordingStore

# Required keys of FilesAvailableEvent (document-service StreamTopics.kt).
FILES_AVAILABLE_REQUIRED = {"objectPath", "contentHash", "tenantId", "filename"}


class RecordingPublisher:
    """Refuses the files named in `refuse`; records every attempt and what was published."""

    def __init__(self, refuse: tuple[str, ...] = ()) -> None:
        self.payloads: list[dict] = []
        self.attempts: list[str] = []
        self._refuse = refuse

    async def publish_file_available(self, payload: dict) -> str:
        self.attempts.append(payload["filename"])
        if payload["filename"] in self._refuse:
            raise ConnectionError("no Redis")
        self.payloads.append(payload)
        return "1-1"


class FailingStore(RecordingStore):
    def put_bytes(self, bucket, key, data, content_type):
        raise RuntimeError("object store down")


def files(*names: str):
    """An adapter that loads one file per name."""

    class Adapter:
        def fetch(self, config: dict, tenant_id: str):
            for name in names:
                yield LoadedFile(content=name.encode(), filename=name, metadata={"row": "1"})

    return patch("src.api.main.HuggingFaceAdapter", Adapter)


async def load(publisher, store=None) -> LoadResult:
    registry = JobRegistry()
    return await _load_dataset_background(
        dataset_key="hr_policies",
        tenant_id="alpha",
        samples=1,
        data_source_id=uuid4(),
        registry=registry,
        job_id=registry.create("alpha", ["hr_policies"]),
        publisher=publisher,
        store=store or RecordingStore(),
    )


async def run_job(publisher, datasets=("hr_policies",)) -> tuple[list[dict], AsyncMock, AsyncMock]:
    """The whole job: its events, and the calls that complete and fail the data source."""
    registry = JobRegistry()
    job_id = registry.create("alpha", list(datasets))
    with (
        patch("src.api.main.create_data_source", AsyncMock(return_value={"id": str(uuid4())})),
        patch("src.api.main.complete_data_source", AsyncMock()) as complete,
        patch("src.api.main.fail_data_source", AsyncMock()) as fail,
    ):
        store = RecordingStore()
        await _run_bulk_load(list(datasets), "alpha", 1, registry, job_id, publisher, store)
    events, _ = registry.get_validated(job_id, "alpha").snapshot_from(0)
    return events, complete, fail


async def test_publishes_object_path_of_the_uploaded_file():
    store, publisher = RecordingStore(), RecordingPublisher()

    with files("hr-1.txt"):
        result = await load(publisher, store)

    assert result == LoadResult(published=1, failed=0)
    (payload,) = publisher.payloads
    assert FILES_AVAILABLE_REQUIRED <= payload.keys()
    assert "minioPath" not in payload
    uploaded_key = store.calls[-1][2]
    assert payload["objectPath"] == uploaded_key
    assert payload["tenantId"] == "alpha"


async def test_a_file_that_is_not_stored_is_not_published():
    publisher = RecordingPublisher()

    with files("hr-1.txt"), pytest.raises(LoadStopped):
        await load(publisher, FailingStore())

    assert publisher.attempts == []


async def test_a_load_that_lost_a_file_says_so():
    with files("a", "b", "c"):
        events, complete, fail = await run_job(RecordingPublisher(refuse=("b",)))

    assert events[-1] == {
        "type": "done",
        "data": {"processed": 2, "registered": 2, "deduplicated": 0, "failed": 1},
    }
    assert complete.await_args.kwargs["document_count"] == 2
    fail.assert_not_awaited()


async def test_a_load_stops_after_three_failures_in_a_row_and_is_failed():
    publisher = RecordingPublisher(refuse=("b", "c", "d", "e"))

    with files("a", "b", "c", "d", "e"):
        events, complete, fail = await run_job(publisher)

    assert publisher.attempts == ["a", "b", "c", "d"]
    assert events[-1]["type"] == "error"
    assert "Files queued: 1." in events[-1]["data"]["reason"]
    complete.assert_not_awaited()
    fail.assert_awaited_once()


async def test_a_load_of_several_datasets_that_stops_speaks_for_all_of_them():
    class Publisher(RecordingPublisher):
        async def publish_file_available(self, payload: dict) -> str:
            if payload["metadata"]["source_dataset"] == "cuad" or payload["filename"] == "b":
                raise ConnectionError("no Redis")
            return await super().publish_file_available(payload)

    with files("a", "b", "c"):
        events, _, _ = await run_job(Publisher(), ["hr_policies", "cuad", "techqa"])

    reason = events[-1]["data"]["reason"]
    assert "stopped at 'cuad'" in reason
    assert "Files queued: 2." in reason
    # hr_policies lost a file and techqa was not tried, so all three are named.
    assert reason.endswith("hr_policies, cuad, techqa.")


async def test_the_last_three_files_failing_is_a_failed_load_too():
    with files("a", "b", "c", "d"), pytest.raises(LoadStopped):
        await load(RecordingPublisher(refuse=("b", "c", "d")))


async def test_failures_with_a_success_between_them_do_not_stop_a_load():
    with files("a", "b", "c", "d", "e"):
        result = await load(RecordingPublisher(refuse=("a", "b", "d", "e")))

    assert result == LoadResult(published=1, failed=4)


async def test_the_result_of_a_load_longer_than_the_kept_events_still_arrives(monkeypatch):
    monkeypatch.setattr("src.job_registry._MAX_EVENTS_KEPT", 2)

    with files("a", "b", "c"):
        events, _, _ = await run_job(RecordingPublisher())

    assert [event["type"] for event in events] == ["total", "progress", "done"]
