#!/usr/bin/env python3
"""
Failure and race suite: what the product does while something it depends on is down,
and when requests collide.

Against the running stack on a development machine: the suite stops and starts
containers of the compose project (`docker compose stop|start <service>`), one at a
time, and always starts what it stopped. Do not run it against a stack somebody else
is using.

Races (nothing is stopped):
  - the same new file uploaded several times at once: one document, no 5xx;
  - several different files uploaded at once: every one is ingested;
  - a document deleted while it is being ingested: it is gone, and stays gone.

Failures (one dependency stopped, then started again):
  - policy engine (opa): every request is refused, none is let through;
  - document-service: the gateway answers 503 UPSTREAM_UNAVAILABLE at once, not a hang;
  - vector store (qdrant): a question ends with the code RETRIEVAL_FAILED, not an answer;
  - object store: an upload fails and leaves no document behind;
  - ingestion-service: an upload is accepted and is ingested once the service is back;
  - Redis (streams, quotas, cache): see `redis_down` for what holds.
After each, the stack has to work again without anything else being restarted: a
document is uploaded, ingested, answered from and deleted.

    cd tests/integration && uv run --frozen python run_failure_suite.py [--only opa --only races]

Exit code 0 when every check passed, 1 otherwise.
"""

from __future__ import annotations

import argparse
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path

import httpx
import yaml

import run_tests
import sample_documents
from run_acl_suite import ADMIN_KEY_FILE, DOMAIN, Gateway, Report, Subject
from run_ingestion_suite import answered, passage_holds

SCRIPT_DIR = Path(__file__).parent
REPO = SCRIPT_DIR.parent.parent
START_TIMEOUT_S = 180


# ── the stack ────────────────────────────────────────────────────────────────


def compose(*args: str) -> str:
    done = subprocess.run(["docker", "compose", *args], cwd=REPO, capture_output=True, text=True, timeout=300)
    if done.returncode != 0:
        raise RuntimeError(f"docker compose {' '.join(args)}: {done.stderr.strip()[:300]}")
    return done.stdout.strip()


def state(service: str) -> str:
    """running/healthy, running (no health check), exited, …"""
    container = compose("ps", "-a", "-q", service)
    if not container:
        return "absent"
    out = subprocess.run(
        ["docker", "inspect", "--format", "{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}", container],
        capture_output=True, text=True, timeout=60,
    ).stdout.strip()
    return out


def wait_started(service: str) -> None:
    deadline = time.monotonic() + START_TIMEOUT_S
    while time.monotonic() < deadline:
        now = state(service)
        if now in ("running healthy", "running"):
            return
        time.sleep(2)
    raise RuntimeError(f"{service} did not come back: {state(service)}")


@contextmanager
def stopped(service: str):
    """The service down for the length of the block; started again whatever happens in it."""
    if not state(service).startswith("running"):
        raise RuntimeError(f"{service} is not running before the case starts: {state(service)}")
    print(f"  … stopping {service}")
    compose("stop", "-t", "10", service)
    try:
        yield
    finally:
        print(f"  … starting {service}")
        compose("start", service)
        wait_started(service)


# ── requests ─────────────────────────────────────────────────────────────────


def upload(gateway: Gateway, sample: sample_documents.Sample, timeout: float = 60) -> httpx.Response:
    return httpx.post(
        f"{gateway.base}/api/v1/documents",
        headers=gateway.headers,
        files={"file": (sample.filename, sample.content, sample.content_type)},
        data={"domain": DOMAIN},
        timeout=timeout,
    )


def subject_of(response: httpx.Response, name: str) -> Subject:
    subject = Subject(name=name, acl=None, fact="", marker="", question="")
    subject.document_id = response.json()["id"]
    return subject


def error_code(response: httpx.Response) -> str:
    try:
        return response.json().get("error", {}).get("code", "")
    except (ValueError, AttributeError):
        return ""


def lists_file(gateway: Gateway, filename: str) -> bool:
    resp = httpx.get(f"{gateway.base}/api/v1/documents?size=200&sort=createdAt,desc", headers=gateway.headers, timeout=30)
    resp.raise_for_status()
    return any(doc["filename"] == filename for doc in resp.json()["content"])


def remove(gateway: Gateway, subject: Subject) -> bool:
    gateway.delete(subject)
    return gateway.wait_deleted(subject)


def works_again(gateway: Gateway, report: Report, after: str) -> None:
    """Upload, ingest, answer, delete: the whole path, with nothing restarted by hand."""
    sample = sample_documents.plain_text(uuid.uuid4().hex[:8])
    fact = sample.facts[0]
    try:
        response = upload(gateway, sample)
        if response.status_code != 201:
            report.check(False, f"after {after}: the stack works again (upload {response.status_code} {response.text[:120]})")
            return
        subject = subject_of(response, "probe")
        try:
            gateway.wait_completed(subject)
            gateway.clear_cache()
            result = gateway.ask(fact.question)
            ok = passage_holds(result, subject.document_id, fact.marker) and answered(result["answer"], fact.marker)
            detail = "" if ok else f" (error {result.get('error')!r}, answer {result['answer'][:80]!r})"
            report.check(ok, f"after {after}: the stack works again: upload, ingestion, cited answer{detail}")
        finally:
            remove(gateway, subject)
    except (RuntimeError, httpx.HTTPError) as failure:
        report.check(False, f"after {after}: the stack works again ({type(failure).__name__}: {failure})")


