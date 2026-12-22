"""
The conversion stage for files that are not PDFs: the real Haystack pipeline and the real
Docling converter. Only the chunker is replaced, by Docling's own HierarchicalChunker: the
default one downloads a tokenizer.
"""

from types import SimpleNamespace

import pytest
from docling.chunking import HierarchicalChunker
from docx import Document as WordDocument
from haystack.core.errors import PipelineRuntimeError

from src.pipeline import _build_conversion_pipeline

CFG = SimpleNamespace(ingestion_use_page_routing=True)


@pytest.fixture(scope="module")
def convert():
    pipeline = _build_conversion_pipeline(CFG)
    pipeline.get_component("docling_converter")._chunker_instance = HierarchicalChunker()

    def run(*paths):
        result = pipeline.run({"router": {"sources": [str(p) for p in paths]}})
        return result["joiner"]["documents"]

    return run


def test_a_text_file_becomes_one_document_with_its_text(convert, tmp_path):
    path = tmp_path / "policy.txt"
    path.write_text("Notice period: thirty days.", encoding="utf-8")

    (doc,) = convert(path)

    assert doc.content == "Notice period: thirty days."


def test_a_markdown_file_is_converted_by_docling_into_chunks(convert, tmp_path):
    path = tmp_path / "policy.md"
    path.write_text("# Leave\n\nThirty days a year.\n\n## Asking\n\nAsk HR.\n", encoding="utf-8")

    docs = convert(path)

    text = "\n".join(d.content for d in docs)
    assert "Thirty days a year." in text and "Ask HR." in text
    assert [d.meta["split_id"] for d in docs] == list(range(len(docs)))


def test_a_format_uploads_may_not_have_is_not_read(convert, tmp_path):
    path = tmp_path / "policy.html"
    path.write_text("<!DOCTYPE html><html><body><h1>Leave</h1><p>Thirty days a year.</p></body></html>", encoding="utf-8")

    with pytest.raises(PipelineRuntimeError, match="File format not allowed"):
        convert(path)


def test_a_zip_of_documents_is_not_unpacked_and_converted_member_by_member(convert, tmp_path):
    # Docling's default would convert a.docx and b.md as documents of their own. archive_guard
    # refuses such a zip before conversion; this is the second line.
    import zipfile

    inner = tmp_path / "inner.docx"
    word = WordDocument()
    word.add_paragraph("Thirty days a year.")
    word.save(inner)
    for members in ({"a.docx": inner.read_bytes()}, {"a.docx": inner.read_bytes(), "b.md": "# B"}):
        path = tmp_path / "bundle.md"
        with zipfile.ZipFile(path, "w") as z:
            for name, data in members.items():
                z.writestr(name, data)

        with pytest.raises(PipelineRuntimeError, match="max_zip_member_(count|size)"):
            convert(path)


def test_a_pdf_under_another_name_is_not_read_on_the_plain_path(convert, tmp_path):
    import pypdfium2 as pdfium

    path = tmp_path / "report.md"
    pdf = pdfium.PdfDocument.new()
    pdf.new_page(595, 842)
    pdf.save(path)
    pdf.close()

    with pytest.raises(PipelineRuntimeError, match="File format not allowed"):
        convert(path)


def _deck(path):
    from pptx import Presentation

    deck = Presentation()
    slide = deck.slides.add_slide(deck.slide_layouts[1])
    slide.shapes.title.text = "Leave"
    slide.placeholders[1].text = "Thirty days a year."
    deck.save(path)
    return path


def test_a_powerpoint_file_is_converted_by_docling_into_chunks(convert, tmp_path):
    assert "Thirty days a year." in "\n".join(d.content for d in convert(_deck(tmp_path / "leave.pptx")))


def test_an_excel_file_is_converted_by_docling_with_its_cells(convert, tmp_path):
    from openpyxl import Workbook

    book = Workbook()
    book.active.append(["System", "Owner team"])
    book.active.append(["Cooling loop", "Plant room"])
    book.save(tmp_path / "owners.xlsx")

    text = "\n".join(d.content for d in convert(tmp_path / "owners.xlsx"))

    assert "Cooling loop" in text and "Plant room" in text


def test_docling_reads_a_powerpoint_file_by_its_content_whatever_its_name(convert, tmp_path):
    # Why the archive guard looks at every zip, not only files named .pptx/.xlsx/.docx.
    assert "Thirty days a year." in "\n".join(d.content for d in convert(_deck(tmp_path / "leave.md")))


def test_a_word_file_is_converted_by_docling_into_chunks(convert, tmp_path):
    path = tmp_path / "policy.docx"
    word = WordDocument()
    word.add_heading("Leave", level=1)
    word.add_paragraph("Thirty days a year.")
    word.save(path)

    assert "Thirty days a year." in "\n".join(d.content for d in convert(path))
