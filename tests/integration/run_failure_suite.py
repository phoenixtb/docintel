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
  - Redis (streams, quotas, rate limits, cache): a read answers and an upload is accepted,
    each after a bounded wait, and the upload is ingested once Redis is back.
A backend that moves (nothing is stopped):
  - data-loader is given another address on the network, as recreating its container can:
    the gateway reaches it again within seconds, without a restart. For that the suite takes
    the container off the network and puts it back, with short-lived placeholder containers
    holding its old address in between. A run killed in the middle can leave data-loader off
    the network: `docker compose up -d --force-recreate data-loader` puts it back.
Every service of the project has to be up before a case starts, and a service that does
not come back ends the run. After each, the stack has to work again without anything else being restarted: a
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
# The gateway asks Redis twice a request, a second each at most (ADR-0012); the rest is the request.
REDIS_WAIT_S = 6.0
# How long the gateway may keep sending requests to an address a backend no longer has: its
# DNS cache bound (GATEWAY_BACKEND_DNS_TTL, 5 s) and a margin.
MOVED_BACKEND_WAIT_S = 15.0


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


class StackNotRestored(RuntimeError):
    """A service the suite stopped did not come back, or the stack was not whole to begin
    with: the run ends here, since what follows would blame the wrong case."""


def running(listing: str) -> set[str]:
    """Names of the services that are running, from `docker compose ps -a` lines of service|state|health|exit code."""
    return {line.split("|")[0].strip() for line in listing.splitlines() if line.strip() and line.split("|")[1] == "running"}


def not_ready(listing: str, expected: set[str] = frozenset()) -> list[str]:
    """
    Services that are not up: running but not healthy (where they have a health check),
    ended with an error, or ended at all when they are among `expected`, the services
    that ran when the suite began. A one-off job that ended with 0 is fine.
    """
    bad = []
    for line in filter(None, (line.strip() for line in listing.splitlines())):
        service, status, health, exit_code = line.split("|")
        up = status == "running" and health in ("", "healthy")
        finished_job = status == "exited" and exit_code == "0" and service not in expected
        if not (up or finished_job):
            bad.append(f"{service} ({status} {health})".replace(" )", ")"))
    return bad


def require_whole_stack(expected: set[str] = frozenset()) -> set[str]:
    """Raises unless every service is up; returns the running ones, to expect next time."""
    listing = compose("ps", "-a", "--format", "{{.Service}}|{{.State}}|{{.Health}}|{{.ExitCode}}")
    bad = not_ready(listing, expected)
    if bad:
        raise StackNotRestored(f"the stack is not whole: {', '.join(bad)}")
    return running(listing)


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
    """
    The service down for the length of the block; started again whatever happens in it,
    an interrupted or failed stop included. A start that fails ends the run.
    """
    before = state(service)
    if before not in ("running healthy", "running"):
        raise RuntimeError(f"{service} is not running before the case starts: {before}")
    try:
        print(f"  … stopping {service}")
        compose("stop", "-t", "10", service)
        yield
    finally:
        print(f"  … starting {service}")
        try:
            compose("start", service)
            wait_started(service)
        except (RuntimeError, subprocess.SubprocessError) as failure:
            raise StackNotRestored(f"{service} was stopped by this suite and is not back: {failure}") from failure


def container_of(service: str) -> str:
    container = compose("ps", "-q", service)
    if not container:
        raise RuntimeError(f"{service} has no container")
    return container


def addresses(container: str) -> dict[str, str]:
    """network name → the container's address on it."""
    out = subprocess.run(
        ["docker", "inspect", "--format", "{{range $name, $net := .NetworkSettings.Networks}}{{$name}}={{$net.IPAddress}} {{end}}", container],
        capture_output=True, text=True, timeout=60, check=True,
    ).stdout
    return dict(pair.split("=", 1) for pair in out.split())


def docker(*args: str) -> None:
    done = subprocess.run(["docker", *args], capture_output=True, text=True, timeout=60)
    if done.returncode != 0:
        raise RuntimeError(f"docker {' '.join(args)}: {done.stderr.strip()[:300]}")


ADDRESS_HOLDER = "docintel-failure-suite-address-holder"
ADDRESS_HOLDERS_MAX = 8


