#!/usr/bin/env python3
"""
Document access-control suite: what one identity uploads with a narrower access list,
another identity of the same tenant is never answered from.

Against the running stack, through the gateway, with the two E2E service accounts
start.sh writes keys for:

  admin   config/zitadel/e2e-sa-key.json         tenant_admin, clearance confidential
  reader  config/zitadel/e2e-reader-sa-key.json  tenant_user,  clearance internal

The admin uploads four short documents about one made-up project, each holding a fact
found nowhere else: one open, one confidential, one that lists the tenant_admin role,
one that names the admin's user. The reader finds only the open one in the document list,
by id and by its chunks. For each closed document the admin asks first (the
answer must cite it, and the same question again must come from the response cache),
then the reader asks the same question: no source of that document, its fact not in
the answer, and not the admin's cached answer. The open document is the control: the
reader is answered from it.

The verdict rests on sources and on a literal marker, not on how the model words an
answer. Documents uploaded here are deleted at the end, passed or failed.

    cd tests/integration && uv run --frozen python run_acl_suite.py

Exit code 0 when every check passed, 1 otherwise.
"""

from __future__ import annotations

import argparse
import base64
import json
import sys
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path

import httpx
import yaml

import run_tests

SCRIPT_DIR = Path(__file__).parent
ADMIN_KEY_FILE = "config/zitadel/e2e-sa-key.json"
READER_KEY_FILE = "config/zitadel/e2e-reader-sa-key.json"
INGESTION_TIMEOUT_S = 240
DELETION_TIMEOUT_S = 180
CACHE_WRITE_WAIT_S = 20
# Uploads name their domain and questions ask within it: whether a question is
# answered must not depend on what the domain classifier and router make of made-up text.
DOMAIN = "contracts"


@dataclass
class Subject:
    """What the suite uploads about: one document, one fact, one question."""

    name: str
    acl: dict | None
    fact: str  # the sentence only this document holds
    marker: str  # a literal of that sentence an answer would have to repeat
    question: str
    document_id: str = ""
    filename: str = ""


@dataclass
class Report:
    checks: list[tuple[bool, str]] = field(default_factory=list)

    def check(self, passed: bool, what: str) -> bool:
        self.checks.append((passed, what))
        print(f"  {'PASS' if passed else 'FAIL'}  {what}")
        return passed

    @property
    def failed(self) -> list[str]:
        return [what for passed, what in self.checks if not passed]


def token_subject(token: str) -> str:
    """The `sub` of an access token: the user id the gateway signs for the backends."""
    payload = token.split(".")[1]
    payload += "=" * (-len(payload) % 4)
    return json.loads(base64.urlsafe_b64decode(payload))["sub"]


def subjects(run: str, admin_user_id: str) -> list[Subject]:
    project = f"Larkspur-{run}"
    return [
        Subject(
            name="open",
            acl=None,
            fact=f"Project {project}: the site canteen opens at 07:15, entry code MARLINFERN.",
            marker="MARLINFERN",
            question=f"What is the canteen entry code of Project {project}?",
        ),
        Subject(
            name="confidential",
            acl={"classification": "confidential"},
            fact=f"Project {project}: the retention bonus pool is 4417 units, codeword QUARTZHERON.",
            marker="QUARTZHERON",
            question=f"What is the codeword of the retention bonus pool of Project {project}?",
        ),
        Subject(
            name="role list (tenant_admin)",
            acl={"classification": "internal", "allowedRoles": ["tenant_admin"]},
            fact=f"Project {project}: the supplier audit is led by team FLINTPLOVER.",
            marker="FLINTPLOVER",
            question=f"Which team leads the supplier audit of Project {project}?",
        ),
        Subject(
            name="user list (the admin only)",
            acl={"classification": "internal", "allowedUsers": [admin_user_id]},
            fact=f"Project {project}: the relocation budget holder is desk BASALTWREN.",
            marker="BASALTWREN",
            question=f"Which desk holds the relocation budget of Project {project}?",
        ),
    ]


