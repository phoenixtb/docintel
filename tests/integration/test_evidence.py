"""Evidence metrics (evidence.py): pure functions, no services."""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from evidence import (  # noqa: E402
    NEAR_CHARS,
    Check,
    Chunk,
    bootstrap,
    document_stats,
    holds,
    normalise,
    preserved,
    question_evidence,
    run_check,
    slices,
    texts_by_file,
)


def chunk(id: str, content: str, filename: str = "a.pdf", order: int = 0, page: int | None = None,
          path: str | None = None) -> Chunk:
    return Chunk(id, "doc", filename, order, page, path, content)


def source(chunk_id: str, filename: str = "a.pdf", preview: str = "") -> dict:
    return {"chunk_id": chunk_id, "filename": filename, "content": preview}


def test_normalising_ignores_case_spacing_dashes_quotes_and_hyphenation_at_line_ends() -> None:
    assert normalise("The  Supplier\u2019s  fee \u2013 paid\nmonth-\n ly") == "the supplier's fee - paid monthly"
    assert holds("A   claim above 2,875\u00a0euros", "claim ABOVE 2,875 euros")
    assert not holds("anything", "   ")


def test_evidence_is_judged_on_the_full_chunk_not_the_preview_a_source_carries() -> None:
    chunks = {"c1": chunk("c1", "x " * 700 + "the fee is 400 euros")}
    result = question_evidence([source("c1", preview="x " * 300)], chunks, ["fee is 400 euros"])
    assert result == {"hit": True, "rank": 1, "at_budget": True}


def test_a_source_the_index_does_not_have_is_judged_on_its_preview() -> None:
    assert question_evidence([source("gone", preview="the fee is 400 euros")], {}, ["fee is 400"])["hit"]


def test_evidence_counts_only_in_the_documents_the_question_names() -> None:
    chunks = {"c1": chunk("c1", "road salt 5348", "other.csv"), "c2": chunk("c2", "road salt 5348", "asked.docx")}
    sources = [source("c1", "other.csv"), source("c2", "asked.docx")]
    assert question_evidence(sources, chunks, ["5348"], ["asked"]) == {"hit": True, "rank": 2, "at_budget": True}
    assert not question_evidence(sources[:1], chunks, ["5348"], ["asked"])["hit"]


def test_evidence_past_the_word_budget_is_a_hit_but_not_within_the_budget() -> None:
    chunks = {"c1": chunk("c1", "filler " * 30), "c2": chunk("c2", "filler " * 5 + "fee is 400 euros")}
    result = question_evidence([source("c1"), source("c2")], chunks, ["fee is 400 euros"], budget_words=32)
    assert result == {"hit": True, "rank": 2, "at_budget": False}
    assert question_evidence([source("c1"), source("c2")], chunks, ["fee is 400 euros"], budget_words=40)["at_budget"]


def test_evidence_beyond_the_top_k_is_a_miss() -> None:
    chunks = {f"c{i}": chunk(f"c{i}", "nothing") for i in range(5)} | {"c5": chunk("c5", "fee is 400")}
    assert question_evidence([source(f"c{i}") for i in range(6)], chunks, ["fee is 400"], k=5)["rank"] is None


def test_evidence_is_preserved_when_a_chunk_of_a_named_document_holds_it() -> None:
    by_file = texts_by_file([chunk("1", "Road salt 5348", "asked.docx"), chunk("2", "Fee 400", "other.pdf")])
    assert preserved(["road  SALT 5348"], ["asked"], by_file)
    assert not preserved(["Fee 400"], ["asked"], by_file)
    assert preserved(["Fee 400"], [], by_file)


def test_a_present_check_passes_when_a_chunk_holds_the_text() -> None:
    assert run_check(Check("present", "VERMAK green"), [chunk("1", "painted in vermak  green")])
    assert not run_check(Check("present", "VERMAK green"), [chunk("1", "painted green")])


def test_an_absent_check_needs_chunks_without_the_text() -> None:
    assert run_check(Check("absent", "Revision 7"), [chunk("1", "body text")])
    assert not run_check(Check("absent", "Revision 7"), [chunk("1", "Draft - Revision 7 - body")])
    assert not run_check(Check("absent", "Revision 7"), []), "nothing ingested is no proof of removal"


