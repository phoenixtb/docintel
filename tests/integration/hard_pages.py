"""
The hard-page set: documents built to be hard to parse, with questions whose evidence sits
only in them, and parse checks on what ingestion made of each.

What the seeded datasets cannot show (they are all plain text): tables, a table across a page
break, a two-level header, two columns, a running header and footer, a chart whose numbers
exist only in its picture, a form, scans clean and noisy, and the same table as Word, Markdown,
CSV, PowerPoint and Excel. The content is made up here and published nowhere, so no model has seen it, and no
public benchmark page is copied (OmniDocBench pages are research-use only).

Markers (the values asked about) are made-up names and numbers without 0 or 1, which OCR
confuses with O and l, so a fact read back is the fact written, and an answer cannot come from a
model's memory.

A private set in the same shape (the owner's own pages, never committed) is read by
`load_private` from a manifest:

    documents:
      - file: scans/invoice-7.pdf          # relative to the manifest
        file_type: pdf-scan                 # txt md pdf pdf-scan docx csv pptx xlsx
        element: table
        checks: [{kind: near, first: "Total due", second: "4,275.00"}]
        questions:
          - question: "What is the total due on invoice 7?"
            evidence: ["4,275.00"]
        image_text: "Invoice 7 ... Total due 4,275.00"   # optional: text only images hold

Pure functions of nothing: the same documents every run. Tested in test_hard_pages.py.
"""

from __future__ import annotations

import io
import random
import time
from dataclasses import dataclass, field
from pathlib import Path

import yaml

from evidence import Check

PDF = "application/pdf"
DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
CONTENT_TYPES = {".pdf": PDF, ".docx": DOCX, ".md": "text/markdown", ".csv": "text/csv", ".txt": "text/plain",
                 ".pptx": PPTX, ".xlsx": XLSX}
SUITE = "Hard pages"
PRIVATE_SUITE = "Private hard pages"


@dataclass(frozen=True)
class Question:
    question: str
    evidence: tuple[str, ...]
    element: str | None = None  # when it differs from the document's


@dataclass(frozen=True)
class Document:
    filename: str
    file_type: str
    element: str
    content: bytes
    checks: tuple[Check, ...]
    questions: tuple[Question, ...]
    content_type: str = field(default="")
    # Text drawn into images, which no text layer holds (a chart's labels, a scanned page): what a
    # reader of the page should find there. vlm_trial.py reads its numbers as the source's.
    image_text: str = ""

    def __post_init__(self) -> None:
        if not self.content_type:
            object.__setattr__(self, "content_type", CONTENT_TYPES[Path(self.filename).suffix])


# ---------------------------------------------------------------------------
# Content
# ---------------------------------------------------------------------------

OUTPUT_ROWS = [  # Kestrel Works quarterly output: component, Q1..Q4
    ("Brask valve", "4825", "5236", "4972", "5384"),
    ("Tomrel pump", "2967", "3248", "6283", "3592"),
    ("Wendar filter", "7354", "7629", "7485", "7836"),
    ("Corvex seal", "3528", "3874", "3692", "4267"),
    ("Faltrim gasket", "5793", "5948", "6257", "6439"),
]

REGION_ROWS = [  # Harrowgate sales, thousand units: region, 2025 H1, H2, 2026 H1, H2
    ("Norvale", "382", "429", "457", "496"),
    ("Eastmarch", "263", "295", "338", "574"),
    ("Quenby", "748", "726", "793", "835"),
]


def _part_rows() -> list[tuple[str, str, str]]:
    """A price list long enough to cross a page break; the rows past it are asked about."""
    rng = random.Random(7)
    rows = []
    for n in range(64):
        code = f"KX-{rng.randint(2, 9)}{rng.randint(2, 9)}{rng.randint(2, 9)}{rng.randint(2, 9)}"
        rows.append((code, f"Spare part {n + 2} for the Ashgrove press", f"{rng.randint(2, 9)}{rng.randint(2, 9)}.{rng.randint(2, 9)}5"))
    rows[52] = ("KX-4473", "Hydraulic seal kit for the Ashgrove press", "86.45")
    return rows