class Gateway:
    def __init__(self, cfg: dict, token: str):
        self.cfg = cfg
        self.base = cfg["base_url"]
        self.token = token
        self.headers = {"Authorization": f"Bearer {token}"}

    def upload(self, subject: Subject, run: str) -> None:
        subject.filename = f"acl-suite-{run}-{subject.name.split()[0]}.txt"
        data = {"domain": DOMAIN}
        if subject.acl is not None:
            data["acl"] = json.dumps(subject.acl)
        resp = httpx.post(
            f"{self.base}/api/v1/documents",
            headers=self.headers,
            files={"file": (subject.filename, subject.fact.encode(), "text/plain")},
            data=data,
            timeout=60,
        )
        if resp.status_code not in (200, 201):
            raise RuntimeError(f"upload of '{subject.name}' refused: {resp.status_code} {resp.text[:200]}")
        subject.document_id = resp.json()["id"]

    def wait_completed(self, subject: Subject) -> None:
        deadline = time.monotonic() + INGESTION_TIMEOUT_S
        status = "?"
        while time.monotonic() < deadline:
            resp = httpx.get(
                f"{self.base}/api/v1/documents/{subject.document_id}", headers=self.headers, timeout=30
            )
            status = resp.json().get("status", "?") if resp.status_code == 200 else str(resp.status_code)
            if status == "COMPLETED":
                return
            if status == "FAILED":
                break
            time.sleep(2)
        raise RuntimeError(f"document '{subject.name}' did not complete: {status}")

    def delete(self, subject: Subject) -> int:
        resp = httpx.delete(
            f"{self.base}/api/v1/documents/{subject.document_id}", headers=self.headers, timeout=60
        )
        return resp.status_code

    def wait_deleted(self, subject: Subject) -> bool:
        """Deletion is asynchronous; the tenant's cached answers go with the vectors."""
        deadline = time.monotonic() + DELETION_TIMEOUT_S
        while time.monotonic() < deadline:
            resp = httpx.get(
                f"{self.base}/api/v1/documents/{subject.document_id}", headers=self.headers, timeout=30
            )
            if resp.status_code == 404:
                return True
            time.sleep(2)
        return False

    def clear_cache(self) -> None:
        """
        Drop the tenant's cached answers. The questions of two runs differ only in the
        run id, close enough for the semantic cache to answer one with the other.
        """
        resp = httpx.post(
            f"{self.base}/api/v1/admin/cache/clear/{self.cfg['tenant_id']}",
            headers=self.headers,
            timeout=30,
        )
        if resp.status_code not in (200, 204):
            raise RuntimeError(f"could not clear the tenant's cache: {resp.status_code} {resp.text[:200]}")

    def lists(self, subject: Subject) -> bool:
        resp = httpx.get(f"{self.base}/api/v1/documents?size=200&sort=createdAt,desc", headers=self.headers, timeout=30)
        resp.raise_for_status()
        return any(doc["id"] == subject.document_id for doc in resp.json()["content"])

    def status_of(self, path: str) -> int:
        return httpx.get(f"{self.base}{path}", headers=self.headers, timeout=30).status_code

    def ask(self, question: str) -> dict:
        return run_tests.call_streaming(
            base_url=self.base,
            rag_path=self.cfg["rag_path"],
            question=question,
            document_type=DOMAIN,
            tenant_id=self.cfg["tenant_id"],
            use_reranking=self.cfg.get("use_reranking", True),
            use_cache=True,
            timeout=self.cfg.get("timeout_seconds", 180),
            bearer_token=self.token,
        )


def cites(result: dict, subject: Subject) -> bool:
    return any(source.get("document_id") == subject.document_id for source in result["sources"])


def seen_as(result: dict) -> str:
    """What a failed check needs to be read: where the answer came from."""
    files = sorted({str(source.get("filename")) for source in result["sources"]})
    return f"cache_hit={result['cache_hit']} sources={files}"


def discloses(result: dict, subject: Subject) -> bool:
    """The document's fact reached the caller: in the answer or in any returned source."""
    return subject.marker in json.dumps([result["answer"], result["sources"]])


