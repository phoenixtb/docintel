"""
Evidence metrics: whether the text that answers a question survived ingestion and was
retrieved, rather than whether any chunk of the right file was.

A question names its evidence as alternative spans copied from the passage that answers it
(`evidence`, or the older `relevant_text`); any one span is enough. A span is held by a text
when it occurs in it after both are normalised: case, whitespace, dashes, quotes and
hyphenation at line ends do not count, because parsers differ in exactly those.

Sources in an answer carry only the first 600 characters of a chunk, so the harness reads
the tenant's chunks from the index once per run (index_snapshot.py) and judges evidence on
their full text, joined by chunk id.

A hard-page document also carries parse checks in the manner of olmOCR-Bench: a text is
present, a text is absent (a running header), two texts keep their reading order, two texts
stay close in one chunk (a table cell beside its row label).

Pure functions: no network, no clock. The bootstrap uses a fixed seed.
"""

from __future__ import annotations

import random
import re
import unicodedata
from collections.abc import Iterable, Sequence
from dataclasses import dataclass

BUDGET_WORDS = 1000
NEAR_CHARS = 200
BOOTSTRAP_RESAMPLES = 1000

_DASHES = dict.fromkeys(map(ord, "\u2010\u2011\u2012\u2013\u2014\u2015\u2212"), "-")
_QUOTES = {ord(c): "'" for c in "\u2018\u2019\u201a\u201b\u2032"} | {ord(c): '"' for c in "\u201c\u201d\u201e\u201f\u2033"}
_INVISIBLE = dict.fromkeys(map(ord, "\u00ad\u200b\u200c\u200d\ufeff"), None)
_LINE_END_HYPHEN = re.compile(r"(?<=[a-z])-\s*\n\s*(?=[a-z])")
_SPACE = re.compile(r"\s+")


def normalise(text: str) -> str:
    text = unicodedata.normalize("NFKC", text).translate(_INVISIBLE).translate(_DASHES).translate(_QUOTES)
    text = _LINE_END_HYPHEN.sub("", text.lower())
    return _SPACE.sub(" ", text).strip()


def _pattern(wanted: str) -> re.Pattern[str]:
    """
    A normalised span as a pattern. A span that starts or ends with a digit stands as a whole
    number: "4938" is not found in "45924938" (two table cells run together) nor in "4938.5", and
    "4,275.00" not in "14,275.00"; a CSV row's "4523,6892" still holds "6892". Other spans match anywhere, so a prefix such as
    "strictly prohib" still finds "strictly prohibited".
    """
    before = after = ""
    if wanted[:1].isdigit():
        before = r"(?<!\d)(?<!\d\.)"
        if re.match(r"\d{3}(?!\d)", wanted):  # "938" may be the last group of "4,938"
            before += r"(?<!\d,)"
    if wanted[-1:].isdigit():
        # A comma joins a number only before exactly three digits ("4,938"); otherwise it
        # separates values, as in a CSV row ("4523,6892").
        after = r"(?!\d)(?!\.\d)(?!,\d{3}(?!\d))"
    return re.compile(before + re.escape(wanted) + after)


def _starts(normalised_text: str, wanted: str) -> list[int]:
    return [m.start() for m in _pattern(wanted).finditer(normalised_text)] if wanted else []


def _in(normalised_text: str, wanted: str) -> bool:
    return bool(wanted) and _pattern(wanted).search(normalised_text) is not None


def holds(text: str, span: str) -> bool:
    return _in(normalise(text), normalise(span))


@dataclass(frozen=True)
class Chunk:
    id: str
    document_id: str
    filename: str
    order: int  # position in its document: chunk index, else split id
    page: int | None
    extraction_path: str | None
    content: str


def names(filename: str, relevant_docs: Sequence[str]) -> bool:
    """A file is one a question names: no names, or a `relevant_docs` pattern in its filename."""
    return not relevant_docs or any(p.lower() in (filename or "").lower() for p in relevant_docs)


def question_evidence(
    sources: Sequence[dict],
    chunks_by_id: dict[str, Chunk],
    spans: Sequence[str],
    relevant_docs: Sequence[str] = (),
    k: int = 5,
    budget_words: int = BUDGET_WORDS,
) -> dict:
    """
    Evidence among what was retrieved, judged on full chunk text and only in the documents the
    question names (a number of one table found in another does not count).

    hit: a span is in one of the top k chunks. rank: the first such chunk's rank.
    at_budget: a span is within the first `budget_words` words of the retrieved chunks joined in
    rank order, so that a parser making longer chunks gains nothing from them.
    A source whose chunk the index does not have is judged on its preview.
    """
    wanted = [w for w in (normalise(span) for span in spans) if w]
    rank, at_budget, left = None, False, budget_words
    for position, source in enumerate(sources[:k], 1):
        chunk = chunks_by_id.get(source.get("chunk_id") or "")
        text = normalise(chunk.content if chunk else source.get("content") or "")
        words = text.split(" ") if text else []
        counted = names(source.get("filename") or "", relevant_docs)
        if counted and rank is None and any(_in(text, w) for w in wanted):
            rank = position
        if counted and left > 0 and any(_in(" ".join(words[:left]), w) for w in wanted):
            at_budget = True
        left -= len(words)
    return {"hit": rank is not None, "rank": rank, "at_budget": at_budget}