PART_ROWS = _part_rows()

COLUMN_ONE = [
    "The Brindle harbour festival began as a gathering of net makers who met each spring to repair the "
    "fleet's gear before the herring season, and over two centuries it grew into a week of music, "
    "rowing races and lantern processions that now draws visitors from every port on the coast.",
    "Each evening the procession leaves the old customs house at dusk, follows the sea wall to the "
    "lighthouse and returns along the market street, stopping at every inn that still keeps a "
    "fisherman's bench by its door.",
    "The festival committee meets in the chapel of Saint Wendra on the first Thursday of each month.",
]
COLUMN_TWO = [
    "Lanterns at the Brindle harbour festival are always painted in VERMAK green, a colour the net "
    "makers chose because it stays visible in sea fog.",
    "Rowing races are held on the Saturday, when the tide is highest, over a course of 2.6 nautical miles.",
]

HEADER = "CONFIDENTIAL DRAFT - Halvorn Group - Revision 7"
FOOTER = "Distribution limited to the Halvorn audit panel"
HALVORN_PAGES = [
    "The Halvorn audit panel is chaired by Margit Tesk, who was appointed in March for a term of three "
    "years. The panel reviews the group's accounts twice a year and reports to the board of trustees. "
    "Its members are drawn from the finance, operations and legal departments, and no member may serve "
    "on the panel while holding a budget of their own above the threshold the board sets each year.",
    "Expense claims above 2,875 euros need the written approval of two panel members before payment. "
    "Claims below that amount are approved by the claimant's line manager and sampled by the panel at "
    "each review. A claim that is split into smaller claims to stay below the threshold is treated as "
    "a single claim and referred to the panel chair.",
    "The panel keeps its working papers for seven years in the group archive at Dunmere. Requests to "
    "consult them are made to the panel secretary, who records each request and its outcome in the "
    "register of disclosures.",
]
# A sentence the page break cuts in two: a running header or footer read into the text splits it.
ACROSS_BREAK = ("Every review ends with a closing meeting at which the panel chair reads the findings "
                "aloud and the department heads respond to each finding in turn")
ACROSS_TAIL = "The minutes of the closing meeting are sent to the board within ten working days."
SPACER_BEFORE_BREAK = 255  # points: moves the sentence above onto the page break (test_hard_pages checks it)

CHART = [("Ferrow", "3857"), ("Gandry", "2694"), ("Hask", "4352"), ("Merrow", "2286"), ("Tavern Cross", "3579")]

FORM = [
    ("Applicant name", "Rhona Pratchett"),
    ("Site", "Tavish Moor quarry"),
    ("Permit number", "TM-58263"),
    ("Inspection date", "26 August 2025"),
    ("Inspector", "Dawit Kessa"),
]

SCAN_CLEAN = [
    "Water samples from the Grenmouth reservoir are taken every Tuesday at the north intake.",
    "The reservoir's chief chemist, Anwen Pryce, signs off each sample before it is sent to the "
    "laboratory at Calderbrook. A sample that shows more than 0.3 milligrams of manganese per litre "
    "is taken again within 24 hours.",
]
SCAN_NOISY = [
    "Visitors to the Thornbury seed vault must register at the gatehouse no later than 9 in the morning.",
    "The vault holds 4,872 seed varieties in cold storage at minus 18 degrees. Its curator, Bram "
    "Hesketh, approves every withdrawal of seed for research, and a withdrawal larger than 250 grams "
    "needs the approval of the vault trustees.",
]
SCAN_TABLE = [  # Pellworth depot fuel use, litres: vehicle, March, April
    ("Vehicle", "March", "April"),
    ("Tractor VK-3", "2846", "3275"),
    ("Grader MP-7", "4592", "4938"),
    ("Truck HD-2", "6327", "5784"),
]

