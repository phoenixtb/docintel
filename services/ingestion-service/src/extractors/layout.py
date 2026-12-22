"""
Path B: Docling layout-aware extraction (do_ocr=False).

Used for pages with digital text that also contain tables / complex layout.
TableFormer runs; OCR does NOT run — text comes from the PDF layer.
Returns extracted text as a plain string for chunk assembly.
"""

from __future__ import annotations

import logging
from pathlib import Path

logger = logging.getLogger(__name__)


def extract_layout(path: Path, page_index: int, artifacts_path: str = "/opt/models/docling") -> str:
    """
    Run Docling layout + TableFormer on a single page (0-based index), no OCR.

    Uses the same Docling converter config as the main pipeline but scoped to one page.
    Returns extracted text. Falls back to empty string on failure.
    """
    try:
        from docling.document_converter import DocumentConverter, PdfFormatOption
        from docling.datamodel.pipeline_options import PdfPipelineOptions
        from docling.datamodel.base_models import InputFormat
    except ImportError:
        logger.warning("docling not available for layout extraction")
        return ""

    try:
        opts = PdfPipelineOptions(
            do_ocr=False,
            do_table_structure=True,
            artifacts_path=artifacts_path,
        )
        converter = DocumentConverter(
            format_options={InputFormat.PDF: PdfFormatOption(pipeline_options=opts)}
        )
        # page_range is 1-based inclusive
        result = converter.convert(path, page_range=(page_index + 1, page_index + 1))
        return _page_text(result.document) if result and result.document else ""
    except Exception as exc:
        logger.warning("layout extraction failed for page %d of %s: %s", page_index, path, exc)
        return ""


def _page_text(document) -> str:
    """
    The page's text, including text Docling files under a picture region.

    The layout model can label a born-digital table or diagram a picture (on the Linux image a
    plain table was, at 0.66 against 0.64 for table), and the default export skips a picture's
    children: rows present in the PDF's text layer were dropped. Traversing pictures keeps them.
    """
    return document.export_to_text(traverse_pictures=True).strip()
