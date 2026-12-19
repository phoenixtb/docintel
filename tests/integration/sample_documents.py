"""
Documents the ingestion suite uploads, one per file type the product accepts, made
at run time so that every run uploads content never seen before (a document's id is
the hash of its bytes).

Each sample is about one made-up project and holds facts found nowhere else, not
even in the samples of another run: a fact is checked by a literal marker an answer
has to repeat, and the markers are derived from the run id. They are single made-up
words in capitals (letters OCR does not confuse) and plain numbers: what survives OCR
and a model's rewording.

One sample per file type the web UI's upload form offers (.txt, .md, .docx, .pdf).

Pure functions of the run id: no network, no clock. Used by run_ingestion_suite.py;
tested in test_ingestion_suite.py.
"""

from __future__ import annotations

import hashlib
import io
from dataclasses import dataclass

DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"


@dataclass(frozen=True)
class Fact:
    where: str  # the part of the document that holds it: what a failure points at
    question: str
    marker: str


@dataclass(frozen=True)
class Sample:
    name: str
    filename: str
    content_type: str
    content: bytes
    facts: tuple[Fact, ...]


def word_marker(run: str, stem: str) -> str:
    """A made-up word no other run has: the stem and eight letters from the run id."""
    digest = hashlib.sha256(f"{run}:{stem}".encode()).digest()
    return stem + "".join("ABCDEFGHKLMNPRST"[byte % 16] for byte in digest[:8])


def number_marker(run: str, thousand: int) -> str:
    """A four-digit number in a range of its own (2000s, 3000s, …), so no two samples of a run share one."""
    digest = hashlib.sha256(f"{run}:{thousand}".encode()).digest()
    return str(thousand * 1000 + int.from_bytes(digest[:4], "big") % 1000)


def _table(project: str, owner: str) -> list[list[str]]:
    return [
        ["System", "Window", "Owner team"],
        ["Cooling loop", "Tuesday 02:00", owner],
        ["Badge readers", "Friday 23:00", "Front desk"],
        ["Backup power", "Sunday 04:00", "Facilities"],
    ]


def _sentences(project: str, phrase: str, extension: str) -> tuple[str, str, str]:
    return (
        f"The archive room of {project} is opened with the badge phrase {phrase}. "
        "Badges are issued by the front desk between 08:00 and 10:00 on working days.",
        "The table lists the maintenance window of each system.",
        f"Out-of-hours incidents of {project} are escalated to the duty line, extension {extension}.",
    )


def _facts(project: str, phrase: str, owner: str | None, extension: str) -> tuple[Fact, ...]:
    facts = [Fact("paragraph", f"What is the badge phrase of the archive room of {project}?", phrase)]
    if owner:
        facts.append(
            Fact("table", f"In the {project} facilities handbook, which team owns the cooling loop maintenance window?", owner)
        )
    facts.append(Fact("last section", f"Which extension takes out-of-hours incidents of {project}?", extension))
    return tuple(facts)


def plain_text(run: str) -> Sample:
    project = f"Project Kestrel {run}"
    phrase, extension = word_marker(run, "IRONW"), number_marker(run, 2)
    access, _, escalation = _sentences(project, phrase, extension)
    text = f"{project} facilities handbook\n\nAccess\n{access}\n\nEscalation\n{escalation}\n"
    return Sample("plain text", f"ingestion-suite-{run}.txt", "text/plain", text.encode(),
                  _facts(project, phrase, None, extension))


def markdown(run: str) -> Sample:
    project = f"Project Linnet {run}"
    phrase, extension = word_marker(run, "SLATE"), number_marker(run, 3)
    owner = word_marker(run, "AMBER")
    access, intro, escalation = _sentences(project, phrase, extension)
    rows = _table(project, owner)
    table = "\n".join(
        ["| " + " | ".join(rows[0]) + " |", "|---|---|---|"] + ["| " + " | ".join(row) + " |" for row in rows[1:]]
    )
    text = (
        f"# {project} facilities handbook\n\n## Access\n\n{access}\n\n"
        f"## Maintenance windows\n\n{intro}\n\n{table}\n\n## Escalation\n\n{escalation}\n"
    )
    return Sample("Markdown", f"ingestion-suite-{run}.md", "text/markdown", text.encode(),
                  _facts(project, phrase, owner, extension))