def test_an_order_check_follows_the_chunks_in_document_order() -> None:
    chunks = [chunk("2", "second sentence", order=2), chunk("1", "first sentence", order=1)]
    assert run_check(Check("order", "first sentence", "second sentence"), chunks)
    assert not run_check(Check("order", "second sentence", "first sentence"), chunks)
    assert not run_check(Check("order", "first sentence", "missing"), chunks)


def test_a_near_check_needs_both_texts_close_together_in_one_chunk() -> None:
    assert run_check(Check("near", "Tomrel pump", "6283"), [chunk("1", "| Tomrel pump | 2967 | 3248 | 6283 |")])
    far = "Tomrel pump " + "x" * (NEAR_CHARS + 10) + " 6283"
    assert not run_check(Check("near", "Tomrel pump", "6283"), [chunk("1", far)])
    assert not run_check(Check("near", "Tomrel pump", "6283"), [chunk("1", "Tomrel pump"), chunk("2", "6283")])


def test_document_stats_count_pages_read_by_ocr_or_the_vision_model() -> None:
    chunks = [chunk("1", "a b c", page=1, path="layout"), chunk("2", "a b", page=2, path="vlm"),
              chunk("3", "a", page=2, path="vlm"), chunk("4", "a b c d", page=3, path="tesseract")]
    assert document_stats(chunks) == {"chunks": 4, "mean_words": 2.5, "pages": 3, "escalated_pages": 2,
                                      "escalation_rate": 0.667}
    assert document_stats([chunk("1", "a")])["escalation_rate"] is None


def test_the_bootstrap_interval_is_the_same_for_the_same_values_and_holds_the_mean() -> None:
    values = [1.0] * 7 + [0.0] * 3
    first, second = bootstrap(values), bootstrap(values)
    assert first == second
    assert first["low"] <= first["mean"] == 0.7 <= first["high"] and first["n"] == 10
    assert bootstrap([1.0, 1.0]) == {"mean": 1.0, "low": 1.0, "high": 1.0, "n": 2}
    assert bootstrap([])["mean"] is None


def test_slices_summarise_each_field_overall_and_per_tag_value() -> None:
    rows = [{"file_type": "pdf", "element": "table", "hit": True}, {"file_type": "pdf", "element": "prose", "hit": False},
            {"file_type": "txt", "element": "prose", "hit": True}, {"file_type": "txt", "element": "prose", "hit": None}]
    summary = slices(rows, ["hit"], ["file_type", "element"])
    assert summary["all"]["hit"]["n"] == 3
    assert summary["file_type=pdf"]["hit"]["mean"] == 0.5
    assert summary["element=table"]["hit"]["mean"] == 1.0
    assert set(summary) == {"all", "file_type=pdf", "file_type=txt", "element=prose", "element=table"}


def test_a_number_stands_as_a_whole_number_and_not_inside_a_longer_one() -> None:
    assert not holds("Grader MP-7 45924938 units", "4938")
    assert not holds("rate 4938.5 per day", "4938")
    assert not holds("total due 14,275.00", "4,275.00")
    assert not holds("population 4,938", "938")
    assert not holds("population 4,938", "4")
    assert holds("total due 4,275.00 by May", "4,275.00")
    assert holds("Copperdale,Road salt,4523,6892", "6892")
    assert holds("Copperdale,Road salt,4523,6892", "4523")
    assert holds("| Grader MP-7 | 4938 |", "4938")
    assert holds("It is strictly prohibited", "strictly prohib")


def test_cells_run_together_do_not_pass_a_near_check() -> None:
    merged = [chunk("c1", "Grader MP-7 45924938")]
    assert not run_check(Check("near", "Grader MP-7", "4938"), merged)
    assert run_check(Check("near", "Grader MP-7", "4938"), [chunk("c1", "Grader MP-7 | 4592 | 4938")])


def test_evidence_split_by_a_line_end_hyphen_is_found_within_the_budget_too() -> None:
    found = question_evidence([source("c1")], {"c1": chunk("c1", "The fee is paid month-\nly in arrears.")},
                              ["paid monthly in arrears"])
    assert found == {"hit": True, "rank": 1, "at_budget": True}
