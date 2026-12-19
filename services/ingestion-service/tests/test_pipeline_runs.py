"""
The sharded PDF path as one ingestion run: ids and positions per run, every shard's rows
named for the run, a refused run stops, and only the same run resumes from a checkpoint.
Conversion, chunking, embedding and document-service are stand-ins; ChunkIdentity, the
enricher and the shard loop are the real ones.
"""

from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import pytest

from src import pipeline
from src.document_client import SupersededRunError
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
    """document-service's chunk endpoint: records the appends, refuses or breaks on request."""

    def __init__(self):
        self.appends = []
        self.fail_on: dict[int, Exception] = {}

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

    def run(document_id="doc-1", attempt_id="run-1"):
        with (
            patch("src.pdf_probe.probe_pdf", return_value=SimpleNamespace(page_count=3, strategy="digital")),
            patch("src.pipeline._build_raw_docling_converter", return_value=_Converter()),
            patch("src.pipeline._get_pdf_ingestion_pipeline", return_value=vectors),
            patch("src.pipeline._publish_progress_sync"),
            patch("src.document_client.DocumentServiceClient", return_value=rows),
            patch("docling.chunking.HybridChunker", env.chunker),
        ):
            return pipeline.run_ingestion(
                [Path("contract.pdf")], document_id, "acme", "contract.pdf", "contracts", None, CFG, None,
                attempt_id=attempt_id,
            )

    env.run = run
    pipeline._checkpoint_cache.clear()
    yield env
    pipeline._checkpoint_cache.clear()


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
    assert pipeline._checkpoint_cache == {}, "the checkpoint of the first shard is dropped: the run is never continued"


def test_the_same_run_delivered_again_continues_after_its_last_finished_shard(sharded) -> None:
    sharded.rows.fail_on[2] = ConnectionError("document-service down")
    with pytest.raises(ConnectionError):
        sharded.run()

    sharded.run()

    resumed = sharded.rows.appends[2]
    assert (resumed.indexes, resumed.contents) == ([2], ["page 3"])
    assert len(sharded.rows.appends) == 3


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

    assert pipeline._checkpoint_cache == {}
