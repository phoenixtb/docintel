"""
PDFium is not thread-safe, and the stream worker ingests documents on several threads. Every
PDFium call of the service holds the lock Docling's own calls take (src/pdfium_access.py); two
PDFs ingested at once once aborted the process with a corrupted heap.
"""

from __future__ import annotations

import ast
import subprocess
import sys
import textwrap
import warnings
from pathlib import Path

import pytest
from docling.utils.locks import pypdfium2_lock

from src import pdfium_access
from src.extractors.digital import extract_digital
from src.extractors.ocr_tesseract import extract_tesseract
from src.extractors.vlm import _render_page_png
from src.pdf_probe import probe_pages, probe_pdf

SRC = Path(__file__).resolve().parents[1] / "src"


def write_pdf(path: Path, pages: int = 3) -> Path:
    """A small valid PDF with a line of text on each page."""
    objects = ["<< /Type /Catalog /Pages 2 0 R >>"]
    kids = " ".join(f"{4 + 2 * i} 0 R" for i in range(pages))
    objects.append(f"<< /Type /Pages /Kids [{kids}] /Count {pages} >>")
    objects.append("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    for i in range(pages):
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents {5 + 2 * i} 0 R "
            "/Resources << /Font << /F1 3 0 R >> >> >>"
        )
        text = f"Page {i + 2} of the threading sample, quarterly figures"
        stream = f"BT /F1 14 Tf 72 700 Td ({text}) Tj ET"
        objects.append(f"<< /Length {len(stream)} >>\nstream\n{stream}\nendstream")
    out, offsets = b"%PDF-1.4\n", []
    for n, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{n} 0 obj\n{body}\nendobj\n".encode()
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode()
    out += "".join(f"{o:010d} 00000 n \n" for o in offsets).encode()
    out += (
        f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    )
    path.write_bytes(out)
    return path


@pytest.fixture
def pdf(tmp_path: Path) -> Path:
    return write_pdf(tmp_path / "sample.pdf")


def test_the_sample_pdf_is_read_by_the_extractors(pdf: Path) -> None:
    assert "threading sample" in extract_digital(pdf, 1)
    assert len(probe_pages(pdf)) == 3


@pytest.mark.parametrize(
    "call",
    [
        lambda p: probe_pdf(p),
        lambda p: probe_pages(p),
        lambda p: extract_digital(p, 0),
        lambda p: _render_page_png(p, 0),
        lambda p: extract_tesseract(p, 0),
    ],
    ids=["probe_pdf", "probe_pages", "extract_digital", "render_for_the_vlm", "extract_tesseract"],
)
def test_every_pdfium_call_of_the_service_holds_doclings_lock(pdf: Path, monkeypatch, call) -> None:
    held: list[tuple[str, bool]] = []
    real = pdfium_access.pdfium.PdfDocument

    class Recording(real):  # type: ignore[misc, valid-type]
        def __init__(self, *args, **kwargs):
            held.append(("open", pypdfium2_lock.locked()))
            super().__init__(*args, **kwargs)

        def close(self, *args, **kwargs):
            held.append(("close", pypdfium2_lock.locked()))
            return super().close(*args, **kwargs)

    monkeypatch.setattr(pdfium_access.pdfium, "PdfDocument", Recording)

    call(pdf)

    assert held[:1] == [("open", True)]
    assert ("close", True) in held
    assert all(locked for _, locked in held)
    assert not pypdfium2_lock.locked()


def test_no_module_of_the_service_opens_a_pdf_with_pdfium_but_through_open_pdf() -> None:
    def imports_pdfium(node: ast.AST) -> bool:
        if isinstance(node, ast.Import):
            return any(alias.name.split(".")[0] == "pypdfium2" for alias in node.names)
        return isinstance(node, ast.ImportFrom) and (node.module or "").split(".")[0] == "pypdfium2"

    def opens_a_pdf(tree: ast.AST) -> bool:
        return any(
            imports_pdfium(node) or (isinstance(node, ast.Attribute) and node.attr == "PdfDocument")
            for node in ast.walk(tree)
        )

    with warnings.catch_warnings():
        warnings.simplefilter(
            "ignore", SyntaxWarning
        )  # escape sequences in docstrings of other modules
        offenders = [
            str(path.relative_to(SRC))
            for path in SRC.rglob("*.py")
            if path.name != "pdfium_access.py" and opens_a_pdf(ast.parse(path.read_text()))
        ]
    assert offenders == []


STRESS = textwrap.dedent("""
    import sys, threading
    from pathlib import Path
    sys.path.insert(0, sys.argv[1])
    from src.pdf_probe import probe_pages, probe_pdf
    from src.extractors.digital import extract_digital
    from src.extractors.vlm import _render_page_png
    pdf = Path(sys.argv[2])
    def work():
        for _ in range(int(sys.argv[3])):
            probe_pdf(pdf); probe_pages(pdf); extract_digital(pdf, 1)
            _render_page_png(pdf, 2, dpi=72)
    threads = [threading.Thread(target=work) for _ in range(4)]
    for t in threads: t.start()
    for t in threads: t.join()
    print("done")
""")


def test_pdfs_read_on_parallel_threads_do_not_crash_the_process(pdf: Path) -> None:
    # In a child process: a corrupted heap aborts the process, which would take pytest with it.
    result = subprocess.run(
        [sys.executable, "-c", STRESS, str(SRC.parent), str(pdf), "40"],
        capture_output=True,
        text=True,
        timeout=300,
        check=False,
    )
    assert (result.returncode, result.stdout.strip()) == (0, "done"), result.stderr[-2000:]
