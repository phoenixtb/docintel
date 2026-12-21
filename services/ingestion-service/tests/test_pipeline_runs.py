"""
The sharded PDF path as one ingestion run: ids and positions per run, every shard's rows
named for the run, a refused run stops, and only the same run resumes from its checkpoint,
with the domain it classified. Conversion, chunking, embedding and document-service are
stand-ins; ChunkIdentity, the enricher and the shard loop are the real ones.
"""

from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import httpx
import pytest

from src import pipeline
from src.document_client import IngestCheckpoint, SupersededRunError
from src.pipeline import ChunkIdentity, MetadataEnricher, chunk_id

CFG = SimpleNamespace(docling_shard_pages=2, ingestion_use_page_routing=False)


class _Converter:
    def convert(self, path, page_range):
        return SimpleNamespace(document=SimpleNamespace(pages=page_range, export_to_markdown=lambda: "text"))


class _Chunker:
    """One chunk per page, the same text in every document."""

    def chunk(self, dl_doc):
        first, last = dl_doc.pages
        return [SimpleNamespace(text=f"page {page}") for page in range(first, last + 1)]

    def serialize(self, raw):
        return raw.text


class _NoChunks(_Chunker):
    def chunk(self, dl_doc):
        return []


class _Pipeline:
    """Enricher and identity for real; what would be embedded and written is kept in `points`."""

    def __init__(self):
        self.points = []

    def run(self, inputs, include_outputs_from):
        docs = MetadataEnricher().run(**inputs["enricher"])["documents"]
        docs = ChunkIdentity().run(documents=docs, **inputs["identity"])["documents"]
        self.points.extend(docs)
        return {"embedder": {"documents": docs}}


class _Rows:
    """
    document-service's chunk and checkpoint endpoints: records the appends and the saved
    checkpoints, returns a document's checkpoint only to the run that saved it, as
    document-service does, and refuses or breaks on request.
    """

    def __init__(self):
        self.appends = []
        self.fail_on: dict[int, Exception] = {}
        self.saved: list[IngestCheckpoint] = []
        self.checkpoints: dict[str, tuple[str, IngestCheckpoint]] = {}
        self.save_fails: Exception | None = None
        self.load_fails: Exception | None = None

    def save_checkpoint(self, document_id, tenant_id, attempt_id, checkpoint):
        if self.save_fails:
            raise self.save_fails
        self.saved.append(checkpoint)
        self.checkpoints[document_id] = (attempt_id, checkpoint)

    def load_checkpoint(self, document_id, tenant_id, attempt_id):
        if self.load_fails:
            raise self.load_fails
        run, checkpoint = self.checkpoints.get(document_id, (None, None))
        return checkpoint if run == attempt_id else None

    def append_chunks(self, document_id, tenant_id, attempt_id, chunks):
        call = len(self.appends) + 1
        self.appends.append(SimpleNamespace(
            document_id=document_id, attempt_id=attempt_id,
            ids=[c.chunk_id for c in chunks], indexes=[c.chunk_index for c in chunks],
            contents=[c.content for c in chunks],
        ))
        if call in self.fail_on:
            raise self.fail_on[call]


@pytest.fixture
def sharded():
    """run(document, attempt) drives _run_pdf_sharded over a three-page PDF in shards of two pages."""
    rows, vectors = _Rows(), _Pipeline()
    env = SimpleNamespace(rows=rows, vectors=vectors, chunker=_Chunker)

    def run(document_id="doc-1", attempt_id="run-1", domain_hint="contracts"):
        with (
            patch("src.pdf_probe.probe_pdf", return_value=SimpleNamespace(page_count=3, strategy="digital")),
            patch("src.pipeline._build_raw_docling_converter", return_value=_Converter()),
            patch("src.pipeline._get_pdf_ingestion_pipeline", return_value=vectors),
            patch("src.pipeline._publish_progress_sync"),
            patch("src.document_client.DocumentServiceClient", return_value=rows),
            patch("docling.chunking.HybridChunker", env.chunker),
        ):
            return pipeline.run_ingestion(
                [Path("contract.pdf")], document_id, "acme", "contract.pdf", domain_hint, None, CFG, None,
                attempt_id=attempt_id,
            )

    env.run = run
    return env


def test_every_chunk_gets_the_id_and_position_of_its_place_in_the_run(sharded) -> None:
    result = sharded.run()

    assert [p.id for p in sharded.vectors.points] == [chunk_id("doc-1", "run-1", i) for i in range(3)]
    assert [(p.meta["chunk_index"], p.meta["attempt_id"], p.meta["document_id"]) for p in sharded.vectors.points] == [
        (0, "run-1", "doc-1"), (1, "run-1", "doc-1"), (2, "run-1", "doc-1"),
    ]
    # The rows carry the ids of the points.
    assert [a.ids for a in sharded.rows.appends] == [
        [chunk_id("doc-1", "run-1", 0), chunk_id("doc-1", "run-1", 1)], [chunk_id("doc-1", "run-1", 2)],
    ]
    assert [a.indexes for a in sharded.rows.appends] == [[0, 1], [2]]
    assert (result["chunk_count"], result["chunks"]) == (3, None)


def test_two_documents_with_the_same_pages_and_two_runs_of_one_get_different_ids(sharded) -> None:
    sharded.run("doc-1", "run-1")
    sharded.run("doc-2", "run-1")
    sharded.run("doc-1", "run-2")

    assert len({p.id for p in sharded.vectors.points}) == 9
    assert len({p.content for p in sharded.vectors.points}) == 3