# Depot stock in tonnes (material, opening, closing): the same table as Word, Markdown, CSV,
# PowerPoint and Excel,
# each with its own numbers, so that a hit is in the document asked about.
STOCK_HEADER = ("Material", "Opening stock", "Closing stock")
RAVENSBY_ROWS = [("Crushed granite", "8425", "7963"), ("Washed sand", "3972", "4286"), ("Road salt", "2659", "5348")]
SALLOWFIELD_ROWS = [("Crushed granite", "6724", "6359"), ("Washed sand", "4837", "5293"), ("Road salt", "3286", "7425")]
COPPERDALE_ROWS = [("Crushed granite", "9254", "8679"), ("Washed sand", "2968", "3547"), ("Road salt", "4523", "6892")]
BRENTMOOR_ROWS = [("Crushed granite", "7386", "6942"), ("Washed sand", "5427", "4859"), ("Road salt", "2738", "6574")]
ASHCOMBE_ROWS = [("Crushed granite", "5962", "5378"), ("Washed sand", "3654", "3289"), ("Road salt", "2593", "7268")]


# ---------------------------------------------------------------------------
# Builders
# ---------------------------------------------------------------------------

def _styles():
    from reportlab.lib.styles import getSampleStyleSheet

    return getSampleStyleSheet()


def _grid(header_rows: int = 1):
    from reportlab.lib import colors
    from reportlab.platypus import TableStyle

    return TableStyle([
        ("GRID", (0, 0), (-1, -1), 0.5, colors.black),
        ("BACKGROUND", (0, 0), (-1, header_rows - 1), colors.lightgrey),
    ])


def _pdf(story: list, **kwargs) -> bytes:
    from reportlab.lib.pagesizes import A4
    from reportlab.platypus import SimpleDocTemplate

    out = io.BytesIO()
    SimpleDocTemplate(out, pagesize=A4, invariant=1, **kwargs).build(story)
    return out.getvalue()


def table_simple() -> Document:
    from reportlab.platypus import Paragraph, Spacer, Table

    s = _styles()
    content = _pdf([
        Paragraph("Kestrel Works production report", s["Title"]),
        Paragraph("Units produced per quarter by the Kestrel Works assembly line, counted at final inspection.",
                  s["BodyText"]),
        Spacer(1, 12),
        Table([("Component", "Q1", "Q2", "Q3", "Q4"), *OUTPUT_ROWS], style=_grid()),
    ])
    return Document(
        "hard-table-simple.pdf", "pdf", "table", content,
        checks=tuple(Check("near", row[0], row[3]) for row in OUTPUT_ROWS) + (Check("present", "7836"),),
        questions=(
            Question("How many Tomrel pumps did the Kestrel Works line produce in the third quarter?", ("6283",)),
            Question("How many Corvex seals did Kestrel Works produce in Q4?", ("4267",)),
            Question("What was the first-quarter output of Wendar filters at Kestrel Works?", ("7354",)),
        ),
    )


def table_merged_header() -> Document:
    from reportlab.platypus import Paragraph, Spacer, Table

    s = _styles()
    data = [("Region", "2025", "", "2026", ""), ("", "H1", "H2", "H1", "H2"), *REGION_ROWS]
    style = _grid(header_rows=2)
    style.add("SPAN", (1, 0), (2, 0))
    style.add("SPAN", (3, 0), (4, 0))
    style.add("SPAN", (0, 0), (0, 1))
    content = _pdf([
        Paragraph("Harrowgate sales by region", s["Title"]),
        Paragraph("Thousand units sold by Harrowgate per half year.", s["BodyText"]),
        Spacer(1, 12),
        Table(data, style=style),
    ])
    return Document(
        "hard-table-merged-header.pdf", "pdf", "table-merged-header", content,
        checks=(Check("near", "Eastmarch", "574"), Check("near", "Quenby", "793"), Check("present", "2026")),
        questions=(
            Question("How many thousand units did Harrowgate sell in Eastmarch in the second half of 2026?", ("574",)),
            Question("What were Harrowgate's sales in Norvale in the first half of 2025?", ("382",)),
        ),
    )