def move_to_new_address(service: str, seen_from: str) -> tuple[str, str]:
    """
    Gives `service` another address on the network it shares with `seen_from`, as recreating
    its container can. The service leaves the network, placeholder containers are started on
    it until one has taken the service's old address, and the service joins again and gets
    another. Returns (address before, address after). The service's process keeps running
    throughout; the placeholders are removed whatever happens.
    """
    container = container_of(service)
    shared = sorted(addresses(container).keys() & addresses(container_of(seen_from)).keys())
    if len(shared) != 1:
        raise RuntimeError(f"{service} and {seen_from} share {len(shared)} networks, expected one: {shared}")
    network = shared[0]
    before = addresses(container)[network]
    image, name = subprocess.run(
        ["docker", "inspect", "--format", "{{.Image}} {{.Name}}", container], capture_output=True, text=True, timeout=60, check=True
    ).stdout.split()
    # The two names compose gave the container on this network.
    aliases = ["--alias", service, "--alias", name.lstrip("/")]
    holders = [f"{ADDRESS_HOLDER}-{n}" for n in range(ADDRESS_HOLDERS_MAX)]
    docker("network", "disconnect", network, container)
    try:
        try:
            for holder in holders:
                # The service's own image: already on this machine, and it has `sleep`.
                docker("run", "-d", "--rm", "--name", holder, "--network", network, "--entrypoint", "sleep", image, "120")
                if addresses(holder)[network] == before:
                    break
        finally:
            try:
                docker("network", "connect", *aliases, network, container)
            except RuntimeError as failure:
                raise StackNotRestored(
                    f"{service} was taken off {network} by this suite and is not back on it: {failure}"
                ) from failure
    finally:
        subprocess.run(["docker", "rm", "-f", *holders], capture_output=True, text=True, timeout=120)
    return before, addresses(container)[network]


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


def id_of_file(gateway: Gateway, filename: str) -> str | None:
    resp = httpx.get(f"{gateway.base}/api/v1/documents?size=200&sort=createdAt,desc", headers=gateway.headers, timeout=30)
    resp.raise_for_status()
    return next((doc["id"] for doc in resp.json()["content"] if doc["filename"] == filename), None)