# ── races ────────────────────────────────────────────────────────────────────


def races(gateway: Gateway, report: Report) -> None:
    run = uuid.uuid4().hex[:8]

    print("\nThe same new file, six uploads at once")
    sample = sample_documents.markdown(run)
    with ThreadPoolExecutor(6) as pool:
        responses = list(pool.map(lambda _: upload(gateway, sample), range(6)))
    statuses = sorted(r.status_code for r in responses)
    ids = {r.json()["id"] for r in responses if r.status_code in (200, 201)}
    report.check(all(s in (200, 201, 409) for s in statuses), f"every upload is created, deduplicated or a conflict: {statuses}")
    report.check(statuses.count(201) == 1, f"exactly one upload created the document: {statuses.count(201)}")
    report.check(len(ids) == 1, f"one document id: {len(ids)}")
    report.check(
        all(error_code(r) in ("DOCUMENT_CONFLICT", "ACL_CONFLICT") for r in responses if r.status_code == 409),
        "a conflict carries its code",
    )
    if ids:
        subject = Subject(name="same file", acl=None, fact="", marker="", question="")
        subject.document_id = next(iter(ids))
        try:
            gateway.wait_completed(subject)
            report.check(True, "the document is ingested once")
        except RuntimeError as failure:
            report.check(False, f"the document is ingested once ({failure})")
        report.check(remove(gateway, subject), "and deleted")

    print("\nEight different files at once")
    samples = [sample_documents.plain_text(uuid.uuid4().hex[:8]) for _ in range(8)]
    with ThreadPoolExecutor(8) as pool:
        responses = list(pool.map(lambda s: upload(gateway, s), samples))
    report.check(all(r.status_code == 201 for r in responses), f"every upload is created: {sorted(r.status_code for r in responses)}")
    subjects = [subject_of(r, f"file {n}") for n, r in enumerate(responses) if r.status_code == 201]
    completed = 0
    for subject in subjects:
        try:
            gateway.wait_completed(subject)
            completed += 1
        except RuntimeError as failure:
            print(f"  {failure}")
    report.check(completed == len(samples), f"every one is ingested: {completed}/{len(samples)}")
    report.check(all([remove(gateway, s) for s in subjects]), "and deleted")

    print("\nDeleted while it is being ingested")
    sample = sample_documents.digital_pdf(uuid.uuid4().hex[:8])
    fact = sample.facts[0]
    response = upload(gateway, sample)
    if report.check(response.status_code == 201, f"upload created: {response.status_code}"):
        subject = subject_of(response, "deleted early")
        status = gateway.delete(subject)
        report.check(status in (200, 202, 204), f"the delete is accepted at once: {status}")
        report.check(gateway.wait_deleted(subject), "the document is gone")
        time.sleep(20)  # longer than this PDF takes to ingest: a run that lost the race has finished
        report.check(gateway.status_of(f"/api/v1/documents/{subject.document_id}") == 404, "and stays gone after its ingestion would have finished")
        gateway.clear_cache()
        result = gateway.ask(fact.question)
        report.check(
            not any(s.get("document_id") == subject.document_id for s in result["sources"]),
            "no passage of it is retrieved afterwards",
        )


# ── failures ─────────────────────────────────────────────────────────────────


def opa_down(gateway: Gateway, report: Report) -> None:
    print("\nPolicy engine down")
    with stopped("opa"):
        for method, path in (("GET", "/api/v1/documents?size=1"), ("GET", "/api/v1/models"), ("POST", "/api/v1/query")):
            response = httpx.request(method, f"{gateway.base}{path}", headers=gateway.headers, json={} if method == "POST" else None, timeout=30)
            report.check(
                response.status_code == 403 and error_code(response) == "FORBIDDEN",
                f"{method} {path} is refused: 403 FORBIDDEN, got {response.status_code} {error_code(response)}",
            )
    works_again(gateway, report, "the policy engine")


def document_service_down(gateway: Gateway, report: Report) -> None:
    print("\ndocument-service down")
    with stopped("document-service"):
        started = time.monotonic()
        response = httpx.get(f"{gateway.base}/api/v1/documents?size=1", headers=gateway.headers, timeout=60)
        took = time.monotonic() - started
        report.check(
            response.status_code == 503 and error_code(response) == "UPSTREAM_UNAVAILABLE",
            f"the list answers 503 UPSTREAM_UNAVAILABLE, got {response.status_code} {error_code(response)}",
        )
        report.check(took < 10, f"at once, not after a timeout: {took:.1f} s")
        other = httpx.get(f"{gateway.base}/api/v1/models", headers=gateway.headers, timeout=30)
        report.check(other.status_code == 200, f"a route to another backend still answers: {other.status_code}")
    works_again(gateway, report, "document-service")


