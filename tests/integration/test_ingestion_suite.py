"""
Unit tests for the ingestion suite's own logic: that each generated sample is the kind
of file it claims to be and holds the facts it is asked about, and the rule that finds
a marker in an answer. No network.
"""

from __future__ import annotations

import io
import zipfile

import pytest
from docx import Document
from openpyxl import load_workbook
from pptx import Presentation
from pypdf import PdfReader

import sample_documents
from run_ingestion_suite import answered, passage_holds

RUN = "0a1b2c3d"


def pdf_text(content: bytes) -> list[str]:
    return [page.extract_text() or "" for page in PdfReader(io.BytesIO(content)).pages]


def test_samples_are_text_markdown_word_two_pdfs_powerpoint_and_excel_with_distinct_names():
    samples = sample_documents.all_samples(RUN)
    assert [sample.filename.rsplit(".", 1)[1] for sample in samples] == ["txt", "md", "docx", "pdf", "pdf", "pptx", "xlsx"]
    assert len({sample.name for sample in samples}) == len(samples)
    assert len({sample.filename for sample in samples}) == len(samples)


def test_no_marker_of_one_run_is_a_marker_of_another():
    def markers(run):
        return {fact.marker for sample in sample_documents.all_samples(run) for fact in sample.facts}

    assert not markers(RUN) & markers("ffffffff")
    assert markers(RUN) == markers(RUN)


def test_word_markers_use_only_letters_ocr_keeps_apart_and_numbers_have_four_digits():
    for sample in sample_documents.all_samples(RUN):
        for fact in sample.facts:
            if fact.marker.isdigit():
                assert len(fact.marker) == 4
            else:
                assert fact.marker.isalpha() and fact.marker.isupper()
                assert not set(fact.marker[5:]) & set("IOQJUVWXYZ")


def test_samples_of_two_runs_differ_in_every_file_and_question():
    for one, other in zip(sample_documents.all_samples(RUN), sample_documents.all_samples("ffffffff")):
        assert one.content != other.content
        assert one.filename != other.filename
        assert all(a.question != b.question for a, b in zip(one.facts, other.facts))


def test_no_marker_is_shared_between_samples_or_found_in_a_question():
    samples = sample_documents.all_samples(RUN)
    markers = [fact.marker for sample in samples for fact in sample.facts]
    assert len(markers) == len(set(markers))
    for sample in samples:
        for fact in sample.facts:
            assert RUN in fact.question
            assert not any(marker in fact.question for marker in markers)


@pytest.mark.parametrize("make", [sample_documents.plain_text, sample_documents.markdown])
def test_text_samples_hold_every_marker(make):
    sample = make(RUN)
    text = sample.content.decode()
    assert all(fact.marker in text for fact in sample.facts)


def test_markdown_sample_holds_its_table_fact_in_a_table_row():
    sample = sample_documents.markdown(RUN)
    owner = next(fact.marker for fact in sample.facts if fact.where == "table")
    assert any(line.startswith("| Cooling loop") and owner in line for line in sample.content.decode().splitlines())


def test_word_sample_is_a_docx_with_the_table_fact_in_a_table_and_the_rest_in_paragraphs():
    sample = sample_documents.word(RUN)
    assert zipfile.is_zipfile(io.BytesIO(sample.content))
    document = Document(io.BytesIO(sample.content))
    paragraphs = "\n".join(paragraph.text for paragraph in document.paragraphs)
    cells = [cell.text for table in document.tables for row in table.rows for cell in row.cells]
    by_place = {fact.where: fact.marker for fact in sample.facts}
    assert by_place["table"] in cells and by_place["table"] not in paragraphs
    assert by_place["paragraph"] in paragraphs and by_place["last section"] in paragraphs


def test_powerpoint_sample_has_the_table_fact_in_a_table_and_the_last_fact_on_the_last_slide():
    sample = sample_documents.powerpoint(RUN)
    assert sample.content_type == sample_documents.PPTX
    slides = list(Presentation(io.BytesIO(sample.content)).slides)

    def text(slide):
        return "\n".join(shape.text_frame.text for shape in slide.shapes if shape.has_text_frame)

    def cells(slide):
        return [cell.text for shape in slide.shapes if shape.has_table for row in shape.table.rows for cell in row.cells]

    by_place = {fact.where: fact.marker for fact in sample.facts}
    assert by_place["paragraph"] in text(slides[1])
    assert any(by_place["table"] in cells(slide) for slide in slides)
    assert not any(by_place["table"] in text(slide) for slide in slides)
    assert by_place["last section"] in text(slides[-1])
    assert not any(by_place["last section"] in text(slide) for slide in slides[:-1])


