"""
Path A: Digital text extraction via pypdfium2.

Used for pages with high embedded-text density and low bitmap coverage.
No model loading — pure text layer extraction from the PDF itself.
"""

from __future__ import annotations

import logging
from pathlib import Path

from ..pdfium_access import open_pdf

logger = logging.getLogger(__name__)


def extract_digital(path: Path, page_index: int) -> str:
    """
    Extract embedded text from a single PDF page (0-based index).

    Returns the raw text string. Empty string if extraction fails or page has no text.
    """
    try:
        with open_pdf(path) as doc:
            if page_index >= len(doc):
                return ""
            text = doc[page_index].get_textpage().get_text_range() or ""
        return text.strip()
    except Exception as exc:
        logger.warning("digital extraction failed for page %d of %s: %s", page_index, path, exc)
        return ""