def test_a_run_refused_at_a_shard_stops_there(sharded) -> None:
    sharded.rows.fail_on[2] = SupersededRunError("doc-1", "run-1")

    with pytest.raises(SupersededRunError):
        sharded.run()

    assert len(sharded.rows.appends) == 2
    assert len(sharded.rows.saved) == 1, "no checkpoint after the refused shard"


def test_each_finished_shard_saves_the_pages_and_chunks_written_so_far(sharded) -> None:
    sharded.run()

    # The hint "contracts" is given again on every delivery: only a classified domain is kept.
    assert sharded.rows.saved == [IngestCheckpoint(1, 2, 3, None), IngestCheckpoint(2, 3, 3, None)]
    # Removed by document-service with the outcome, not by the run: a delivery that stops
    # before the outcome is recorded continues after the last shard.
    assert "doc-1" in sharded.rows.checkpoints


def test_the_same_run_delivered_again_continues_after_its_last_finished_shard(sharded) -> None:
    sharded.rows.fail_on[2] = ConnectionError("document-service down")
    with pytest.raises(ConnectionError):
        sharded.run()

    result = sharded.run()

    resumed = sharded.rows.appends[2]
    assert (resumed.indexes, resumed.contents) == ([2], ["page 3"])
    assert resumed.ids == [chunk_id("doc-1", "run-1", 2)]
    assert len(sharded.rows.appends) == 3
    assert result["chunk_count"] == 3


def test_a_delivery_that_finds_every_page_written_still_removes_other_runs_rows(sharded) -> None:
    # The earlier delivery saved its last shard and stopped before reporting.
    sharded.rows.checkpoints["doc-1"] = ("run-1", IngestCheckpoint(2, 3, 3, "contracts"))

    result = sharded.run()

    assert [(a.attempt_id, a.ids) for a in sharded.rows.appends] == [("run-1", [])]
    assert result["chunk_count"] == 3


def test_a_resumed_run_labels_the_pages_left_with_the_domain_it_classified_before(sharded) -> None:
    sharded.rows.fail_on[2] = ConnectionError("document-service down")
    with patch("src.pipeline._classify_domain", return_value="legal"), pytest.raises(ConnectionError):
        sharded.run(domain_hint="auto")

    with patch("src.pipeline._classify_domain", return_value="general") as classify:
        sharded.run(domain_hint="auto")

    classify.assert_not_called()
    assert [p.meta["domain"] for p in sharded.vectors.points][-1] == "legal"
    assert sharded.rows.saved[-1] == IngestCheckpoint(2, 3, 3, "legal")


def test_a_run_whose_checkpoint_cannot_be_read_starts_at_page_one(sharded) -> None:
    sharded.rows.checkpoints["doc-1"] = ("run-1", IngestCheckpoint(1, 2, 3, "contracts"))
    sharded.rows.load_fails = httpx.ConnectTimeout("document-service slow")

    sharded.run()

    assert [a.indexes for a in sharded.rows.appends] == [[0, 1], [2]]


def test_a_checkpoint_document_service_answers_in_another_form_is_not_continued(sharded) -> None:
    sharded.rows.load_fails = KeyError("lastCompletedPage")

    sharded.run()

    assert [a.indexes for a in sharded.rows.appends] == [[0, 1], [2]]


def test_a_checkpoint_for_another_page_count_is_not_continued(sharded) -> None:
    sharded.rows.checkpoints["doc-1"] = ("run-1", IngestCheckpoint(1, 2, 300, "contracts"))

    sharded.run()

    assert [a.indexes for a in sharded.rows.appends] == [[0, 1], [2]]


def test_a_checkpoint_that_cannot_be_saved_does_not_stop_the_run(sharded) -> None:
    sharded.rows.save_fails = httpx.HTTPStatusError(
        "503", request=httpx.Request("PUT", "http://document-service"), response=httpx.Response(503),
    )

    result = sharded.run()

    assert (len(sharded.rows.appends), result["chunk_count"]) == (2, 3)


def test_a_run_refused_when_it_saves_or_reads_its_checkpoint_stops(sharded) -> None:
    sharded.rows.save_fails = SupersededRunError("doc-1", "run-1")
    with pytest.raises(SupersededRunError):
        sharded.run()
    assert len(sharded.rows.appends) == 1

    sharded.rows.load_fails = SupersededRunError("doc-1", "run-1")
    with pytest.raises(SupersededRunError):
        sharded.run()
    assert len(sharded.rows.appends) == 1, "nothing is written by a run refused before its first shard"


def test_another_run_of_the_document_starts_at_page_one_whatever_an_earlier_run_reached(sharded) -> None:
    sharded.rows.fail_on[2] = ConnectionError("document-service down")
    with pytest.raises(ConnectionError):
        sharded.run("doc-1", "run-1")

    sharded.run("doc-1", "run-2")

    of_run_2 = [a for a in sharded.rows.appends if a.attempt_id == "run-2"]
    assert [a.indexes for a in of_run_2] == [[0, 1], [2]]
    assert of_run_2[0].contents == ["page 1", "page 2"]


def test_a_pdf_that_yields_no_chunk_still_sends_one_write_so_that_the_rows_of_earlier_runs_go(sharded) -> None:
    sharded.chunker = _NoChunks

    result = sharded.run()

    assert [(a.attempt_id, a.ids) for a in sharded.rows.appends] == [("run-1", [])]
    assert result["chunk_count"] == 0


def test_a_run_refused_at_that_one_write_is_stopped_like_at_any_other(sharded) -> None:
    sharded.chunker = _NoChunks
    sharded.rows.fail_on[1] = SupersededRunError("doc-1", "run-1")

    with pytest.raises(SupersededRunError):
        sharded.run()

    assert len(sharded.rows.appends) == 1
