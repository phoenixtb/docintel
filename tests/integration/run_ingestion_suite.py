#!/usr/bin/env python3
"""
Ingestion suite: every file type the upload form offers is read, indexed and answered
from, end to end.

Against the running stack, through the gateway, as the E2E tenant admin. For each of
plain text, Markdown, Word, a PDF with a text layer, a scanned PDF (pages that are
pictures of text, readable by OCR only), PowerPoint and Excel, made by
sample_documents.py with content unique to the run:

  upload (201: new content, not an existing document) -> COMPLETED within the time
  limit -> it has chunks -> for each fact of the document (a paragraph, a sentence of
  the last section or page and, where the format has one, a table cell) a question
  is answered, not from the cache, with a passage of this document that holds the
  fact's marker among its sources, and with the marker in the answer -> delete, and
  it is gone. The plain-text sample is also reprocessed through the gateway before it
  is deleted: it completes again with the same chunk count and still answers.

The verdict rests on sources and literal markers, which are unique to the run, not on
how the model words an answer. The table check shows the cell's text was indexed with
its row, not which extractor recovered the table. A document whose upload was answered
is deleted at the end, passed or failed; one sample failing does not stop the others.

Then the refusals ("Refusals"): a file of a type uploads may not have is refused with 415
UNSUPPORTED_FILE_TYPE, and a Word file whose parts declare more than ingestion unpacks
(ARCHIVE_MAX_UNPACKED_MB, default 256) ends FAILED with the reason, not retried.

    cd tests/integration && uv run --frozen python run_ingestion_suite.py [--only "scanned PDF"]

Exit code 0 when every check passed, 1 otherwise.
"""

from __future__ import annotations

import argparse
import re
import sys
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path

import httpx
import yaml

import run_tests
import sample_documents
from run_acl_suite import ADMIN_KEY_FILE, DOMAIN, Gateway, Report, Subject

SCRIPT_DIR = Path(__file__).parent


def answered(answer: str, marker: str) -> bool:
    """
    Whether an answer states the marker. A number has to stand as written, not inside
    a longer one. A word is found whatever the case and however the model spaced or
    emphasised it.
    """
    if marker.isdigit():
        return re.search(rf"(?<!\d){marker}(?!\d)", answer) is not None
    squeezed = "".join(ch for ch in answer.upper() if ch.isalpha())
    return marker.upper() in squeezed


def upload(gateway: Gateway, sample: sample_documents.Sample) -> Subject:
    resp = httpx.post(
        f"{gateway.base}/api/v1/documents",
        headers=gateway.headers,
        files={"file": (sample.filename, sample.content, sample.content_type)},
        data={"domain": DOMAIN},
        timeout=60,
    )
    # 200 would be an existing document with the same bytes: nothing new would be ingested.
    if resp.status_code != 201:
        raise RuntimeError(f"upload of the {sample.name} sample not created: {resp.status_code} {resp.text[:200]}")
    subject = Subject(name=sample.name, acl=None, fact="", marker="", question="")
    subject.document_id = resp.json()["id"]
    return subject


def passage_holds(result: dict, document_id: str, marker: str) -> bool:
    """Whether a source of the answer is a passage of this document that holds the marker."""
    return any(
        source.get("document_id") == document_id and answered(source.get("content") or "", marker)
        for source in result["sources"]
    )


def check_ingested(gateway: Gateway, sample: sample_documents.Sample, subject: Subject, report: Report) -> None:
    started = time.monotonic()
    try:
        gateway.wait_completed(subject)
        completed = True
    except RuntimeError as failure:
        completed = False
        print(f"  {failure}")
    if not report.check(completed, f"{sample.name}: ingested ({time.monotonic() - started:.0f} s)"):
        return
    document = httpx.get(
        f"{gateway.base}/api/v1/documents/{subject.document_id}", headers=gateway.headers, timeout=30
    ).json()
    chunks = document.get("chunkCount") or 0
    report.check(chunks >= 1, f"{sample.name}: has chunks ({chunks})")
    gateway.clear_cache()
    for fact in sample.facts:
        result = gateway.ask(fact.question)
        if result.get("error"):
            print(f"        query error: {str(result['error'])[:160]}")
        report.check(not result.get("cache_hit"), f"{sample.name}, {fact.where}: answered by the pipeline, not the cache")
        report.check(
            passage_holds(result, subject.document_id, fact.marker),
            f"{sample.name}, {fact.where}: a source is a passage of the document holding {fact.marker}",
        )
        if not report.check(answered(result["answer"], fact.marker), f"{sample.name}, {fact.where}: the answer says {fact.marker}"):
            print(f"        answer: {result['answer'][:160]!r}")


REPROCESSED = "plain text"


def _instant(value: object) -> datetime:
    """An ISO-8601 instant as the services send it; the earliest possible one if absent."""
    return datetime.fromisoformat(value) if isinstance(value, str) else datetime.min.replace(tzinfo=UTC)


