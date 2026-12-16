"""
Static-parse tests: Qdrant requires an API key and every caller is given it.

Qdrant answers 401 to any data call without the key, so a caller that was not handed it
fails at run time: a service on its first query, start.sh while creating collections,
Prometheus on every scrape. These tests keep the wiring complete without starting anything.
"""

import pathlib
import re

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
COMPOSE = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())
SERVICES = COMPOSE["services"]
KEY_REFERENCE = "${QDRANT_API_KEY:?"


def _environment(service: str) -> dict[str, str]:
    entries = SERVICES[service].get("environment") or []
    return dict(entry.split("=", 1) for entry in entries if "=" in entry)


def test_qdrant_is_started_with_the_key_from_env():
    assert _environment("qdrant")["QDRANT__SERVICE__API_KEY"].startswith(KEY_REFERENCE)


def test_every_service_that_is_given_the_qdrant_url_is_given_the_key():
    clients = sorted(name for name in SERVICES if "QDRANT_URL" in _environment(name))
    assert clients == ["admin-service", "document-service", "ingestion-service", "rag-service"]
    without_key = [c for c in clients if not _environment(c).get("QDRANT_API_KEY", "").startswith(KEY_REFERENCE)]
    assert without_key == []


def test_prometheus_reads_the_key_from_a_secret_file_for_the_qdrant_scrape():
    assert COMPOSE["secrets"]["qdrant_api_key"] == {"environment": "QDRANT_API_KEY"}
    assert "qdrant_api_key" in SERVICES["prometheus"]["secrets"]

    scrape = yaml.safe_load((REPO_ROOT / "config/prometheus/prometheus.yml").read_text())["scrape_configs"]
    qdrant_job = next(job for job in scrape if job["job_name"] == "qdrant")
    assert qdrant_job["authorization"] == {
        "type": "Bearer",
        "credentials_file": "/run/secrets/qdrant_api_key",
    }


def test_every_tofu_call_to_qdrant_passes_the_key_on_stdin():
    text = (REPO_ROOT / "terraform/stacks/infra/qdrant.tf").read_text()
    calls = [line for line in text.splitlines() if "curl " in line and not line.lstrip().startswith("#")]
    assert len(calls) >= 7
    assert [c for c in calls if 'printf \'header = "api-key: %s"\\n\' "$QDRANT_API_KEY" | curl -sf -K - ' not in c] == []
    # The key itself is never interpolated into the rendered command.
    assert "${var.qdrant_api_key}" not in text


def test_host_scripts_reach_qdrant_collections_only_through_the_keyed_helper():
    bare = re.compile(r"(?<!qdrant_)curl\b[^\n]*/collections")
    offenders = []
    for script in [*REPO_ROOT.glob("scripts/*.sh"), *REPO_ROOT.glob("scripts/lib/*.sh")]:
        for line_no, line in enumerate(script.read_text().splitlines(), start=1):
            if not line.lstrip().startswith("#") and bare.search(line):
                offenders.append(f"{script.relative_to(REPO_ROOT)}:{line_no}")
    assert offenders == []