def word(run: str) -> Sample:
    from docx import Document

    project = f"Project Merlin {run}"
    phrase, extension = word_marker(run, "CHALK"), number_marker(run, 4)
    owner = word_marker(run, "OCHRE")
    access, intro, escalation = _sentences(project, phrase, extension)
    document = Document()
    document.add_heading(f"{project} facilities handbook", level=0)
    document.add_heading("Access", level=1)
    document.add_paragraph(access)
    document.add_heading("Maintenance windows", level=1)
    document.add_paragraph(intro)
    rows = _table(project, owner)
    table = document.add_table(rows=len(rows), cols=3)
    for r, row in enumerate(rows):
        for c, cell in enumerate(row):
            table.cell(r, c).text = cell
    document.add_heading("Escalation", level=1)
    document.add_paragraph(escalation)
    out = io.BytesIO()
    document.save(out)
    return Sample("Word", f"ingestion-suite-{run}.docx", DOCX, out.getvalue(),
                  _facts(project, phrase, owner, extension))


def digital_pdf(run: str) -> Sample:
    """A PDF with a text layer: headings, a paragraph, a ruled table, a second page."""
    from reportlab.lib import colors
    from reportlab.lib.pagesizes import A4
    from reportlab.lib.styles import getSampleStyleSheet
    from reportlab.platypus import PageBreak, Paragraph, SimpleDocTemplate, Spacer, Table, TableStyle

    project = f"Project Osprey {run}"
    phrase, extension = word_marker(run, "COPPE"), number_marker(run, 5)
    owner = word_marker(run, "TEALB")
    access, intro, escalation = _sentences(project, phrase, extension)
    styles = getSampleStyleSheet()
    out = io.BytesIO()
    SimpleDocTemplate(out, pagesize=A4, title=f"{project} facilities handbook").build([
        Paragraph(f"{project} facilities handbook", styles["Title"]),
        Paragraph("1. Access", styles["Heading1"]),
        Paragraph(access, styles["BodyText"]),
        Spacer(1, 12),
        Paragraph("2. Maintenance windows", styles["Heading1"]),
        Paragraph(intro, styles["BodyText"]),
        Table(_table(project, owner), style=TableStyle([
            ("GRID", (0, 0), (-1, -1), 0.5, colors.black),
            ("BACKGROUND", (0, 0), (-1, 0), colors.lightgrey),
        ])),
        PageBreak(),
        Paragraph("3. Escalation", styles["Heading1"]),
        Paragraph(escalation, styles["BodyText"]),
    ])
    return Sample("PDF with a text layer", f"ingestion-suite-{run}.pdf", "application/pdf", out.getvalue(),
                  _facts(project, phrase, owner, extension))


def scanned_pdf(run: str) -> Sample:
    """
    A PDF whose two pages are pictures of text, as a scanner makes them: no text
    layer, so nothing is read from it without OCR.
    """
    from PIL import Image, ImageDraw, ImageFont

    project = f"Project Harrier {run}"
    phrase, extension = word_marker(run, "FLINT"), number_marker(run, 6)
    access, _, escalation = _sentences(project, phrase, extension)

    def page(title: str, body: str) -> Image.Image:
        # A4 at 150 dpi, black on white, type large enough for any OCR engine.
        image = Image.new("RGB", (1240, 1754), "white")
        draw = ImageDraw.Draw(image)
        draw.text((100, 120), title, fill="black", font=ImageFont.load_default(size=44))
        font, y, line = ImageFont.load_default(size=30), 240, ""
        for word in body.split():
            if draw.textlength(f"{line} {word}".strip(), font=font) > 1040:
                draw.text((100, y), line, fill="black", font=font)
                y, line = y + 48, word
            else:
                line = f"{line} {word}".strip()
        draw.text((100, y), line, fill="black", font=font)
        return image

    first = page(f"{project} facilities handbook", access)
    second = page("Escalation", escalation)
    out = io.BytesIO()
    first.save(out, format="PDF", resolution=150.0, save_all=True, append_images=[second])
    return Sample("scanned PDF", f"ingestion-suite-{run}-scan.pdf", "application/pdf", out.getvalue(),
                  _facts(project, phrase, None, extension))


def all_samples(run: str) -> list[Sample]:
    return [plain_text(run), markdown(run), word(run), digital_pdf(run), scanned_pdf(run)]