def status_of_document(gateway: Gateway, subject: Subject) -> str:
    resp = httpx.get(f"{gateway.base}/api/v1/documents/{subject.document_id}", headers=gateway.headers, timeout=30)
    return resp.json().get("status", "") if resp.status_code == 200 else f"HTTP {resp.status_code}"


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
        all(error_code(r) == "DOCUMENT_CONFLICT" for r in responses if r.status_code == 409),
        f"a conflict carries the code DOCUMENT_CONFLICT: {sorted({error_code(r) for r in responses if r.status_code == 409})}",
    )
    if ids:
        subject = Subject(name="same file", acl=None, fact="", marker="", question="")
        subject.document_id = next(iter(ids))
        try:
            gateway.wait_completed(subject)
            report.check(True, "the document is ingested")
        except RuntimeError as failure:
            report.check(False, f"the document is ingested ({failure})")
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
    # How long this kind of file takes here, measured: the wait below is twice that.
    measured = sample_documents.digital_pdf(uuid.uuid4().hex[:8])
    response = upload(gateway, measured)
    if not report.check(response.status_code == 201, f"a PDF to time ingestion with is created: {response.status_code}"):
        return
    twin = subject_of(response, "timed")
    started = time.monotonic()
    try:
        gateway.wait_completed(twin)
    finally:
        took = time.monotonic() - started
        remove(gateway, twin)
    print(f"        a PDF of this kind is ingested in {took:.1f} s")

    sample = sample_documents.digital_pdf(uuid.uuid4().hex[:8])
    fact = sample.facts[0]
    response = upload(gateway, sample)
    if report.check(response.status_code == 201, f"upload created: {response.status_code}"):
        subject = subject_of(response, "deleted early")
        before = status_of_document(gateway, subject)
        status = gateway.delete(subject)
        report.check(before in ("PENDING", "PROCESSING"), f"the delete is sent before ingestion has finished: {before}")
        report.check(status in (200, 202, 204), f"the delete is accepted at once: {status}")
        report.check(gateway.wait_deleted(subject), "the document is gone")
        time.sleep(max(10.0, 2 * took))  # a run that lost the race has finished by now
        report.check(gateway.status_of(f"/api/v1/documents/{subject.document_id}") == 404, "and is still gone after twice the time its ingestion takes")
        gateway.clear_cache()
        result = gateway.ask(fact.question)
        report.check(result.get("error") is None, f"a question about it is served: error {result.get('error')!r}")
        report.check(
            not any(s.get("document_id") == subject.document_id for s in result["sources"]),
            "and no passage of it is retrieved",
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
        left = id_of_file(gateway, sample.filename)
        report.check(left is None, "and no document is registered")
    retry = upload(gateway, sample)
    report.check(retry.status_code == 201, f"the same upload creates the document once the store is back: {retry.status_code}")
    if retry.status_code in (200, 201):
        remove(gateway, subject_of(retry, "retry"))
    elif left:
        leftover = Subject(name="left behind", acl=None, fact="", marker="", question="")
        leftover.document_id = left
        remove(gateway, leftover)
    works_again(gateway, report, "the object store")


def ingestion_down(gateway: Gateway, report: Report) -> None:
    print("\ningestion-service down")
    sample = sample_documents.plain_text(uuid.uuid4().hex[:8])
    subject = None
    try:
        with stopped("ingestion-service"):
            response = upload(gateway, sample)
            if report.check(response.status_code == 201, f"an upload is accepted: {response.status_code}"):
                subject = subject_of(response, "waiting")
                time.sleep(10)
                status = status_of_document(gateway, subject)
                report.check(status in ("PENDING", "PROCESSING"), f"and waits: {status}")
        if subject:
            try:
                gateway.wait_completed(subject)
                report.check(True, "it is ingested once the service is back")
            except RuntimeError as failure:
                report.check(False, f"it is ingested once the service is back ({failure})")
    finally:
        if subject:
            remove(gateway, subject)
    works_again(gateway, report, "ingestion-service")


def redis_down(gateway: Gateway, report: Report) -> None:
    """
    Redis carries the streams, the quota counters, the rate limits and the answer cache.
    The gateway waits a bounded time for it and lets the request through
    (docs/adr/0012-redis-outage-at-the-gateway.md): a read still answers, an upload is
    accepted (its event waits in document-service's outbox) and is ingested once Redis
    is back.
    """
    print("\nRedis down")
    sample = sample_documents.plain_text(uuid.uuid4().hex[:8])
    subject = None
    try:
        with stopped("redis"):
            started = time.monotonic()
            listing = httpx.get(f"{gateway.base}/api/v1/documents?size=1", headers=gateway.headers, timeout=60)
            took = time.monotonic() - started
            report.check(listing.status_code == 200, f"the document list still answers: {listing.status_code} {error_code(listing)}")
            report.check(took < REDIS_WAIT_S, f"after a bounded wait for Redis: {took:.1f} s")
            started = time.monotonic()
            response = upload(gateway, sample, timeout=120)
            took = time.monotonic() - started
            if report.check(response.status_code == 201, f"an upload is accepted: {response.status_code} {error_code(response)}"):
                subject = subject_of(response, "outbox")
            report.check(took < REDIS_WAIT_S, f"after a bounded wait for Redis: {took:.1f} s")
        if subject:
            try:
                gateway.wait_completed(subject)
                report.check(True, "and is ingested once Redis is back")
            except RuntimeError as failure:
                report.check(False, f"and is ingested once Redis is back ({failure})")
    finally:
        if subject:
            remove(gateway, subject)
    works_again(gateway, report, "Redis")


def backend_moved(gateway: Gateway, report: Report) -> None:
    """
    A backend whose address changes, as it does when its container is recreated, is reached
    again within seconds. Docker's DNS lets a client keep an address for 600 s; a gateway that
    does would answer 503 for that route until it is restarted.
    """
    print("\nA backend gets a new address")
    url = f"{gateway.base}/api/v1/datasets"
    warm = httpx.get(url, headers=gateway.headers, timeout=30)
    report.check(warm.status_code == 200, f"the dataset list answers before the move: {warm.status_code}")

    before, after = move_to_new_address("data-loader", seen_from="api-gateway")
    print(f"  … data-loader moved from {before} to {after}")
    if not report.check(after != before, "data-loader has a new address (otherwise this case shows nothing)"):
        return

    started = time.monotonic()
    status = None
    while time.monotonic() - started < MOVED_BACKEND_WAIT_S:
        try:
            # Short: a request sent down a connection to the old address gets no answer at all.
            status = httpx.get(url, headers=gateway.headers, timeout=4).status_code
        except httpx.TimeoutException:
            status = "no answer"
        if status == 200:
            break
        time.sleep(1)
    took = time.monotonic() - started
    report.check(
        status == 200,
        f"the dataset list answers again within {MOVED_BACKEND_WAIT_S:.0f} s of the move: {status} after {took:.1f} s",
    )
    works_again(gateway, report, "the move")


CASES = {
    "moved-backend": backend_moved,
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
    expected: set[str] = set()
    for name in args.only or list(CASES):
        # A new token per case: a case can outlast one.
        token, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE)
        try:
            expected |= require_whole_stack(expected)
            CASES[name](Gateway(cfg, token), report)
        except StackNotRestored as failure:
            report.check(False, f"{name}: {failure}; the run ends here")
            break
        except (RuntimeError, ValueError, httpx.HTTPError, subprocess.SubprocessError) as failure:
            report.check(False, f"{name}: ran without an error ({type(failure).__name__}: {failure})")

    failed = report.failed
    print(f"\n{len(report.checks) - len(failed)}/{len(report.checks)} checks passed")
    for what in failed:
        print(f"  FAILED: {what}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
