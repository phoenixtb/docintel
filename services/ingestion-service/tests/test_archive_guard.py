"""
The zip-archive guard: what it refuses before any reader opens a file.
"""

import io
import struct
import zipfile

import pytest
from docx import Document as WordDocument

from src.archive_guard import UnsafeDocumentError, refuse_unsafe_archive

MiB = 1024 * 1024
LIMITS = {"max_unpacked_bytes": 1 * MiB, "max_members": 50}
WORD = {"[Content_Types].xml": b"<Types/>", "word/document.xml": b"<w:document/>"}
NOT_OFFICE = r"is a zip archive, not a Word, PowerPoint, Excel or OpenDocument text file\.$"


def archive(path, parts, method=zipfile.ZIP_DEFLATED):
    with zipfile.ZipFile(path, "w", method) as z:
        for name, data in parts.items():
            z.writestr(name, data)
    return path


def declare(path, size):
    """Make the archive's only member declare [size] bytes, in both of its headers."""
    data = bytearray(path.read_bytes())
    struct.pack_into("<I", data, data.find(b"PK\x03\x04") + 22, size)
    struct.pack_into("<I", data, data.find(b"PK\x01\x02") + 24, size)
    path.write_bytes(bytes(data))
    return path


def refused(path, pattern):
    with pytest.raises(UnsafeDocumentError, match=pattern):
        refuse_unsafe_archive(path, **LIMITS)


def test_real_word_powerpoint_and_excel_files_are_left_alone(tmp_path):
    from openpyxl import Workbook
    from pptx import Presentation

    word = WordDocument()
    word.add_paragraph("Thirty days a year.")
    word.save(tmp_path / "policy.docx")
    Presentation().save(tmp_path / "deck.pptx")
    Workbook().save(tmp_path / "book.xlsx")

    for name in ("policy.docx", "deck.pptx", "book.xlsx"):
        refuse_unsafe_archive(tmp_path / name, **LIMITS)


@pytest.mark.parametrize("name", ["letter.docx", "LETTER.DOCX", "notes.md"])
def test_an_office_file_within_the_limits_is_left_alone_whatever_its_name(tmp_path, name):
    parts = {**WORD, "word/media/filler.xml": b"x" * (MiB - 100)}
    refuse_unsafe_archive(archive(tmp_path / name, parts), **LIMITS)
    stored = archive(tmp_path / f"stored-{name}", parts, method=zipfile.ZIP_STORED)
    refuse_unsafe_archive(stored, **LIMITS)


def test_an_opendocument_text_file_is_left_alone_and_another_opendocument_is_refused(tmp_path):
    text = archive(tmp_path / "a.odt", {"mimetype": b"application/vnd.oasis.opendocument.text"})
    refuse_unsafe_archive(text, **LIMITS)

    spreadsheet = b"application/vnd.oasis.opendocument.spreadsheet"
    refused(archive(tmp_path / "b.odt", {"mimetype": spreadsheet}), NOT_OFFICE)


def test_an_archive_declaring_more_than_the_limit_in_all_is_refused(tmp_path):
    # Each part is within the limit; together they are not. A few KiB on disk.
    sheets = {f"xl/worksheets/sheet{i}.xml": b"0" * (MiB // 2 - 2) for i in range(3)}
    path = archive(tmp_path / "book.xlsx", {"xl/workbook.xml": b"<w/>", **sheets})
    assert path.stat().st_size < 64 * 1024

    refused(path, r"^The \.xlsx file would unpack to 1\.5 MiB; at most 1 MiB is read\.$")


def test_an_archive_with_more_parts_than_the_limit_is_refused(tmp_path):
    slides = {f"ppt/slides/slide{i}.xml": b"" for i in range(50)}
    path = archive(tmp_path / "deck.pptx", {"ppt/presentation.xml": b"<p/>", **slides})

    refused(path, r"^The \.pptx file holds 51 parts; at most 50 are read\.$")


def test_a_part_that_holds_more_than_it_declares_is_refused_without_inflating_it_whole(tmp_path):
    # ZipFile.read would inflate all 64 MiB before trimming to the 100 bytes declared.
    path = tmp_path / "liar.docx"
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        with z.open("word/document.xml", "w") as part:
            for _ in range(64):
                part.write(b"0" * MiB)
    declare(path, 100)

    refused(path, r"^The \.docx file has a part that holds more than it declares\.$")


def test_a_part_that_holds_less_than_it_declares_is_refused(tmp_path):
    path = declare(archive(tmp_path / "short.docx", {"word/document.xml": b"<w:document/>"}), 5000)

    refused(path, r"^The \.docx file has a part that holds less than it declares\.$")


def test_a_zip_of_other_files_is_refused_whatever_its_name(tmp_path):
    # Docling would unpack it and convert each member, the inner Word file unchecked.
    inner = io.BytesIO()
    archive(inner, WORD)
    for name in ("bundle.md", "bundle.docx", "bundle"):
        path = archive(tmp_path / name, {"a.docx": inner.getvalue(), "b.md": b"# B"})
        refused(path, NOT_OFFICE)


def test_an_encrypted_part_is_refused(tmp_path):
    path = archive(tmp_path / "locked.docx", WORD)
    data = bytearray(path.read_bytes())
    data[data.find(b"PK\x01\x02") + 8] |= 0x1  # general purpose flag, bit 0: encrypted
    path.write_bytes(bytes(data))

    refused(path, r"^The \.docx file has an encrypted part\.$")


def test_a_part_packed_another_way_than_stored_or_deflated_is_refused(tmp_path):
    path = archive(tmp_path / "packed.docx", WORD, method=zipfile.ZIP_BZIP2)

    refused(path, r"^The \.docx file has a part packed with method 12; only stored and deflated")


def test_a_part_name_that_is_not_utf8_is_refused_not_failed(tmp_path):
    path = archive(tmp_path / "names.pptx", {"ppt/presentation.xml": b"<p/>"})
    data = bytearray(path.read_bytes())
    central = data.find(b"PK\x01\x02")
    data[central + 8] |= 0x08  # flag bit 11 (0x0800) set below: the name is UTF-8
    data[central + 9] |= 0x08
    name_at = central + 46
    data[name_at : name_at + 2] = b"\xff\xfe"
    path.write_bytes(bytes(data))

    refused(path, r"^The \.pptx file is not a readable Office file \(UnicodeDecodeError\)\.$")


@pytest.mark.parametrize("content", [b"%PDF-1.7 no zip", b"plain words", b"PK\x03\x04 cut short"])
def test_a_file_named_as_an_office_file_that_is_not_a_zip_is_refused(tmp_path, content):
    for name in ("letter.docx", "letter.odt"):
        path = tmp_path / name
        path.write_bytes(content)

        refused(path, r"file is not a readable Office file \(BadZipFile\)\.$")


@pytest.mark.parametrize(
    "name,content",
    [
        ("policy.txt", b"Thirty days a year."),
        ("report.pdf", b"%PDF-1.7\n%%EOF"),
        ("notes.md", b"# Leave\n\nThirty days."),
        ("no-extension", b"words"),
    ],
)
def test_a_file_that_is_neither_a_zip_nor_named_as_an_office_file_is_left_alone(
    tmp_path, name, content
):
    path = tmp_path / name
    path.write_bytes(content)

    refuse_unsafe_archive(path, **LIMITS)
