"""
Static-parse tests: what the compose project exposes and what it refuses to start without.

Only three services are meant to be reachable from other machines: the API gateway, the
web UI and the Zitadel proxy. Every other published port is a developer convenience and
binds to DATA_PLANE_BIND (loopback unless .env widens it). Secrets have no default in the
compose files: a missing one stops `docker compose` at interpolation, instead of starting
a service with a password everyone knows.
"""

import pathlib
import re

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
COMPOSE_FILES = sorted(REPO_ROOT.glob("docker-compose*.yml"))

EDGE_SERVICES = {"api-gateway", "web-ui", "zitadel-proxy"}
LOOPBACK_BIND = "${DATA_PLANE_BIND:-127.0.0.1}:"

SECRET_NAME = re.compile(
    r"(PASSWORD|PASSWD|SECRET|MASTERKEY|SALT|TOKEN(?!S)|PAT$|CREDENTIAL|DSN"
    r"|ENCRYPTION_KEY|ACCESS_KEY|PRIVATE_KEY|PUBLIC_KEY|API_KEY|SERVICE_KEY|PUBKEYS)"
)
# ${NAME}, ${NAME:-default}, ${NAME-default}, ${NAME:?message}; not the escaped $${NAME}.
REFERENCE = re.compile(r"(?<!\$)\$\{([A-Z0-9_]+)([^}]*)\}")
# Optional by design: `none` is the documented value for an LLM engine without auth; an alert
# destination set in ALERT_WEBHOOK_URL may need no token (config/alertmanager/start.sh).
ALLOWED_DEFAULTS = {"LLM_API_KEY", "ALERT_WEBHOOK_TOKEN"}


def _published_ports() -> list[tuple[str, str, str]]:
    found = []
    for compose_file in COMPOSE_FILES:
        services = (yaml.safe_load(compose_file.read_text()) or {}).get("services") or {}
        for name, service in services.items():
            for port in (service or {}).get("ports") or []:
                found.append((compose_file.name, name, str(port)))
    return found


def test_only_the_edge_services_publish_a_port_on_every_interface():
    wide = [(f, s, p) for f, s, p in _published_ports() if not p.startswith(LOOPBACK_BIND)]
    assert {s for _, s, _ in wide} == EDGE_SERVICES, wide


def test_the_edge_services_publish_exactly_their_one_port():
    edge = sorted((s, p) for _, s, p in _published_ports() if s in EDGE_SERVICES)
    assert edge == [("api-gateway", "8080:8080"), ("web-ui", "3001:3001"), ("zitadel-proxy", "9095:80")]


def test_no_secret_has_a_default_or_may_be_empty():
    weak = []
    for compose_file in COMPOSE_FILES:
        for line_no, line in enumerate(compose_file.read_text().splitlines(), start=1):
            if line.lstrip().startswith("#"):
                continue
            for name, rest in REFERENCE.findall(line):
                if SECRET_NAME.search(name) and name not in ALLOWED_DEFAULTS and not rest.startswith(":?"):
                    weak.append(f"{compose_file.name}:{line_no} ${{{name}{rest}}}")
    assert weak == []


def test_the_secret_pattern_sees_the_references_it_guards():
    text = (REPO_ROOT / "docker-compose.yml").read_text()
    names = {name for name, _ in REFERENCE.findall(text) if SECRET_NAME.search(name)}
    assert {
        "POSTGRES_PASSWORD",
        "REDIS_PASSWORD",
        "ZITADEL_MASTERKEY",
        "QDRANT_API_KEY",
        "INTERNAL_IDENTITY_PRIVATE_KEY",
        "SERVICE_KEY_ADMIN",
        "SERVICE_KEY_DOCUMENT",
        "SERVICE_KEY_INGESTION",
        "SERVICE_KEY_DATA_LOADER",
    } <= names


def test_container_side_references_are_left_to_the_container_shell():
    # An escaped reference (two dollar signs) reaches the container's shell unexpanded. A
    # `:?` there would be checked inside the container, where the variable is usually not
    # set under that name, and the command would fail (as a healthcheck once did).
    escaped_required = re.compile(r"\$\$\{[A-Z0-9_]+:\?")
    hits = [f.name for f in COMPOSE_FILES if escaped_required.search(f.read_text())]
    assert hits == []
