"""
The hard-page set (hard_pages.py): every fact a question or a check asks for is in its
document where the document type puts it: in a PDF's text layer, only in the pixels of a scan
or a chart, across the page break where the test is that break.
"""

from __future__ import annotations

import io
import re
import sys
from pathlib import Path

import pytest
import yaml

sys.path.insert(0, str(Path(__file__).parent))

import hard_pages  # noqa: E402
from evidence import holds  # noqa: E402

DOCUMENTS = hard_pages.documents()
BY_NAME = {d.filename: d for d in DOCUMENTS}


def pages(document: hard_pages.Document) -> list[str]:
    from pypdf import PdfReader

    return [page.extract_text() or "" for page in PdfReader(io.BytesIO(document.content)).pages]


def text_of(document: hard_pages.Document) -> str:
    if document.filename.endswith(".pdf"):
        return "\n".join(pages(document))
    if document.filename.endswith(".docx"):
        from docx import Document as WordDocument

        word = WordDocument(io.BytesIO(document.content))
        cells = [cell.text for table in word.tables for row in table.rows for cell in row.cells]
        return "\n".join([p.text for p in word.paragraphs] + cells)
    if document.filename.endswith(".pptx"):
        from pptx import Presentation

        texts = []
        for slide in Presentation(io.BytesIO(document.content)).slides:
            for shape in slide.shapes:
                if shape.has_text_frame:
                    texts.append(shape.text_frame.text)
                if shape.has_table:
                    texts += [cell.text for row in shape.table.rows for cell in row.cells]
        return "\n".join(texts)
    if document.filename.endswith(".xlsx"):
        from openpyxl import load_workbook

        book = load_workbook(io.BytesIO(document.content))
        return "\n".join(str(cell) for sheet in book for row in sheet.iter_rows(values_only=True)
                         for cell in row if cell is not None)
    return document.content.decode()


def wanted(document: hard_pages.Document) -> list[str]:
    """Every text a question or a check expects ingestion to keep."""
    texts = [span for q in document.questions for span in q.evidence]
    for check in document.checks:
        if check.kind != "absent":
            texts += [check.first] + ([check.second] if check.second else [])
    return texts


def test_documents_and_questions_are_unique_and_every_question_has_evidence() -> None:
    assert len(BY_NAME) == len(DOCUMENTS) == 15
    questions = [q.question for d in DOCUMENTS for q in d.questions]
    assert len(questions) == len(set(questions)) >= 30
    assert all(q.evidence for d in DOCUMENTS for q in d.questions)
    assert all(d.checks for d in DOCUMENTS)


def test_the_stock_tables_of_the_five_formats_have_numbers_of_their_own() -> None:
    # The same table in Word, Markdown, CSV, PowerPoint and Excel: a hit must be in the document asked about.
    tables = [hard_pages.RAVENSBY_ROWS, hard_pages.SALLOWFIELD_ROWS, hard_pages.COPPERDALE_ROWS,
              hard_pages.BRENTMOOR_ROWS, hard_pages.ASHCOMBE_ROWS]
    numbers = [n for rows in tables for _, opening, closing in rows for n in (opening, closing)]
    assert len(numbers) == len(set(numbers)) == 30
    others = {d.filename: text_of(d) for d in DOCUMENTS}
    for document in (BY_NAME["hard-pptx-table.pptx"], BY_NAME["hard-xlsx-table.xlsx"]):
        for q in document.questions:
            for span in q.evidence:
                assert [name for name, text in others.items() if span in text] == [document.filename], span


def test_the_powerpoint_table_is_a_table_on_its_second_slide_and_the_excel_one_on_its_second_sheet() -> None:
    from openpyxl import load_workbook
    from pptx import Presentation

    slides = list(Presentation(io.BytesIO(BY_NAME["hard-pptx-table.pptx"].content)).slides)
    assert [any(shape.has_table for shape in slide.shapes) for slide in slides] == [False, True]
    book = load_workbook(io.BytesIO(BY_NAME["hard-xlsx-table.xlsx"].content))
    assert book.sheetnames == ["Notes", "Ashcombe stock"]
    assert next(book["Ashcombe stock"].iter_rows(values_only=True)) == hard_pages.STOCK_HEADER


def test_the_same_documents_are_made_every_time() -> None:
    again = {d.filename: d for d in hard_pages.documents()}
    for name, document in BY_NAME.items():
        assert text_of(again[name]) == text_of(document), name
        assert again[name].questions == document.questions and again[name].checks == document.checks


