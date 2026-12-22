"""
The index read (index_snapshot.py, against a stub transport) and the parsing section of the
report (parsing_report.py). No services.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import httpx
import pytest

sys.path.insert(0, str(Path(__file__).parent))

import index_snapshot  # noqa: E402
import parsing_report  # noqa: E402
from evidence import Check, Chunk  # noqa: E402
from hard_pages import Document  # noqa: E402


def point(chunk_id: str, content: str, filename: str = "a.txt", **meta) -> dict:
    return {"id": f"p-{chunk_id}", "payload": {"id": chunk_id, "content": content,
                                               "meta": {"document_id": "d1", "filename": filename, **meta}}}


def test_the_index_is_read_page_by_page_with_the_key_and_without_vectors(monkeypatch) -> None:
    monkeypatch.setenv("QDRANT_API_KEY", "k-test")
    pages = {None: ([point("c1", "one", chunk_index=0)], 7), 7: ([point("c2", "two", split_id=3, page=2,
                                                                         extraction_path="vlm")], None)}
    seen: list[dict] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        seen.append({"path": request.url.path, "key": request.headers.get("api-key"), **body})
        points, nxt = pages[body.get("offset")]
        return httpx.Response(200, json={"result": {"points": points, "next_page_offset": nxt}})

    chunks = index_snapshot.read("e2e", url="http://qdrant", transport=httpx.MockTransport(handler))

    assert [c.id for c in chunks] == ["c1", "c2"]
    assert chunks[1] == Chunk("c2", "d1", "a.txt", 3, 2, "vlm", "two")
    assert {s["path"] for s in seen} == {"/collections/documents_e2e/points/scroll"}
    assert all(s["key"] == "k-test" and s["with_vector"] is False for s in seen)


def test_an_index_that_cannot_be_read_raises_rather_than_reading_as_empty(monkeypatch) -> None:
    monkeypatch.setenv("QDRANT_API_KEY", "k-test")
    transport = httpx.MockTransport(lambda request: httpx.Response(404, json={"status": "not found"}))
    with pytest.raises(RuntimeError, match="documents_e2e"):
        index_snapshot.read("e2e", url="http://qdrant", transport=transport)


def query(question: str, sources: list[dict], spans: list[str] | None, relevant: list[str], error: str | None = None,
          **tags) -> dict:
    return {
        "question": question, "relevant_docs": relevant, "evidence": spans, **tags,
        "result": {"sources": sources, "error": error},
        "quality_metrics": {"retrieval": {"hit_at_k": bool(sources)}, "generation": {}},
    }


CHUNKS = [
    Chunk("c1", "d1", "policy.txt", 0, None, None, "Leave must be approved in writing by the manager."),
    Chunk("c2", "d2", "hard-table.pdf", 0, 1, "layout", "Part KX-4473 | 285 units"),
]
TABLE = Document("hard-table.pdf", "pdf", "table", b"%PDF", content_type="application/pdf",
                 checks=(Check("present", "KX-4473"), Check("near", "KX-4473", "285"), Check("present", "ZQ-9")),
                 questions=())


def report_of(*queries: dict) -> dict:
    return {"suites": [{"name": "Golden", "queries": list(queries)}]}


def test_evidence_is_attached_to_labelled_questions_only_and_judged_on_the_full_chunk() -> None:
    found = query("leave?", [{"chunk_id": "c1", "filename": "policy.txt", "content": "Leave must"}],
                  ["approved in writing by the manager"], ["policy"], set="golden", file_type="txt", element="prose")
    unlabelled = query("hello?", [], None, [])
    failed = query("broken?", [], ["anything at all here"], ["policy"], error="timeout")
    report = report_of(found, unlabelled, failed)

    parsing_report.attach(report, CHUNKS, [TABLE])

    assert found["quality_metrics"]["evidence"] == {"hit": True, "rank": 1, "at_budget": True, "preserved": True}
    assert "evidence" not in unlabelled["quality_metrics"]
    assert "evidence" not in failed["quality_metrics"]
    assert report["slices"]["questions"]["all"]["evidence_hit"]["mean"] == 1.0
    assert set(report["slices"]["questions"]) >= {"all", "set=golden", "file_type=txt", "element=prose"}


def test_each_hard_page_document_gets_its_checks_and_chunk_statistics() -> None:
    report = report_of()
    parsing_report.attach(report, CHUNKS, [TABLE])

    page = report["hard_pages"]["hard-table.pdf"]
    assert [r["passed"] for r in page["checks"]] == [True, True, False]
    assert page["chunks"] == 1 and page["file_type"] == "pdf" and page["element"] == "table"
    assert report["slices"]["checks"]["element=table"]["passed"]["mean"] == 0.667


def test_the_markdown_names_failed_checks_and_evidence_lost_in_ingestion() -> None:
    lost = query("lost?", [{"chunk_id": "c1", "filename": "policy.txt"}], ["a sentence the index never kept"],
                 ["policy"], set="golden")
    report = report_of(lost)
    parsing_report.attach(report, CHUNKS, [TABLE])

    text = "\n".join(parsing_report.markdown(report))

    assert "## Evidence and parsing" in text
    assert "- hard-table.pdf: has 'ZQ-9'" in text
    assert "- Golden :: lost? (not in the index: lost in ingestion)" in text


def test_a_report_without_parsing_has_no_markdown_section() -> None:
    assert parsing_report.markdown(report_of()) == []


def test_chunks_of_documents_being_deleted_are_left_out_of_the_evidence(monkeypatch) -> None:
    import run_tests

    stale = Chunk("c9", "old", "policy.txt", 0, None, None, "Leave must be approved in writing by the manager.")
    monkeypatch.setattr(index_snapshot, "read", lambda tenant_id: [*CHUNKS, stale])
    monkeypatch.setattr(run_tests, "live_document_ids", lambda base, tenant, token: {"d1", "d2"})

    assert run_tests.read_index("http://gw", "e2e", None) == CHUNKS


def test_an_unreadable_index_leaves_the_evidence_unmeasured(monkeypatch) -> None:
    import run_tests

    def refuse(tenant_id):
        raise RuntimeError("could not read collection documents_e2e: HTTP 401")

    monkeypatch.setattr(index_snapshot, "read", refuse)
    assert run_tests.read_index("http://gw", "e2e", None) is None


def test_questions_are_sliced_by_the_set_their_suite_belongs_to() -> None:
    import run_tests

    assert run_tests._question_set({"name": "Golden: technical"}) == "golden"
    assert run_tests._question_set({"name": "Follow-ups: HR"}) == "follow-up"
    assert run_tests._question_set({"name": "Hard pages", "set": "hard"}) == "hard"


class Response:
    def __init__(self, status: int, body: dict) -> None:
        self.status_code, self._body, self.text = status, body, json.dumps(body)

    def json(self) -> dict:
        return self._body


def test_the_wait_returns_failed_documents_with_the_finished_ones(monkeypatch) -> None:
    import run_tests

    statuses = {"a": "COMPLETED", "b": "FAILED"}
    monkeypatch.setattr(run_tests.httpx, "get", lambda url, **kw: Response(200, {"status": statuses[url[-1]]}))
    assert run_tests.wait_for_documents("http://gw", "e2e", lambda: None, {"a.pdf": "a", "b.pdf": "b"}) == {
        "a.pdf": "COMPLETED", "b.pdf": "FAILED"}


def test_the_wait_stops_at_once_when_a_document_is_refused_or_gone(monkeypatch) -> None:
    import run_tests

    monkeypatch.setattr(run_tests.httpx, "get", lambda url, **kw: Response(404, {"code": "NOT_FOUND"}))
    with pytest.raises(SystemExit):
        run_tests.wait_for_documents("http://gw", "e2e", lambda: None, {"a.pdf": "a"}, timeout_s=3600)


def test_the_document_list_leaves_out_deletions_and_reads_as_unknown_when_unreachable(monkeypatch) -> None:
    import run_tests

    page = {"content": [{"id": "d1", "status": "COMPLETED"}, {"id": "d2", "status": "DELETING"}], "last": True}
    monkeypatch.setattr(run_tests.httpx, "get", lambda url, **kw: Response(200, page))
    assert run_tests.live_document_ids("http://gw", "e2e", None) == {"d1"}

    def unreachable(url, **kw):
        raise httpx.ConnectError("refused")

    monkeypatch.setattr(run_tests.httpx, "get", unreachable)
    assert run_tests.live_document_ids("http://gw", "e2e", None) is None


@pytest.mark.parametrize("argv", [
    ["--retrieval-only", "--compare-baseline", "--no-setup"],
    ["--retrieval-only", "--update-baseline", "--private-hard-pages", "manifest.yaml"],
], ids=["baseline-without-setup", "private-run-onto-the-committed-baseline"])
def test_a_run_that_cannot_describe_the_baseline_is_refused_before_it_starts(monkeypatch, argv) -> None:
    import run_tests

    monkeypatch.chdir(Path(__file__).parent)
    monkeypatch.setattr(sys, "argv", ["run_tests.py", *argv])
    with pytest.raises(SystemExit) as stopped:
        run_tests.main()
    assert stopped.value.code == 2


def test_phrases_with_no_named_document_leave_preservation_unmeasured() -> None:
    hr = query("report?", [{"chunk_id": "c1", "filename": "policy.txt"}], ["approved in writing"], [])
    report = report_of(hr)
    parsing_report.attach(report, CHUNKS, [])
    assert hr["quality_metrics"]["evidence"]["preserved"] is None
    assert "lost in ingestion" not in "\n".join(parsing_report.markdown(report))
