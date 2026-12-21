"""
document-service's chunk and checkpoint endpoints as an ingestion run calls them: which run,
and what a refusal is.
"""

from unittest.mock import patch

import httpx
import pytest

from src.document_client import ChunkPayload, DocumentServiceClient, IngestCheckpoint, SupersededRunError

SUPERSEDED = httpx.Response(409, json={"code": "INGEST_RUN_SUPERSEDED"})
CHUNK = ChunkPayload(chunk_id="c-0", chunk_index=0, content="text")


@pytest.fixture
def client() -> DocumentServiceClient:
    c = DocumentServiceClient(base_url="http://document-service")
    c._headers = lambda tenant_id: {"X-Internal-Service-Token": f"token-for-{tenant_id}"}  # type: ignore[method-assign]
    return c


def _answering(method: str, response: httpx.Response):
    response.request = httpx.Request(method.upper(), "http://document-service")
    return patch(f"src.document_client.httpx.{method}", return_value=response)


def test_the_rows_of_the_text_path_are_sent_once_naming_the_run(client) -> None:
    with _answering("post", httpx.Response(200, json={"saved": 1})) as post:
        client.persist_chunks("doc-1", "acme", "run-1", [CHUNK])

    assert post.call_args.args == ("http://document-service/internal/documents/doc-1/chunks/bulk",)
    assert post.call_args.kwargs["params"] == {"attemptId": "run-1"}
    assert post.call_args.kwargs["json"] == [CHUNK.to_dict()]
    assert post.call_args.kwargs["headers"] == {"X-Internal-Service-Token": "token-for-acme"}


def test_no_rows_are_still_sent_on_the_text_path_so_that_earlier_ones_are_replaced(client) -> None:
    with _answering("post", httpx.Response(200, json={"saved": 0})) as post:
        client.persist_chunks("doc-1", "acme", "run-1", [])

    assert post.call_args.kwargs["json"] == []


def test_a_shard_names_the_run_and_is_sent_also_when_it_is_empty(client) -> None:
    with _answering("post", httpx.Response(200, json={"saved": 1})) as post:
        client.append_chunks("doc-1", "acme", "run-1", [CHUNK])
        client.append_chunks("doc-1", "acme", "run-1", [])

    assert [c.kwargs["params"] for c in post.call_args_list] == [{"attemptId": "run-1"}] * 2
    assert [c.kwargs["json"] for c in post.call_args_list] == [[CHUNK.to_dict()], []]
    assert post.call_args.args == ("http://document-service/internal/documents/doc-1/chunks/append",)


@pytest.mark.parametrize("write", ["persist_chunks", "append_chunks"])
def test_a_refused_run_is_told_apart_from_a_failure(client, write) -> None:
    with _answering("post", SUPERSEDED):
        with pytest.raises(SupersededRunError) as refused:
            getattr(client, write)("doc-1", "acme", "run-1", [CHUNK])
    assert (refused.value.document_id, refused.value.attempt_id) == ("doc-1", "run-1")


@pytest.mark.parametrize(
    "response",
    [
        httpx.Response(409, json={"code": "DOCUMENT_CONFLICT"}),
        httpx.Response(409, text="conflict"),
        httpx.Response(409, json=["INGEST_RUN_SUPERSEDED"]),
        httpx.Response(500, json={"code": "INGEST_RUN_SUPERSEDED"}),
        httpx.Response(404),
    ],
)
def test_any_other_error_status_is_a_failure_to_retry_not_a_refused_run(client, response) -> None:
    with _answering("post", response):
        with pytest.raises(httpx.HTTPStatusError):
            client.persist_chunks("doc-1", "acme", "run-1", [CHUNK])
    with _answering("get", response):
        with pytest.raises(httpx.HTTPStatusError):
            client.run_is_current("doc-1", "acme", "run-1")


def test_asking_whether_a_run_is_current(client) -> None:
    with _answering("get", httpx.Response(204)) as get:
        assert client.run_is_current("doc-1", "acme", "run-1") is True
    assert get.call_args.args == ("http://document-service/internal/documents/doc-1/ingest-runs/run-1",)

    with _answering("get", SUPERSEDED):
        assert client.run_is_current("doc-1", "acme", "run-1") is False


def test_a_refusal_survives_the_way_back_from_a_worker() -> None:
    import pickle

    back = pickle.loads(pickle.dumps(SupersededRunError("doc-1", "run-1")))

    assert (back.document_id, back.attempt_id) == ("doc-1", "run-1")


CHECKPOINT_URL = "http://document-service/internal/documents/doc-1/ingest-runs/run-1/checkpoint"


def test_a_checkpoint_is_saved_for_the_run_with_its_domain(client) -> None:
    with _answering("put", httpx.Response(204)) as put:
        client.save_checkpoint("doc-1", "acme", "run-1", IngestCheckpoint(49, 120, 300, "legal"))

    assert put.call_args.args == (CHECKPOINT_URL,)
    assert put.call_args.kwargs["json"] == {
        "lastCompletedPage": 49, "chunkCount": 120, "totalPages": 300, "domain": "legal",
    }
    assert put.call_args.kwargs["headers"] == {"X-Internal-Service-Token": "token-for-acme"}


def test_the_run_reads_back_its_checkpoint(client) -> None:
    body = {"lastCompletedPage": 49, "chunkCount": 120, "totalPages": 300, "domain": None}
    with _answering("get", httpx.Response(200, json=body)) as get:
        checkpoint = client.load_checkpoint("doc-1", "acme", "run-1")
    assert checkpoint == IngestCheckpoint(49, 120, 300, None)
    assert get.call_args.args == (CHECKPOINT_URL,)


def test_a_run_that_saved_no_checkpoint_reads_none(client) -> None:
    with _answering("get", httpx.Response(404, json={"code": "CHECKPOINT_NOT_FOUND"})):
        assert client.load_checkpoint("doc-1", "acme", "run-1") is None


def test_a_404_without_the_code_is_an_error_not_a_missing_checkpoint(client) -> None:
    with _answering("get", httpx.Response(404, text="no route")):
        with pytest.raises(httpx.HTTPStatusError):
            client.load_checkpoint("doc-1", "acme", "run-1")


@pytest.mark.parametrize("method", ["put", "get"])
def test_a_refused_run_is_told_apart_when_it_saves_or_reads_its_checkpoint(client, method) -> None:
    with _answering(method, SUPERSEDED):
        with pytest.raises(SupersededRunError):
            if method == "put":
                client.save_checkpoint("doc-1", "acme", "run-1", IngestCheckpoint(0, 1, 3))
            else:
                client.load_checkpoint("doc-1", "acme", "run-1")
