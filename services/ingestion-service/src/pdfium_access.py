"""
The one way the service opens a PDF with pypdfium2.

PDFium is not thread-safe: two threads in it at once corrupt its heap and the process aborts
(`malloc(): unaligned tcache chunk detected`, exit 134, when two PDFs were ingested at once).
Docling serialises its own PDFium calls with `docling.utils.locks.pypdfium2_lock`; the service's
calls (the probe, the page router's extractors, the page renders) take the same lock, so no two
threads, the service's or Docling's, are in PDFium together.

The document is closed before the lock is released. Closing it closes every page, text page
and bitmap made from it, so no PDFium object is left for a garbage-collector finalizer to free
later, outside the lock. Work that needs no PDFium (OCR, encoding a PNG, a model call) is done
after the block, so the lock is held for the PDFium calls only.

The lock is not reentrant: never call Docling, or open a second PDF, inside the block.
"""

from __future__ import annotations

from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

import pypdfium2 as pdfium
from docling.utils.locks import pypdfium2_lock

__all__ = ["open_pdf", "pypdfium2_lock"]


@contextmanager
def open_pdf(path: Path) -> Iterator[pdfium.PdfDocument]:
    with pypdfium2_lock:
        doc = pdfium.PdfDocument(str(path))
        try:
            yield doc
        finally:
            doc.close()