def test_excel_sample_has_a_note_and_a_table_on_the_first_sheet_and_the_last_fact_on_the_second():
    sample = sample_documents.excel(RUN)
    assert sample.content_type == sample_documents.XLSX
    book = load_workbook(io.BytesIO(sample.content))
    assert book.sheetnames == ["Maintenance windows", "Contacts"]

    def values(sheet):
        return [str(cell) for row in sheet.iter_rows(values_only=True) for cell in row if cell is not None]

    first, last = (values(book[name]) for name in book.sheetnames)
    by_place = {fact.where: fact.marker for fact in sample.facts}
    assert any(by_place["note cell"] in cell for cell in first)
    assert ["Cooling loop", "Tuesday 02:00", by_place["table"]] == [
        str(cell) for cell in next(row for row in book["Maintenance windows"].iter_rows(values_only=True) if row[0] == "Cooling loop")
    ]
    assert by_place["last sheet"] in last and by_place["last sheet"] not in first


def test_digital_pdf_has_a_text_layer_with_every_marker_and_its_last_fact_on_the_second_page():
    sample = sample_documents.digital_pdf(RUN)
    pages = pdf_text(sample.content)
    assert len(pages) == 2
    by_place = {fact.where: fact.marker for fact in sample.facts}
    assert by_place["paragraph"] in pages[0] and by_place["table"] in pages[0]
    assert by_place["last section"] in pages[1] and by_place["last section"] not in pages[0]


def test_scanned_pdf_has_two_pages_of_pictures_and_no_text_layer():
    sample = sample_documents.scanned_pdf(RUN)
    reader = PdfReader(io.BytesIO(sample.content))
    assert len(reader.pages) == 2
    assert all((page.extract_text() or "").strip() == "" for page in reader.pages)
    assert all(len(page.images) == 1 for page in reader.pages)
    assert all(fact.marker.encode() not in sample.content for fact in sample.facts)


@pytest.mark.parametrize(
    "answer,marker,found",
    [
        ("The badge phrase is COPPERSISKIN.", "COPPERSISKIN", True),
        ("the phrase is **coppersiskin**", "COPPERSISKIN", True),
        ("It is COPPER SISKIN [1].", "COPPERSISKIN", True),
        ("Extension 4471 takes them.", "4471", True),
        ("Extension 44-71.", "4471", False),
        ("Rooms 44, 71 and 9.", "4471", False),
        ("Call 044719.", "4471", False),
        ("Extension **4471**.", "4471", True),
        ("I do not know the badge phrase.", "COPPERSISKIN", False),
        ("Extension 4417.", "4471", False),
        ("", "4471", False),
    ],
)
def test_answered(answer, marker, found):
    assert answered(answer, marker) is found


def test_passage_holds_only_for_a_source_of_this_document_that_holds_the_marker():
    result = {"sources": [
        {"document_id": "mine", "content": "Out-of-hours incidents go to extension 4471."},
        {"document_id": "other", "content": "The badge phrase is COPPERSISKIN."},
        {"document_id": "mine", "content": None},
    ]}
    assert passage_holds(result, "mine", "4471")
    assert not passage_holds(result, "mine", "COPPERSISKIN")
    assert not passage_holds(result, "absent", "4471")
    assert not passage_holds({"sources": []}, "mine", "4471")


def test_the_refused_samples_are_a_type_uploads_may_not_have_and_an_archive_past_the_unpack_limit():
    other = sample_documents.unsupported_file(RUN)
    assert other.filename.rsplit(".", 1)[1] not in {"txt", "md", "docx", "pdf", "pptx", "xlsx", "doc", "csv", "rtf", "odt"}

    archive = sample_documents.oversized_archive(RUN, unpacked_mib=3)
    with zipfile.ZipFile(io.BytesIO(archive.content)) as z:
        assert sum(member.file_size for member in z.infolist()) > 3 * 1024 * 1024
    assert len(archive.content) < 64 * 1024 and archive.filename.endswith(".docx")
    assert sample_documents.oversized_archive("ffffffff", unpacked_mib=3).content != archive.content
