"""
The one way the service opens a PDF with pypdfium2.

PDFium is not thread-safe: two threads in it at once corrupt its heap and the process aborts
(`malloc(): unaligned tcache chunk detected`, exit 134, when two PDFs were ingested at once by
the stream worker's threads). Every PDFium call of the service (the probe, the page router's
extractors, the page renders) is made under one lock. It is Docling's own
`docling.utils.locks.pypdfium2_lock`, which Docling's pypdfium2 backend takes: the default
docling-parse backend uses no PDFium, but a switch of backend stays safe.

The document is closed before the lock is released. Closing it closes every page and text page
made from it, so no PDFium object is left for a garbage-collector finalizer to free later,
outside the lock; a rendered bitmap owns a Python buffer and calls PDFium no more. Work that
needs no PDFium (OCR, encoding a PNG, a model call) is done after the block.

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