def check_reprocessed(gateway: Gateway, sample: sample_documents.Sample, subject: Subject, report: Report) -> None:
    """A finished document is ingested again from its stored file, as the web UI's Reprocess does."""
    before = httpx.get(f"{gateway.base}/api/v1/documents/{subject.document_id}", headers=gateway.headers, timeout=30).json()
    resp = httpx.post(
        f"{gateway.base}/api/v1/documents/{subject.document_id}/reprocess",
        headers=gateway.headers,
        params={"domain": DOMAIN},
        timeout=30,
    )
    if not report.check(resp.status_code == 200, f"{sample.name}: reprocess accepted ({resp.status_code})"):
        return
    # A reprocess that did nothing would leave the document COMPLETED and answering from its
    # old chunks: the run must have started, and the document must have changed since.
    queued = resp.json().get("status")
    if not report.check(queued in ("PENDING", "PROCESSING"), f"{sample.name}: reprocess started a run ({queued})"):
        return
    gateway.wait_completed(subject)
    after = httpx.get(f"{gateway.base}/api/v1/documents/{subject.document_id}", headers=gateway.headers, timeout=30).json()
    report.check(
        _instant(after.get("updatedAt")) > _instant(before.get("updatedAt")),
        f"{sample.name}: completed again ({before.get('updatedAt')} -> {after.get('updatedAt')})",
    )
    report.check(
        after.get("chunkCount") == before.get("chunkCount"),
        f"{sample.name}: reprocessed, same chunk count ({before.get('chunkCount')} -> {after.get('chunkCount')})",
    )
    gateway.clear_cache()
    fact = sample.facts[0]
    result = gateway.ask(fact.question)
    report.check(
        passage_holds(result, subject.document_id, fact.marker) and answered(result["answer"], fact.marker),
        f"{sample.name}: answered from the reprocessed document",
    )


def check_sample(gateway: Gateway, sample: sample_documents.Sample, report: Report) -> None:
    print(f"\n{sample.name} ({sample.filename}, {len(sample.content)} bytes)")
    try:
        subject = upload(gateway, sample)
    except (RuntimeError, httpx.HTTPError, ValueError, KeyError) as failure:
        report.check(False, f"{sample.name}: uploaded ({failure})")
        return
    try:
        check_ingested(gateway, sample, subject, report)
        if sample.name == REPROCESSED:
            check_reprocessed(gateway, sample, subject, report)
    except (RuntimeError, httpx.HTTPError, ValueError, KeyError) as failure:
        report.check(False, f"{sample.name}: checked without an error ({type(failure).__name__}: {failure})")
    finally:
        try:
            status = gateway.delete(subject)
            gone = gateway.wait_deleted(subject)
            report.check(status in (200, 202, 204) and gone, f"{sample.name}: deleted ({status})")
        except httpx.HTTPError as failure:
            report.check(False, f"{sample.name}: deleted ({type(failure).__name__}: {failure})")


REFUSALS = "Refusals"


def check_refusals(gateway: Gateway, run: str, report: Report) -> None:
    """A file of another type is refused at upload; an archive too large to unpack fails at once."""
    print(f"\n{REFUSALS}")
    other = sample_documents.unsupported_file(run)
    resp = httpx.post(
        f"{gateway.base}/api/v1/documents", headers=gateway.headers,
        files={"file": (other.filename, other.content, other.content_type)}, data={"domain": DOMAIN}, timeout=60,
    )
    code = resp.json().get("code") if resp.headers.get("content-type", "").endswith("json") else None
    report.check(resp.status_code == 415 and code == "UNSUPPORTED_FILE_TYPE",
                 f"{other.name}: refused at upload (415 UNSUPPORTED_FILE_TYPE; got {resp.status_code} {code})")

    archive = sample_documents.oversized_archive(run)
    try:
        subject = upload(gateway, archive)
    except (RuntimeError, httpx.HTTPError, ValueError, KeyError) as failure:
        report.check(False, f"{archive.name}: uploaded ({failure})")
        return
    try:
        deadline, document = time.monotonic() + 120, {}
        while time.monotonic() < deadline:
            document = httpx.get(
                f"{gateway.base}/api/v1/documents/{subject.document_id}", headers=gateway.headers, timeout=30
            ).json()
            if document.get("status") in ("FAILED", "COMPLETED"):
                break
            time.sleep(2)
        reason = document.get("errorMessage") or ""
        report.check(document.get("status") == "FAILED" and "would unpack to" in reason,
                     f"{archive.name} ({len(archive.content) // 1024} KiB): failed before reading "
                     f"({document.get('status')}: {reason})")
    finally:
        status = gateway.delete(subject)
        report.check(status in (200, 202, 204) and gateway.wait_deleted(subject), f"{archive.name}: deleted ({status})")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--config", default=str(SCRIPT_DIR / "queries.yaml"))
    parser.add_argument("--only", action="append", help="a sample name; may be given more than once")
    args = parser.parse_args()
    cfg = yaml.safe_load(Path(args.config).read_text())["config"]

    run = uuid.uuid4().hex[:8]
    samples = sample_documents.all_samples(run)
    if args.only:
        unknown = set(args.only) - {sample.name for sample in samples} - {REFUSALS}
        if unknown:
            parser.error(f"no such sample: {', '.join(sorted(unknown))}")
        samples = [sample for sample in samples if sample.name in args.only]

    token, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE)
    gateway = Gateway(cfg, token)
    report = Report()
    print(f"Run {run}")
    for sample in samples:
        check_sample(gateway, sample, report)
    if not args.only or REFUSALS in args.only:
        check_refusals(gateway, run, report)

    failed = report.failed
    print(f"\n{len(report.checks) - len(failed)}/{len(report.checks)} checks passed")
    for what in failed:
        print(f"  FAILED: {what}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