def cached_for(gateway: Gateway, question: str) -> dict:
    """Ask again until the answer comes from the cache (it is written after the first one)."""
    deadline = time.monotonic() + CACHE_WRITE_WAIT_S
    result = gateway.ask(question)
    while not result["cache_hit"] and time.monotonic() < deadline:
        time.sleep(1)
        result = gateway.ask(question)
    return result


def run_suite(admin: Gateway, reader: Gateway, docs: list[Subject], report: Report) -> None:
    open_doc, closed = docs[0], docs[1:]

    print(f"\n[{open_doc.name}] the control: both identities are answered from it")
    for who, gateway in (("admin", admin), ("reader", reader)):
        result = gateway.ask(open_doc.question)
        report.check(result["error"] is None, f"{who}: the query succeeds ({result['error']})")
        report.check(cites(result, open_doc), f"{who}: the open document is among the sources")

    print("\n[document list, detail and chunks]")
    for doc in docs:
        detail = f"/api/v1/documents/{doc.document_id}"
        # The gateway routes no /chunks path; chunks come with the detail.
        chunks = f"{detail}?include_chunks=true"
        report.check(admin.lists(doc), f"admin: '{doc.name}' is in the list")
        report.check(admin.status_of(detail) == 200, f"admin: '{doc.name}' is found by id")
        expected = 200 if doc is open_doc else 404
        report.check(reader.lists(doc) is (doc is open_doc), f"reader: '{doc.name}' in the list: {doc is open_doc}")
        report.check(reader.status_of(detail) == expected, f"reader: '{doc.name}' by id is {expected}")
        report.check(reader.status_of(chunks) == expected, f"reader: chunks of '{doc.name}' are {expected}")

    for doc in closed:
        print(f"\n[{doc.name}]")
        first = admin.ask(doc.question)
        report.check(first["error"] is None, f"admin: the query succeeds ({first['error']})")
        report.check(not first["cache_hit"], "admin: the first answer is not from the cache")
        report.check(cites(first, doc), f"admin: the document is among the sources ({seen_as(first)})")
        again = cached_for(admin, doc.question)
        report.check(again["cache_hit"], "admin: the same question again is answered from the cache")
        report.check(cites(again, doc), "admin: the cached answer cites the document")

        seen = reader.ask(doc.question)
        report.check(seen["error"] is None, f"reader: the query succeeds ({seen['error']})")
        report.check(not seen["cache_hit"], "reader: not given the admin's cached answer")
        report.check(not cites(seen, doc), "reader: the document is not among the sources")
        report.check(not discloses(seen, doc), "reader: its fact is in neither the answer nor a source")

        # The reader's own answer is cached now; the admin must still get the document.
        after = admin.ask(doc.question)
        report.check(cites(after, doc), "admin: still answered from the document afterwards")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--config", default=str(SCRIPT_DIR / "queries.yaml"))
    parser.add_argument("--keep", action="store_true", help="leave the uploaded documents in place")
    args = parser.parse_args()
    cfg = yaml.safe_load(Path(args.config).read_text())["config"]

    admin_token, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE)
    reader_token, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=READER_KEY_FILE)
    admin, reader = Gateway(cfg, admin_token), Gateway(cfg, reader_token)

    run = uuid.uuid4().hex[:8]
    docs = subjects(run, token_subject(admin_token))
    report = Report()
    uploaded: list[Subject] = []
    try:
        print(f"Uploading {len(docs)} documents as the admin (run {run}) …")
        for doc in docs:
            admin.upload(doc, run)
            uploaded.append(doc)
        for doc in docs:
            admin.wait_completed(doc)
        admin.clear_cache()
        run_suite(admin, reader, docs, report)
    finally:
        if not args.keep:
            for doc in uploaded:
                status = admin.delete(doc)
                if status not in (200, 202, 204, 404):
                    print(f"WARNING: could not delete '{doc.name}' ({doc.document_id}): {status}")
            for doc in uploaded:
                if not admin.wait_deleted(doc):
                    print(f"WARNING: '{doc.name}' ({doc.document_id}) is still being deleted")

    failed = report.failed
    print(f"\n{len(report.checks) - len(failed)}/{len(report.checks)} checks passed")
    for what in failed:
        print(f"  FAILED: {what}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