def qdrant_down(gateway: Gateway, report: Report) -> None:
    print("\nVector store down")
    with stopped("qdrant"):
        started = time.monotonic()
        result = gateway.ask("What is the badge phrase of the archive room?")
        took = time.monotonic() - started
        report.check(
            result.get("error_code") == "RETRIEVAL_FAILED",
            f"a question ends with the code RETRIEVAL_FAILED, got {result.get('error_code')!r} ({result.get('error')!r})",
        )
        report.check(not result["sources"] and len(result["answer"]) < 200, "and with no sources and no generated answer")
        report.check(took < 60, f"within a bounded time: {took:.1f} s")
    works_again(gateway, report, "the vector store")


def object_store_down(gateway: Gateway, report: Report) -> None:
    print("\nObject store down")
    sample = sample_documents.plain_text(uuid.uuid4().hex[:8])
    with stopped("object-store"):
        response = upload(gateway, sample, timeout=120)
        report.check(500 <= response.status_code < 600, f"an upload fails with a server error: {response.status_code} {error_code(response)}")
        report.check(error_code(response) != "", "in the error envelope, with a code")
        report.check(not lists_file(gateway, sample.filename), "and no document is registered")
    retry = upload(gateway, sample)
    if report.check(retry.status_code == 201, f"the same upload succeeds once the store is back: {retry.status_code}"):
        remove(gateway, subject_of(retry, "retry"))
    works_again(gateway, report, "the object store")


def ingestion_down(gateway: Gateway, report: Report) -> None:
    print("\ningestion-service down")
    sample = sample_documents.plain_text(uuid.uuid4().hex[:8])
    subject = None
    with stopped("ingestion-service"):
        response = upload(gateway, sample)
        if report.check(response.status_code == 201, f"an upload is accepted: {response.status_code}"):
            subject = subject_of(response, "waiting")
            time.sleep(10)
            status = httpx.get(f"{gateway.base}/api/v1/documents/{subject.document_id}", headers=gateway.headers, timeout=30).json().get("status")
            report.check(status in ("PENDING", "PROCESSING"), f"and waits: {status}")
    if subject:
        try:
            gateway.wait_completed(subject)
            report.check(True, "it is ingested once the service is back")
        except RuntimeError as failure:
            report.check(False, f"it is ingested once the service is back ({failure})")
        remove(gateway, subject)
    works_again(gateway, report, "ingestion-service")


def redis_down(gateway: Gateway, report: Report) -> None:
    """
    Redis carries the streams, the quota counters and the answer cache. While it is
    down a read that needs none of them still answers; an upload either is accepted
    (and its event waits in the outbox) or is refused with a 5xx, but never half
    registered; nothing is lost once Redis is back.
    """
    print("\nRedis down")
    sample = sample_documents.plain_text(uuid.uuid4().hex[:8])
    subject = None
    with stopped("redis"):
        listing = httpx.get(f"{gateway.base}/api/v1/documents?size=1", headers=gateway.headers, timeout=60)
        report.check(listing.status_code == 200, f"the document list still answers: {listing.status_code} {error_code(listing)}")
        response = upload(gateway, sample, timeout=120)
        print(f"        upload while Redis is down: {response.status_code} {error_code(response)}")
        if response.status_code == 201:
            subject = subject_of(response, "outbox")
        else:
            report.check(response.status_code >= 500, f"an upload that is not accepted is a server error: {response.status_code}")
            report.check(not lists_file(gateway, sample.filename), "and registers nothing")
    if subject:
        try:
            gateway.wait_completed(subject)
            report.check(True, "an upload accepted while Redis was down is ingested once it is back")
        except RuntimeError as failure:
            report.check(False, f"an upload accepted while Redis was down is ingested once it is back ({failure})")
        remove(gateway, subject)
    works_again(gateway, report, "Redis")


CASES = {
    "races": races,
    "opa": opa_down,
    "document-service": document_service_down,
    "qdrant": qdrant_down,
    "object-store": object_store_down,
    "ingestion-service": ingestion_down,
    "redis": redis_down,
}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--config", default=str(SCRIPT_DIR / "queries.yaml"))
    parser.add_argument("--only", action="append", choices=sorted(CASES), help="a case; may be given more than once")
    args = parser.parse_args()
    cfg = yaml.safe_load(Path(args.config).read_text())["config"]

    report = Report()
    for name in args.only or list(CASES):
        # A new token per case: a case can outlast one.
        token, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE)
        try:
            CASES[name](Gateway(cfg, token), report)
        except (RuntimeError, httpx.HTTPError, subprocess.SubprocessError) as failure:
            report.check(False, f"{name}: ran without an error ({type(failure).__name__}: {failure})")

    failed = report.failed
    print(f"\n{len(report.checks) - len(failed)}/{len(report.checks)} checks passed")
    for what in failed:
        print(f"  FAILED: {what}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
