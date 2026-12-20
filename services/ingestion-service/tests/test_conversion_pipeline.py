"""
The conversion stage for files that are not PDFs: the real Haystack pipeline and the real
Docling converter. Only the chunker is replaced, by Docling's own HierarchicalChunker: the
default one downloads a tokenizer.
"""

from types import SimpleNamespace

import pytest
from docling.chunking import HierarchicalChunker
from docx import Document as WordDocument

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


def test_an_html_file_is_converted_by_docling_into_chunks(convert, tmp_path):
    path = tmp_path / "policy.html"
    path.write_text("<h1>Leave</h1><p>Thirty days a year.</p><p>Ask HR.</p>", encoding="utf-8")

    docs = convert(path)

    text = "\n".join(d.content for d in docs)
    assert "Thirty days a year." in text and "Ask HR." in text
    assert [d.meta["split_id"] for d in docs] == list(range(len(docs)))


def test_a_word_file_is_converted_by_docling_into_chunks(convert, tmp_path):
    path = tmp_path / "policy.docx"
    word = WordDocument()
    word.add_heading("Leave", level=1)
    word.add_paragraph("Thirty days a year.")
    word.save(path)

    assert "Thirty days a year." in "\n".join(d.content for d in convert(path))