def table_multipage() -> Document:
    from reportlab.platypus import Paragraph, Spacer, Table

    s = _styles()
    content = _pdf([
        Paragraph("Ashgrove press spare parts price list", s["Title"]),
        Paragraph("Unit prices in euros, valid from the first of January.", s["BodyText"]),
        Spacer(1, 12),
        Table([("Part code", "Description", "Unit price"), *PART_ROWS], style=_grid(), repeatRows=1),
    ])
    last = PART_ROWS[-1]
    return Document(
        "hard-table-multipage.pdf", "pdf", "table-multipage", content,
        checks=(Check("near", "KX-4473", "86.45"), Check("near", last[0], last[2]),
                Check("present", "Hydraulic seal kit for the Ashgrove press")),
        questions=(
            Question("What is the unit price of the hydraulic seal kit for the Ashgrove press?", ("86.45",)),
            Question("What does part KX-4473 for the Ashgrove press cost?", ("86.45",)),
        ),
    )


def two_column() -> Document:
    from reportlab.lib.pagesizes import A4
    from reportlab.lib.units import cm
    from reportlab.platypus import BaseDocTemplate, Frame, FrameBreak, PageTemplate, Paragraph

    s = _styles()
    width, height = A4
    gap, margin = 1 * cm, 2 * cm
    column = (width - 2 * margin - gap) / 2
    frames = [Frame(margin, margin, column, height - 2 * margin, id="left"),
              Frame(margin + column + gap, margin, column, height - 2 * margin, id="right")]
    out = io.BytesIO()
    document = BaseDocTemplate(out, pagesize=A4, invariant=1)
    document.addPageTemplates([PageTemplate(id="two", frames=frames)])
    story = [Paragraph("The Brindle harbour festival", s["Heading1"])]
    story += [Paragraph(text, s["BodyText"]) for text in COLUMN_ONE]
    story += [FrameBreak()] + [Paragraph(text, s["BodyText"]) for text in COLUMN_TWO]
    document.build(story)
    return Document(
        "hard-two-column.pdf", "pdf", "multi-column", out.getvalue(),
        checks=(Check("present", COLUMN_ONE[0]), Check("present", COLUMN_ONE[1]),
                Check("order", COLUMN_ONE[2], COLUMN_TWO[0]), Check("present", COLUMN_TWO[0])),
        questions=(
            Question("What colour are the lanterns at the Brindle harbour festival painted?",
                     ("painted in VERMAK green",)),
            Question("Where does the Brindle festival committee meet?", ("chapel of Saint Wendra",)),
            Question("Which building does the Brindle lantern procession leave from each evening?",
                     ("leaves the old customs house at dusk",)),
        ),
    )