def texts_by_file(chunks: Iterable[Chunk]) -> dict[str, list[str]]:
    """The tenant's chunks normalised once, by filename, for every `preserved` question."""
    by_file: dict[str, list[str]] = {}
    for chunk in chunks:
        by_file.setdefault(chunk.filename, []).append(normalise(chunk.content))
    return by_file


def preserved(spans: Sequence[str], relevant_docs: Sequence[str], by_file: dict[str, list[str]]) -> bool:
    """A span survived ingestion: a chunk of a named document (any, when none is named) holds it."""
    wanted = [w for w in (normalise(span) for span in spans) if w]
    return any(
        _in(text, w)
        for filename, texts in by_file.items() if names(filename, relevant_docs)
        for text in texts for w in wanted
    )


@dataclass(frozen=True)
class Check:
    """One parse check of a document. `second` is used by `order` and `near`."""

    kind: str  # present | absent | order | near
    first: str
    second: str = ""

    def describe(self) -> str:
        return {
            "present": f"has {self.first!r}",
            "absent": f"does not have {self.first!r}",
            "order": f"has {self.first!r} before {self.second!r}",
            "near": f"has {self.first!r} within {NEAR_CHARS} characters of {self.second!r} in one chunk",
        }[self.kind]


def run_check(check: Check, chunks: Sequence[Chunk]) -> bool:
    ordered = sorted(chunks, key=lambda c: c.order)
    texts = [normalise(c.content) for c in ordered]
    first, second = normalise(check.first), normalise(check.second)
    if check.kind == "present":
        return any(_in(t, first) for t in texts)
    if check.kind == "absent":
        return bool(texts) and not any(_in(t, first) for t in texts)
    if check.kind == "order":
        joined = " ".join(texts)
        a, b = _starts(joined, first), _starts(joined, second)
        return bool(a) and bool(b) and a[0] + len(first) <= b[0]
    if check.kind == "near":
        return any(
            abs(a - b) <= NEAR_CHARS
            for text in texts for a in _starts(text, first) for b in _starts(text, second)
        )
    raise ValueError(f"unknown check kind: {check.kind}")


# Paths of pages read by OCR or the vision model (ingestion-service's per-page router).
ESCALATED_PATHS = ("tesseract", "tesseract_fallback", "vlm")


def document_stats(chunks: Sequence[Chunk]) -> dict:
    """Chunk count and length, and the share of pages read by OCR or the vision model."""
    words = [len(c.content.split()) for c in chunks]
    pages = {c.page for c in chunks if c.page is not None}
    escalated = {c.page for c in chunks if c.page is not None and c.extraction_path in ESCALATED_PATHS}
    return {
        "chunks": len(chunks),
        "mean_words": round(sum(words) / len(words), 1) if words else None,
        "pages": len(pages) or None,
        "escalated_pages": len(escalated) if pages else None,
        "escalation_rate": round(len(escalated) / len(pages), 3) if pages else None,
    }


def bootstrap(values: Sequence[float], resamples: int = BOOTSTRAP_RESAMPLES, seed: int = 0) -> dict:
    """Mean and its 95% percentile-bootstrap interval; the same values give the same interval."""
    n = len(values)
    if not n:
        return {"mean": None, "low": None, "high": None, "n": 0}
    rng = random.Random(seed)
    means = sorted(sum(rng.choice(values) for _ in range(n)) / n for _ in range(resamples))
    return {
        "mean": round(sum(values) / n, 3),
        "low": round(means[int(0.025 * resamples)], 3),
        "high": round(means[int(0.975 * resamples) - 1], 3),
        "n": n,
    }


def slices(rows: Sequence[dict], fields: Sequence[str], keys: Sequence[str]) -> dict:
    """
    Each field's mean with its interval, over all rows and over each value of each key
    ("file_type=pdf-scan", "element=table"). A row without a value for a field is left out of
    that field.
    """
    groups: dict[str, list[dict]] = {"all": list(rows)}
    for key in keys:
        for row in rows:
            if row.get(key) is not None:
                groups.setdefault(f"{key}={row[key]}", []).append(row)
    result: dict[str, dict] = {}
    for name, members in sorted(groups.items()):
        summary = {}
        for field in fields:
            values = [float(r[field]) for r in members if r.get(field) is not None]
            if values:
                summary[field] = bootstrap(values)
        if summary:
            result[name] = summary
    return result
