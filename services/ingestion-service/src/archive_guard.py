"""
Refuses a zip archive before any reader opens it, unless it is an Office file within limits.

Office files (.docx, .pptx, .xlsx, .odt) are zip archives of XML, and their readers
(python-docx, python-pptx, openpyxl, under Docling) load parts whole. Every zip is looked at,
whatever its name, because Docling picks a reader from the content. A zip that Docling does not
recognise as a format is not refused by Docling: it unpacks it and converts each member as a
document of its own, so an archive inside it would be read unchecked.

A zip passes only if all of the following hold:
- It has at most `max_members` parts.
- Its parts unpack to at most `max_unpacked_bytes` in all.
- Each part is stored or deflated, not encrypted, and unpacks to exactly the size it declares.
  This is measured by inflating it here in bounded steps.
- It has the structure by which Docling recognises a Word, Excel or PowerPoint file, or it is
  an OpenDocument text file. These are the members `_detect_office_mime_from_zip` looks for.

A file named .docx, .pptx, .xlsx or .odt that is not a zip is refused as well.

Declared sizes alone are no bound on memory. Python's zipfile trims a member to its declared
size only after inflating it, and `ZipFile.read`, which the readers call, inflates a whole
member in one step. A 400 KiB part that declares 100 bytes takes 800 MiB to read. Hence the
real sizes are measured here.

Both writers of document objects come through here: uploads (document-service) and data-loader,
which writes to the object store directly.
"""

from __future__ import annotations

import math
import struct
import zipfile
import zlib
from pathlib import Path
from typing import BinaryIO

OFFICE_SUFFIXES = frozenset({".docx", ".pptx", ".xlsx", ".odt"})
# The members by which Docling tells a Word, Excel and PowerPoint file from any other zip.
OOXML_MAIN_PARTS = frozenset({"word/document.xml", "xl/workbook.xml", "ppt/presentation.xml"})
ODT_MIMETYPE = b"application/vnd.oasis.opendocument.text"

_STEP = 1024 * 1024  # most bytes inflated, or read, at once
_LOCAL_HEADER = struct.Struct("<4s22xHH")  # signature …, file name length, extra field length


class UnsafeDocumentError(ValueError):
    """The file is not one ingestion will open; a retry would find the same bytes."""


def refuse_unsafe_archive(path: Path, *, max_unpacked_bytes: int, max_members: int) -> None:
    """Raise UnsafeDocumentError unless [path] is not a zip, or is an Office file within limits."""
    named_office = path.suffix.lower() in OFFICE_SUFFIXES
    if not named_office and not zipfile.is_zipfile(path):
        return
    kind = f"The {path.suffix.lower()} file" if path.suffix else "The file"
    try:
        with zipfile.ZipFile(path) as archive, path.open("rb") as raw:
            members = archive.infolist()
            if len(members) > max_members:
                raise UnsafeDocumentError(
                    f"{kind} holds {len(members)} parts; at most {max_members} are read."
                )
            declared = sum(member.file_size for member in members)
            if declared > max_unpacked_bytes:
                raise UnsafeDocumentError(
                    f"{kind} would unpack to {_mib(declared)}; "
                    f"at most {_mib(max_unpacked_bytes)} is read."
                )
            for member in members:
                _refuse_unless_as_declared(raw, member, kind)
            if not _is_office_file(archive):
                raise UnsafeDocumentError(
                    f"{kind} is a zip archive, not a Word, PowerPoint, Excel or "
                    "OpenDocument text file."
                )
    except UnsafeDocumentError:
        raise
    except (zipfile.BadZipFile, zipfile.LargeZipFile, OSError, EOFError, ValueError) as e:
        # A file that is not a zip or is cut short; a member name that is not UTF-8.
        reason = f"{kind} is not a readable Office file ({type(e).__name__})."
        raise UnsafeDocumentError(reason) from e


def _refuse_unless_as_declared(raw: BinaryIO, member: zipfile.ZipInfo, kind: str) -> None:
    """Inflate [member] from the archive's bytes in bounded steps: it must unpack to its size."""
    if member.flag_bits & 0x1:
        raise UnsafeDocumentError(f"{kind} has an encrypted part.")
    if member.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
        raise UnsafeDocumentError(
            f"{kind} has a part packed with method {member.compress_type}; "
            "only stored and deflated parts are read."
        )
    raw.seek(member.header_offset)
    signature, name_length, extra_length = _LOCAL_HEADER.unpack(raw.read(_LOCAL_HEADER.size))
    if signature != b"PK\x03\x04":
        raise zipfile.BadZipFile("local header missing")
    raw.seek(name_length + extra_length, 1)

    inflater = zlib.decompressobj(-zlib.MAX_WBITS) if member.compress_type else None
    unpacked, left = 0, member.compress_size
    while left > 0 or (inflater is not None and inflater.unconsumed_tail):
        if inflater is not None and inflater.unconsumed_tail:
            chunk = inflater.unconsumed_tail
        else:
            chunk = raw.read(min(_STEP, left))
            if not chunk:
                raise EOFError("archive cut short")
            left -= len(chunk)
        unpacked += len(inflater.decompress(chunk, _STEP)) if inflater is not None else len(chunk)
        if unpacked > member.file_size:
            raise UnsafeDocumentError(f"{kind} has a part that holds more than it declares.")
        if inflater is not None and inflater.eof:
            break
    if unpacked != member.file_size or (inflater is not None and not inflater.eof):
        raise UnsafeDocumentError(f"{kind} has a part that holds less than it declares.")


def _is_office_file(archive: zipfile.ZipFile) -> bool:
    names = set(archive.namelist())
    if names & OOXML_MAIN_PARTS:
        return True
    if "mimetype" not in names or archive.getinfo("mimetype").file_size > 64:
        return False
    return archive.read("mimetype").strip() == ODT_MIMETYPE  # size measured above: ≤ 64 bytes


def _mib(size: int) -> str:
    """[size] in MiB to a tenth, rounded up: a size past a limit never reads as the limit."""
    tenths = math.ceil(size * 10 / (1024 * 1024))
    return f"{tenths // 10} MiB" if tenths % 10 == 0 else f"{tenths / 10:.1f} MiB"