def header_footer() -> Document:
    from reportlab.lib.pagesizes import A4
    from reportlab.lib.styles import ParagraphStyle
    from reportlab.platypus import PageBreak, Paragraph, Spacer

    s = _styles()
    width, height = A4

    def furniture(canvas, document) -> None:
        canvas.saveState()
        canvas.setFont("Helvetica", 9)
        canvas.drawString(72, height - 40, HEADER)
        canvas.drawString(72, 30, f"{FOOTER} - page {document.page}")
        canvas.restoreState()

    filler = " ".join(["The panel's procedures are set out in the group handbook and apply to every subsidiary."] * 26)
    story = [Paragraph("Halvorn Group audit panel charter", s["Title"]), Paragraph(HALVORN_PAGES[0], s["BodyText"]),
             Paragraph(filler, s["BodyText"]), Spacer(1, SPACER_BEFORE_BREAK),
             Paragraph(ACROSS_BREAK + ". " + ACROSS_TAIL, ParagraphStyle("Breakable", s["BodyText"], allowOrphans=1)),
             PageBreak(),
             Paragraph(HALVORN_PAGES[1], s["BodyText"]), PageBreak(), Paragraph(HALVORN_PAGES[2], s["BodyText"])]
    from reportlab.platypus import SimpleDocTemplate

    out = io.BytesIO()
    SimpleDocTemplate(out, pagesize=A4, invariant=1).build(story, onFirstPage=furniture, onLaterPages=furniture)
    return Document(
        "hard-header-footer.pdf", "pdf", "header-footer", out.getvalue(),
        # Fragments, not the whole lines: a running header split or re-punctuated still leaks.
        checks=(Check("absent", "Distribution limited"), Check("absent", "CONFIDENTIAL DRAFT"),
                Check("absent", "Revision 7"), Check("present", ACROSS_BREAK),
                Check("present", "chaired by Margit Tesk")),
        questions=(
            Question("Who chairs the Halvorn audit panel?", ("chaired by Margit Tesk",), "prose"),
            Question("Above what amount do Halvorn expense claims need two panel members' approval?",
                     ("above 2,875 euros need the written approval",), "prose"),
            Question("Where does the Halvorn audit panel keep its working papers?",
                     ("group archive at Dunmere",), "prose"),
        ),
    )


def _font(size: int):
    from PIL import ImageFont

    return ImageFont.load_default(size=size)


def chart() -> Document:
    from PIL import Image, ImageDraw
    from reportlab.platypus import Image as Picture
    from reportlab.platypus import Paragraph, Spacer

    image = Image.new("RGB", (1400, 900), "white")
    draw = ImageDraw.Draw(image)
    draw.line((120, 780, 1340, 780), fill="black", width=3)
    draw.line((120, 80, 120, 780), fill="black", width=3)
    top = max(int(v) for _, v in CHART)
    for i, (site, value) in enumerate(CHART):
        x = 180 + i * 230
        bar = int(int(value) / top * 600)
        draw.rectangle((x, 780 - bar, x + 140, 780), fill=(70, 110, 160))
        draw.text((x + 10, 780 - bar - 50), value, fill="black", font=_font(36))
        draw.text((x, 800), site, fill="black", font=_font(30))
    picture = io.BytesIO()
    image.save(picture, format="PNG")
    picture.seek(0)
    s = _styles()
    content = _pdf([
        Paragraph("Visitor numbers at the Calder trail sites", s["Title"]),
        Paragraph("The chart shows the visitors counted at each Calder trail site during 2025, as recorded "
                  "by the gate counters.", s["BodyText"]),
        Spacer(1, 12),
        Picture(picture, width=420, height=270),
        Paragraph("Figure 1. Visitors per Calder trail site in 2025.", s["Italic"]),
    ])
    return Document(
        "hard-chart.pdf", "pdf", "chart", content,
        checks=(Check("near", "Ferrow", "3857"), Check("near", "Hask", "4352"), Check("present", "2286")),
        questions=(
            Question("How many visitors did the Ferrow site of the Calder trail record in 2025?", ("3857",)),
            Question("Which Calder trail site had 4352 visitors in 2025?", ("Hask",)),
            Question("How many visitors were counted at Tavern Cross on the Calder trail in 2025?", ("3579",)),
        ),
        image_text="\n".join(f"{site} {value}" for site, value in CHART),
    )