@pytest.mark.parametrize("name", [d.filename for d in DOCUMENTS if d.file_type != "pdf-scan" and d.element != "chart"])
def test_every_fact_asked_for_is_in_the_text_a_parser_reads(name: str) -> None:
    document = BY_NAME[name]
    text = text_of(document)
    if name == "hard-header-footer.pdf":
        # What a parser that drops the running header and footer reads: the test of that document.
        text = "\n".join(line for line in text.splitlines()
                         if not line.startswith((hard_pages.HEADER, hard_pages.FOOTER)))
    for expected in wanted(document):
        assert holds(text, expected), f"{name} does not have {expected!r}"


@pytest.mark.parametrize("name", [d.filename for d in DOCUMENTS if d.file_type == "pdf-scan"])
def test_a_scan_has_no_text_layer(name: str) -> None:
    assert not "".join(pages(BY_NAME[name])).strip()


def test_the_chart_values_are_only_in_its_picture() -> None:
    document = BY_NAME["hard-chart.pdf"]
    text = text_of(document)
    assert "Calder trail" in text
    for _, value in hard_pages.CHART:
        assert value not in text


def test_scan_and_chart_markers_avoid_the_digits_ocr_confuses() -> None:
    for document in DOCUMENTS:
        if document.file_type == "pdf-scan" or document.element == "chart":
            for marker in wanted(document):
                assert not re.search(r"[01]", marker), f"{document.filename}: {marker!r}"


def test_the_multipage_table_asks_about_a_row_past_the_break_under_a_repeated_header() -> None:
    first, second = pages(BY_NAME["hard-table-multipage.pdf"])[:2]
    assert "KX-4473" in second and "KX-4473" not in first
    assert "Unit price" in first and "Unit price" in second
    codes = [code for code, _, _ in hard_pages.PART_ROWS]
    assert len(codes) == len(set(codes))


def test_the_header_and_footer_are_on_every_page_and_a_sentence_crosses_the_break() -> None:
    document = BY_NAME["hard-header-footer.pdf"]
    texts = pages(document)
    assert len(texts) == 4
    assert all(holds(t, hard_pages.HEADER) and holds(t, hard_pages.FOOTER) for t in texts)
    assert not holds(texts[0], hard_pages.ACROSS_BREAK) and not holds(texts[1], hard_pages.ACROSS_BREAK)
    words = hard_pages.ACROSS_BREAK.split()
    assert holds(texts[0], " ".join(words[:3])) and holds(texts[1], " ".join(words[-3:]))


def test_the_two_columns_hold_their_own_paragraphs_on_one_page() -> None:
    assert len(pages(BY_NAME["hard-two-column.pdf"])) == 1


def test_the_suite_judges_each_question_by_its_file_and_its_evidence() -> None:
    suite = hard_pages.suite(hard_pages.SUITE, DOCUMENTS)
    query = next(q for q in suite["queries"] if q["question"].startswith("Who chairs the Halvorn"))
    assert query == {
        "question": "Who chairs the Halvorn audit panel?", "expect_abstention": False,
        "relevant_docs": ["hard-header-footer.pdf"], "evidence": ["chaired by Margit Tesk"],
        "file_type": "pdf", "element": "prose",
    }
    assert suite["metrics_only"] and suite["document_type"] == "all"


def test_a_private_set_is_read_from_its_manifest(tmp_path: Path) -> None:
    (tmp_path / "scans").mkdir()
    (tmp_path / "scans" / "invoice-7.pdf").write_bytes(b"%PDF-1.4 private")
    (tmp_path / "manifest.yaml").write_text(yaml.safe_dump({"documents": [{
        "file": "scans/invoice-7.pdf", "file_type": "pdf-scan", "element": "table",
        "checks": [{"kind": "near", "first": "Total due", "second": "4,275.00"}],
        "questions": [{"question": "What is the total due on invoice 7?", "evidence": ["4,275.00"]}],
    }]}))
    (document,) = hard_pages.load_private(tmp_path / "manifest.yaml")
    assert document.filename == "invoice-7.pdf" and document.content == b"%PDF-1.4 private"
    assert document.content_type == "application/pdf"
    assert document.checks[0].second == "4,275.00" and document.questions[0].evidence == ("4,275.00",)
