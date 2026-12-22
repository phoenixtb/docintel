"""
What a retrieval check says about parsing, added to its report once the questions are asked
and the tenant's chunks are read (index_snapshot.py).

Per question with evidence: whether the evidence was retrieved, at which rank, within the word
budget, and whether it survived ingestion at all. Per hard-page document: its parse checks,
chunk count and length, and the share of pages escalated to OCR or the vision model. Per slice
(set, document type, element and all): the means with 95% bootstrap intervals, which
baseline.py gates on.

Pure functions over the report run_tests.py builds; no network, no clock.
"""

from __future__ import annotations

from collections.abc import Sequence

import evidence
from evidence import Chunk

QUESTION_FIELDS = ("hit", "evidence_hit", "evidence_at_budget", "evidence_preserved")
CHECK_FIELDS = ("passed",)
TAGS = ("set", "file_type", "element")


def attach(report: dict, chunks: Sequence[Chunk], documents: Sequence) -> None:
    """Adds evidence to each labelled question, `hard_pages` and `slices` to the report."""
    by_id = {c.id: c for c in chunks}
    by_file = evidence.texts_by_file(chunks)
    rows: list[dict] = []
    for suite in report.get("suites", []):
        for query in suite["queries"]:
            quality = query.get("quality_metrics")
            spans = query.get("evidence") or []
            if quality is None or not spans or (query.get("result") or {}).get("error"):
                continue
            relevant = query.get("relevant_docs") or []
            found = evidence.question_evidence(query["result"]["sources"], by_id, spans, relevant)
            # Phrases with no named document (the HR pairs) are in some file of almost any corpus:
            # whether ingestion kept them says nothing, so it is left unmeasured.
            found["preserved"] = evidence.preserved(spans, relevant, by_file) if relevant else None
            quality["evidence"] = found
            rows.append({
                **{tag: query.get(tag) for tag in TAGS},
                "hit": (quality.get("retrieval") or {}).get("hit_at_k"),
                "evidence_hit": found["hit"],
                "evidence_at_budget": found["at_budget"],
                "evidence_preserved": found["preserved"],
            })

    pages: dict[str, dict] = {}
    check_rows: list[dict] = []
    for document in documents:
        own = [c for c in chunks if c.filename == document.filename]
        results = [{"check": check.describe(), "passed": evidence.run_check(check, own)} for check in document.checks]
        pages[document.filename] = {
            "file_type": document.file_type,
            "element": document.element,
            "checks": results,
            **evidence.document_stats(own),
        }
        check_rows += [{"set": "hard", "file_type": document.file_type, "element": document.element,
                        "passed": r["passed"]} for r in results]

    report["hard_pages"] = pages
    report["slices"] = {
        "questions": evidence.slices(rows, QUESTION_FIELDS, TAGS),
        "checks": evidence.slices(check_rows, CHECK_FIELDS, ("file_type", "element")),
    }


def markdown(report: dict) -> list[str]:
    """The report's evidence section."""
    if "slices" not in report:
        return []
    lines = ["", "## Evidence and parsing", "",
             "Evidence is judged on the full chunk text read from the index, only in the documents a question "
             f"names; the budget is the first {evidence.BUDGET_WORDS} words of retrieved context. Intervals are "
             "95% bootstrap.", "",
             "| Slice | n | file hit@5 | evidence hit@5 | evidence in budget | evidence preserved |",
             "|---|---|---|---|---|---|"]

    def cell(summary: dict, field: str) -> str:
        s = summary.get(field)
        return f"{s['mean']:.2f} [{s['low']:.2f}, {s['high']:.2f}]" if s else "—"

    for name, summary in report["slices"]["questions"].items():
        n = max((s["n"] for s in summary.values()), default=0)
        lines.append(f"| {name} | {n} | " + " | ".join(cell(summary, f) for f in QUESTION_FIELDS) + " |")

    lines += ["", "| Hard-page document | type · element | checks passed | chunks | mean words | escalated pages |",
              "|---|---|---|---|---|---|"]
    for filename, page in report.get("hard_pages", {}).items():
        passed = sum(r["passed"] for r in page["checks"])
        escalated = (f"{page['escalated_pages']}/{page['pages']}" if page.get("pages") else "—")
        lines.append(f"| {filename} | {page['file_type']} · {page['element']} | {passed}/{len(page['checks'])} | "
                     f"{page['chunks']} | {page['mean_words'] if page['mean_words'] is not None else '—'} | {escalated} |")

    failed = [(f, r["check"]) for f, p in report.get("hard_pages", {}).items() for r in p["checks"] if not r["passed"]]
    if failed:
        lines += ["", "Failed parse checks:", ""] + [f"- {f}: {c}" for f, c in failed]

    missed = [(s["name"], q["question"], q["quality_metrics"]["evidence"])
              for s in report.get("suites", []) for q in s["queries"]
              if (q.get("quality_metrics") or {}).get("evidence") and not q["quality_metrics"]["evidence"]["hit"]]
    if missed:
        lines += ["", "Evidence not retrieved:", ""]
        lines += [f"- {suite} :: {question}" + (" (not in the index: lost in ingestion)" if found["preserved"] is False else "")
                  for suite, question, found in missed]
    return lines