def form() -> Document:
    from reportlab.lib.pagesizes import A4
    from reportlab.pdfgen.canvas import Canvas

    width, height = A4
    out = io.BytesIO()
    canvas = Canvas(out, pagesize=A4, invariant=1)
    canvas.setFont("Helvetica-Bold", 18)
    canvas.drawString(72, height - 80, "Quarry inspection record")
    y = height - 140
    for label, value in FORM:
        canvas.rect(72, y - 10, 160, 30)
        canvas.rect(232, y - 10, 290, 30)
        canvas.setFont("Helvetica-Bold", 11)
        canvas.drawString(80, y, label)
        canvas.setFont("Helvetica", 11)
        canvas.drawString(240, y, value)
        y -= 40
    canvas.setFont("Helvetica", 10)
    canvas.drawString(72, y - 20, "Signed on behalf of the county minerals office.")
    canvas.save()
    return Document(
        "hard-form.pdf", "pdf", "form", out.getvalue(),
        checks=(Check("near", "Permit number", "TM-58263"), Check("near", "Inspector", "Dawit Kessa"),
                Check("present", "Tavish Moor quarry")),
        questions=(
            Question("What is the permit number on the Tavish Moor quarry inspection record?", ("TM-58263",)),
            Question("Who inspected the Tavish Moor quarry?", ("Dawit Kessa",)),
        ),
    )


def _text_page(title: str, paragraphs: list[str], dpi: int = 200, ink=(0, 0, 0)):
    from PIL import Image, ImageDraw

    scale = dpi / 150
    image = Image.new("RGB", (int(1240 * scale), int(1754 * scale)), "white")
    draw = ImageDraw.Draw(image)
    margin, width = int(100 * scale), int(1040 * scale)
    draw.text((margin, int(120 * scale)), title, fill=ink, font=_font(int(44 * scale)))
    font, y = _font(int(30 * scale)), int(240 * scale)
    for paragraph in paragraphs:
        line = ""
        for word in paragraph.split():
            if draw.textlength(f"{line} {word}".strip(), font=font) > width:
                draw.text((margin, y), line, fill=ink, font=font)
                y, line = y + int(48 * scale), word
            else:
                line = f"{line} {word}".strip()
        draw.text((margin, y), line, fill=ink, font=font)
        y += int(80 * scale)
    return image


def _scan_pdf(*pages, dpi: float) -> bytes:
    out = io.BytesIO()
    # Fixed dates: the same bytes every build, so a re-upload is the same document (same content hash).
    stamp = time.gmtime(1767312000)  # 2026-01-02T00:00:00Z
    pages[0].save(out, format="PDF", resolution=dpi, save_all=True, append_images=list(pages[1:]),
                  creationDate=stamp, modDate=stamp)
    return out.getvalue()


def scan_clean() -> Document:
    page = _text_page("Grenmouth reservoir sampling", SCAN_CLEAN, dpi=200)
    return Document(
        "hard-scan-clean.pdf", "pdf-scan", "prose", _scan_pdf(page, dpi=200.0),
        checks=(Check("present", "taken every Tuesday at the north intake"), Check("present", "Anwen Pryce")),
        questions=(
            Question("When are water samples taken from the Grenmouth reservoir?",
                     ("taken every Tuesday at the north intake",)),
            Question("Who signs off the Grenmouth reservoir water samples?", ("Anwen Pryce",)),
        ),
        image_text="\n".join(["Grenmouth reservoir sampling", *SCAN_CLEAN]),
    )


