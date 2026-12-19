#!/usr/bin/env python3
"""
Ingestion suite: every file type the product accepts is read, indexed and answered
from, end to end.

Against the running stack, through the gateway, as the E2E tenant admin. For each of
plain text, Markdown, Word, a PDF with a text layer and a scanned PDF (pages that are
pictures of text, readable by OCR only), made by sample_documents.py with content
unique to the run:

  upload -> COMPLETED within the time limit -> it has chunks -> for each fact of the
  document (a paragraph, a table cell, a sentence of the last section or page) a
  question is answered with the fact's literal marker and cites the document ->
  delete, and it is gone.

The verdict rests on sources and literal markers, not on how the model words an
answer. Everything uploaded is deleted at the end, passed or failed.

    cd tests/integration && uv run --frozen python run_ingestion_suite.py [--only "scanned PDF"]

Exit code 0 when every check passed, 1 otherwise.
"""

from __future__ import annotations

import argparse
import re
import sys
import time
import uuid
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
    if resp.status_code not in (200, 201):
        raise RuntimeError(f"upload of the {sample.name} sample refused: {resp.status_code} {resp.text[:200]}")
    subject = Subject(name=sample.name, acl=None, fact="", marker="", question="")
    subject.document_id = resp.json()["id"]
    return subject


def check_sample(gateway: Gateway, sample: sample_documents.Sample, report: Report) -> None:
    print(f"\n{sample.name} ({sample.filename}, {len(sample.content)} bytes)")
    started = time.monotonic()
    subject = upload(gateway, sample)
    try:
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
            cited = any(source.get("document_id") == subject.document_id for source in result["sources"])
            report.check(cited, f"{sample.name}, {fact.where}: the answer cites the document")
            said = answered(result["answer"], fact.marker)
            if not report.check(said, f"{sample.name}, {fact.where}: the answer says {fact.marker}"):
                print(f"        answer: {result['answer'][:160]!r}")
    finally:
        status = gateway.delete(subject)
        gone = gateway.wait_deleted(subject)
        report.check(status in (200, 202, 204) and gone, f"{sample.name}: deleted ({status})")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--config", default=str(SCRIPT_DIR / "queries.yaml"))
    parser.add_argument("--only", action="append", help="a sample name; may be given more than once")
    args = parser.parse_args()
    cfg = yaml.safe_load(Path(args.config).read_text())["config"]

    run = uuid.uuid4().hex[:8]
    samples = sample_documents.all_samples(run)
    if args.only:
        unknown = set(args.only) - {sample.name for sample in samples}
        if unknown:
            parser.error(f"no such sample: {', '.join(sorted(unknown))}")
        samples = [sample for sample in samples if sample.name in args.only]

    token, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE)
    gateway = Gateway(cfg, token)
    report = Report()
    print(f"Run {run}")
    for sample in samples:
        check_sample(gateway, sample, report)

    failed = report.failed
    print(f"\n{len(report.checks) - len(failed)}/{len(report.checks)} checks passed")
    for what in failed:
        print(f"  FAILED: {what}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
