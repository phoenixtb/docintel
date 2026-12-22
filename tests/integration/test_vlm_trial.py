"""vlm_trial.py: rendering, scoring and the prompt it shares with ingestion-service. No model needed."""

import ast
from pathlib import Path

import hard_pages
import vlm_trial

INGESTION_VLM = Path(__file__).parents[2] / "services/ingestion-service/src/extractors/vlm.py"


def _ingestion_prompt() -> str:
    tree = ast.parse(INGESTION_VLM.read_text())
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", "") == "_EXTRACTION_PROMPT" for t in node.targets):
            return ast.literal_eval(node.value)
    raise AssertionError("_EXTRACTION_PROMPT not found")


def test_the_docintel_prompt_is_the_one_ingestion_service_sends():
    assert vlm_trial.PROMPTS["docintel"] == _ingestion_prompt()


def test_every_page_of_a_pdf_is_rendered():
    pages = vlm_trial.render_pages(hard_pages.table_multipage().content)
    assert len(pages) == 2
    assert all(page.startswith(b"\x89PNG") for page in pages)


def test_doctags_are_read_as_text():
    doctags = "<doctag><otsl><loc_12><fcel>Grader MP-7<fcel>4938<nl></otsl></doctag>"
    assert vlm_trial.plain(doctags).split() == ["Grader", "MP-7", "4938"]


def _reader(rows):
    """A model that reads the table's rows back."""
    text = "\n".join(" | ".join(row) for row in rows)
    return lambda png: (text, 1.5, 40)


def test_a_model_that_reads_every_row_passes_every_check_and_invents_nothing():
    document = hard_pages.table_simple()
    known = vlm_trial.known_numbers([document], builtin=True)
    report = vlm_trial.run([document], _reader(hard_pages.OUTPUT_ROWS), known, log=lambda _: None)

    result = report["documents"][0]
    assert result["checks_failed"] == []
    assert result["evidence_missing"] == []
    assert result["invented_numbers"] == []
    assert report["summary"]["pages"] == 1
    assert report["summary"]["median_s"] == 1.5


def test_a_misread_number_fails_its_check_and_is_counted_as_not_in_the_source():
    document = hard_pages.table_simple()
    rows = [("Tomrel pump", "2967", "3248", "6833", "3592") if r[0] == "Tomrel pump" else r
            for r in hard_pages.OUTPUT_ROWS]
    known = vlm_trial.known_numbers([document], builtin=True)
    result = vlm_trial.run([document], _reader(rows), known, log=lambda _: None)["documents"][0]

    assert any("Tomrel pump" in failure for failure in result["checks_failed"])
    assert result["invented_numbers"] == ["6833"]


def test_numbers_written_with_a_thousands_comma_match_the_source_without_it():
    assert vlm_trial.invented_numbers("4,938 litres", {"4938"}) == []