def scan_noisy() -> Document:
    from PIL import ImageFilter

    page = _text_page("Thornbury seed vault", SCAN_NOISY, dpi=150, ink=(70, 70, 70))
    rng = random.Random(11)
    pixels = page.load()
    for _ in range(page.width * page.height // 60):
        x, y = rng.randrange(page.width), rng.randrange(page.height)
        pixels[x, y] = (rng.randint(90, 200),) * 3
    page = page.rotate(1.2, expand=True, fillcolor="white").filter(ImageFilter.GaussianBlur(0.7))
    return Document(
        "hard-scan-noisy.pdf", "pdf-scan", "prose", _scan_pdf(page, dpi=150.0),
        checks=(Check("present", "4,872 seed varieties"), Check("present", "Bram Hesketh")),
        questions=(
            Question("How many seed varieties does the Thornbury seed vault hold?", ("4,872 seed varieties",)),
            Question("Who approves withdrawals of seed from the Thornbury vault?", ("Bram Hesketh",)),
        ),
        image_text="\n".join(["Thornbury seed vault", *SCAN_NOISY]),
    )


def scan_table() -> Document:
    from PIL import Image, ImageDraw

    image = Image.new("RGB", (1654, 2339), "white")  # A4 at 200 dpi
    draw = ImageDraw.Draw(image)
    draw.text((140, 160), "Pellworth depot fuel use (litres)", fill="black", font=_font(56))
    x0, y0, widths, height = 140, 320, (560, 340, 340), 90
    for r, row in enumerate(SCAN_TABLE):
        x = x0
        for c, cell in enumerate(row):
            draw.rectangle((x, y0 + r * height, x + widths[c], y0 + (r + 1) * height), outline="black", width=3)
            draw.text((x + 20, y0 + r * height + 22), cell, fill="black", font=_font(40))
            x += widths[c]
    return Document(
        "hard-scan-table.pdf", "pdf-scan", "table", _scan_pdf(image, dpi=200.0),
        checks=(Check("near", "Grader MP-7", "4938"), Check("near", "Truck HD-2", "6327"), Check("present", "Tractor VK-3")),
        questions=(
            Question("How many litres of fuel did grader MP-7 at the Pellworth depot use in April?", ("4938",)),
            Question("What was the March fuel use of truck HD-2 at Pellworth?", ("6327",)),
        ),
        image_text="\n".join(["Pellworth depot fuel use (litres)", *(" ".join(row) for row in SCAN_TABLE)]),
    )


def _stock_checks(rows) -> tuple[Check, ...]:
    return tuple(Check("near", material, closing) for material, _, closing in rows)


def docx_table() -> Document:
    from docx import Document as WordDocument

    word = WordDocument()
    word.add_heading("Ravensby quarry depot stock", level=0)
    word.add_paragraph("Stock held at the Ravensby quarry depot, in tonnes, at the start and end of the winter.")
    table = word.add_table(rows=len(RAVENSBY_ROWS) + 1, cols=3)
    for r, row in enumerate([STOCK_HEADER, *RAVENSBY_ROWS]):
        for c, cell in enumerate(row):
            table.cell(r, c).text = cell
    word.add_paragraph("Counts are taken by the depot foreman on the last working day of each month.")
    out = io.BytesIO()
    word.save(out)
    return Document(
        "hard-docx-table.docx", "docx", "table", out.getvalue(), checks=_stock_checks(RAVENSBY_ROWS),
        questions=(
            Question("What was the closing stock of road salt at the Ravensby quarry depot?", ("5348",)),
            Question("How many tonnes of crushed granite did the Ravensby depot hold at the start of the winter?",
                     ("8425",)),
        ),
    )


def markdown_table() -> Document:
    rows = [STOCK_HEADER, ("---", "---", "---"), *SALLOWFIELD_ROWS]
    text = ("# Sallowfield depot stock\n\nStock held at the Sallowfield depot, in tonnes, at the start and end "
            "of the winter.\n\n" + "\n".join("| " + " | ".join(r) + " |" for r in rows) + "\n")
    return Document(
        "hard-markdown-table.md", "md", "table", text.encode(), checks=_stock_checks(SALLOWFIELD_ROWS),
        questions=(
            Question("How much washed sand did the Sallowfield depot hold at the start of the winter?", ("4837",)),
            Question("What was the Sallowfield depot's closing stock of road salt?", ("7425",)),
        ),
    )


def csv_table() -> Document:
    rows = [("Depot", *STOCK_HEADER), *(("Copperdale", *row) for row in COPPERDALE_ROWS)]
    text = "\n".join(",".join(r) for r in rows) + "\n"
    return Document(
        "hard-csv-table.csv", "csv", "table", text.encode(), checks=_stock_checks(COPPERDALE_ROWS),
        questions=(
            Question("What was the Copperdale depot's closing stock of road salt in tonnes?", ("6892",)),
            Question("How much washed sand did the Copperdale depot open the winter with?", ("2968",)),
        ),
    )


def pptx_table() -> Document:
    """A briefing deck: the table on the second slide, under a title, as a deck holds one."""
    from pptx import Presentation
    from pptx.util import Inches

    deck = Presentation()
    first = deck.slides.add_slide(deck.slide_layouts[0])
    first.shapes.title.text = "Brentmoor depot winter briefing"
    first.placeholders[1].text = "Stock held at the Brentmoor depot, in tonnes, at the start and end of the winter."
    second = deck.slides.add_slide(deck.slide_layouts[5])  # title only
    second.shapes.title.text = "Brentmoor depot stock"
    rows = [STOCK_HEADER, *BRENTMOOR_ROWS]
    shape = second.shapes.add_table(len(rows), 3, Inches(0.5), Inches(1.8), Inches(9), Inches(2.4))
    for r, row in enumerate(rows):
        for c, cell in enumerate(row):
            shape.table.cell(r, c).text = cell
    out = io.BytesIO()
    deck.save(out)
    return Document(
        "hard-pptx-table.pptx", "pptx", "table", out.getvalue(), checks=_stock_checks(BRENTMOOR_ROWS),
        questions=(
            Question("What was the closing stock of washed sand at the Brentmoor depot?", ("4859",)),
            Question("How many tonnes of road salt did the Brentmoor depot hold at the start of the winter?", ("2738",)),
        ),
    )


def xlsx_table() -> Document:
    """A workbook whose first sheet is a note and whose second holds the table."""
    from openpyxl import Workbook

    book = Workbook()
    notes = book.active
    notes.title = "Notes"
    notes.append(["Stock held at the Ashcombe depot, in tonnes, at the start and end of the winter."])
    stock = book.create_sheet("Ashcombe stock")
    for row in [STOCK_HEADER, *ASHCOMBE_ROWS]:
        stock.append(row)
    out = io.BytesIO()
    book.save(out)
    return Document(
        "hard-xlsx-table.xlsx", "xlsx", "table", out.getvalue(), checks=_stock_checks(ASHCOMBE_ROWS),
        questions=(
            Question("What was the Ashcombe depot's closing stock of road salt?", ("7268",)),
            Question("How much crushed granite did the Ashcombe depot open the winter with?", ("5962",)),
        ),
    )


def documents() -> list[Document]:
    return [table_simple(), table_merged_header(), table_multipage(), two_column(), header_footer(), chart(),
            form(), scan_clean(), scan_noisy(), scan_table(), docx_table(), markdown_table(), csv_table(),
            pptx_table(), xlsx_table()]


def load_private(manifest: Path) -> list[Document]:
    """The owner's own hard pages, in the shape the module docstring shows."""
    spec = yaml.safe_load(manifest.read_text())
    loaded = []
    for entry in spec["documents"]:
        path = manifest.parent / entry["file"]
        loaded.append(Document(
            filename=path.name, file_type=entry["file_type"], element=entry["element"], content=path.read_bytes(),
            checks=tuple(Check(c["kind"], c["first"], c.get("second", "")) for c in entry.get("checks", [])),
            questions=tuple(Question(q["question"], tuple(q["evidence"]), q.get("element"))
                            for q in entry.get("questions", [])),
            image_text=entry.get("image_text", ""),
        ))
    return loaded


def suite(name: str, docs: list[Document], set_name: str = "hard") -> dict:
    """The documents' questions as a queries.yaml suite, judged by file and by evidence."""
    return {
        "name": name,
        "document_type": "all",
        "metrics_only": True,
        "set": set_name,
        "queries": [
            {
                "question": q.question,
                "expect_abstention": False,
                "relevant_docs": [d.filename],
                "evidence": list(q.evidence),
                "file_type": d.file_type,
                "element": q.element or d.element,
            }
            for d in docs for q in d.questions
        ],
    }
