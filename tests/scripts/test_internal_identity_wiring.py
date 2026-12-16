"""
Static-parse tests: who holds which half of which internal key pair.

The gateway signs every forwarded request's identity with a private key, and each backend
that calls another signs with its own (docs/contracts/internal-auth.md). The scheme is only
worth something while nobody can sign as somebody else: the gateway's private key goes to
the gateway alone and its public keys to exactly the backends it routes to; a backend's
private key goes to that backend alone and its public key to exactly the backends it calls.
These tests keep that wiring without starting anything.
"""

import pathlib
import re

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
SERVICES = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())["services"]
GATEWAY_CONFIG = yaml.safe_load(
    (REPO_ROOT / "services/api-gateway/src/main/resources/application.yml").read_text()
)

PRIVATE_KEY = "INTERNAL_IDENTITY_PRIVATE_KEY"
PUBLIC_KEYS = "INTERNAL_IDENTITY_PUBLIC_KEYS"
RETIRED_SECRET = "INTERNAL_GATEWAY_SECRET"
SERVICE_PRIVATE_KEY = "INTERNAL_SERVICE_PRIVATE_KEY"
SERVICE_PUBLIC_KEYS = "INTERNAL_SERVICE_PUBLIC_KEYS"

# Compose service -> the .env name of its key pair (SERVICE_KEY_<NAME>, SERVICE_PUBKEYS_<NAME>).
KEY_NAME = {
    "admin-service": "ADMIN",
    "document-service": "DOCUMENT",
    "ingestion-service": "INGESTION",
    "data-loader": "DATA_LOADER",
}
# The service-to-service call graph: callee -> the callers it accepts. `operator` is the
# person running scripts/seed-data.sh or the integration harness, not a container.
ACCEPTED_CALLERS = {
    "document-service": {"admin-service", "data-loader", "ingestion-service"},
    "ingestion-service": {"document-service"},
    "rag-service": {"admin-service"},
    "analytics-service": {"admin-service"},
    "data-loader": {"operator"},
}
# Caller -> the files in which it names the backends it signs tokens for.
CLIENT_SOURCES = {
    "admin-service": [
        "services/admin-service/src/main/kotlin/com/docintel/admin/service/DocumentServiceClient.kt",
        "services/admin-service/src/main/kotlin/com/docintel/admin/service/RagServiceClient.kt",
        "services/admin-service/src/main/kotlin/com/docintel/admin/service/AnalyticsServiceClient.kt",
    ],
    "document-service": [
        "services/document-service/src/main/kotlin/com/docintel/document/service/VectorStoreClient.kt",
    ],
    "ingestion-service": ["services/ingestion-service/src/document_client.py"],
    "data-loader": ["services/data-loader/src/document_client.py"],
    "operator": ["scripts/seed-data.sh", "tests/integration/run_tests.py"],
}

# Audience name -> the file in which that backend fixes the audience it accepts.
AUDIENCE_SOURCES = {
    "document-service": "services/document-service/src/main/kotlin/com/docintel/document/config/InternalIdentityProperties.kt",
    "admin-service": "services/admin-service/src/main/kotlin/com/docintel/admin/config/InternalIdentityProperties.kt",
    "rag-service": "services/rag-service/src/api/dependencies.py",
    "ingestion-service": "services/ingestion-service/src/api/main.py",
    "data-loader": "services/data-loader/src/api/main.py",
    "analytics-service": "services/analytics-service-py/src/main.py",
}
# Audience name -> compose service.
COMPOSE_SERVICE = {name: name for name in AUDIENCE_SOURCES}


def _environment(service: str) -> dict[str, str]:
    entries = SERVICES[service].get("environment") or []
    return dict(entry.split("=", 1) for entry in entries if "=" in entry)


def _holders(name: str) -> set[str]:
    return {service for service in SERVICES if name in _environment(service)}


def _route_audiences() -> set[str]:
    routes = GATEWAY_CONFIG["spring"]["cloud"]["gateway"]["routes"]
    return {route["metadata"]["audience"] for route in routes}


def test_only_the_gateway_is_given_the_private_key():
    assert _holders(PRIVATE_KEY) == {"api-gateway"}
    assert _environment("api-gateway")[PRIVATE_KEY].startswith("${" + PRIVATE_KEY + ":?")


def test_no_file_but_the_gateway_service_mentions_the_private_key_in_compose():
    text = (REPO_ROOT / "docker-compose.yml").read_text()
    code_lines = [line for line in text.splitlines() if not line.lstrip().startswith("#")]
    assert sum(PRIVATE_KEY in line for line in code_lines) == 1
    for extra in REPO_ROOT.glob("docker-compose.*.yml"):
        assert PRIVATE_KEY not in extra.read_text(), extra.name


def _trusted(service: str) -> dict[str, str]:
    """issuer -> compose expression, from a service's INTERNAL_SERVICE_PUBLIC_KEYS."""
    value = _environment(service).get(SERVICE_PUBLIC_KEYS, "")
    # Entries are separated by ';' outside the ${...} expressions, whose text has none.
    return dict(entry.split("=", 1) for entry in value.split(";") if entry)


def test_the_shared_secret_is_gone_from_everything_that_runs():
    places = [REPO_ROOT / "docker-compose.yml", REPO_ROOT / ".env.example", REPO_ROOT / "scripts"]
    places += [REPO_ROOT / "services" / name / "src" for name in (
        "api-gateway", "document-service", "admin-service", "rag-service", "ingestion-service",
        "data-loader", "analytics-service-py",
    )]
    places += [REPO_ROOT / "lib/docintel-common/docintel_common", REPO_ROOT / ".github/workflows"]
    files = [p for place in places for p in ([place] if place.is_file() else place.rglob("*")) if p.is_file()]
    mentioning = [
        str(p.relative_to(REPO_ROOT)) for p in files
        if p.suffix in {".yml", ".yaml", ".py", ".kt", ".sh", ".example"} and RETIRED_SECRET in p.read_text()
    ]

    assert mentioning == []


def test_each_backend_accepts_exactly_the_callers_of_the_call_graph():
    accepting = {service for service in SERVICES if SERVICE_PUBLIC_KEYS in _environment(service)}

    assert accepting == set(ACCEPTED_CALLERS)
    for callee, callers in ACCEPTED_CALLERS.items():
        trusted = _trusted(callee)
        assert set(trusted) == callers, callee
        for caller, expression in trusted.items():
            name = KEY_NAME.get(caller, "OPERATOR")
            assert expression.startswith("${SERVICE_PUBKEYS_" + name + ":?"), (callee, caller)


def test_admin_service_and_the_gateway_accept_no_service_caller():
    # Nothing calls them but the gateway (admin-service) and the browser (the gateway).
    for service in ("admin-service", "api-gateway"):
        assert SERVICE_PUBLIC_KEYS not in _environment(service), service


def test_each_calling_backend_is_given_its_own_private_key_and_no_other():
    assert _holders(SERVICE_PRIVATE_KEY) == set(KEY_NAME)
    for service, name in KEY_NAME.items():
        assert _environment(service)[SERVICE_PRIVATE_KEY].startswith("${SERVICE_KEY_" + name + ":?"), service

    text = (REPO_ROOT / "docker-compose.yml").read_text()
    for name in KEY_NAME.values():
        assert len(re.findall(r"\$\{SERVICE_KEY_" + name + r"\b", text)) == 1, name


def test_the_operators_private_key_is_given_to_no_container():
    for compose_file in REPO_ROOT.glob("docker-compose*.yml"):
        assert "SERVICE_KEY_OPERATOR" not in compose_file.read_text(), compose_file.name


def test_every_backend_a_caller_signs_for_accepts_that_caller():
    # A client that signs for a backend which was not given the caller's key gets 403 on
    # every call; a backend given a key nobody signs with accepts a caller that does not exist.
    signed_for: dict[str, set[str]] = {callee: set() for callee in ACCEPTED_CALLERS}
    for caller, sources in CLIENT_SOURCES.items():
        for source in sources:
            text = (REPO_ROOT / source).read_text()
            if caller == "operator":
                audiences = set(re.findall(r"(?:service_token\.py|_SERVICE_TOKEN_SCRIPT)[\"']?,?\s+[\"']?(data-loader)", text))
            else:
                audiences = set(re.findall(r'^\s*(?:const val )?[A-Z_]+_SERVICE\s*=\s*"([a-z-]+)"', text, re.M))
                audiences.discard(caller)
            assert audiences, f"{source} names no backend it signs for"
            for audience in audiences:
                signed_for[audience].add(caller)

    assert signed_for == ACCEPTED_CALLERS


def test_each_calling_backend_signs_under_the_name_its_callees_trust():
    declared = {
        "admin-service": AUDIENCE_SOURCES["admin-service"],
        "document-service": AUDIENCE_SOURCES["document-service"],
        "ingestion-service": "services/ingestion-service/src/document_client.py",
        "data-loader": "services/data-loader/src/document_client.py",
        "operator": "scripts/lib/service_token.py",
    }
    for caller, source in declared.items():
        text = (REPO_ROOT / source).read_text()
        name = re.search(r'^\s*(?:const val )?(?:SERVICE_NAME|AUDIENCE|ISSUER)\s*=\s*"([^"]+)"', text, re.M)
        assert name and name.group(1) == caller, source


def test_setup_generates_a_pair_for_every_key_compose_asks_for():
    setup = (REPO_ROOT / "scripts/lib/setup-common.sh").read_text()
    names = set(re.search(r'^SERVICE_KEY_NAMES="([^"]+)"', setup, re.M).group(1).split())
    compose = (REPO_ROOT / "docker-compose.yml").read_text()
    used = set(re.findall(r"\$\{SERVICE_(?:KEY|PUBKEYS)_([A-Z_]+):\?", compose))
    example = (REPO_ROOT / ".env.example").read_text()

    assert used | {"OPERATOR"} == names
    for name in names:
        assert f"\nSERVICE_KEY_{name}=\n" in example and f"\nSERVICE_PUBKEYS_{name}=\n" in example, name


def test_every_backend_the_gateway_routes_to_is_given_the_public_keys():
    backends = {COMPOSE_SERVICE[audience] for audience in _route_audiences()}

    assert _holders(PUBLIC_KEYS) == backends
    for backend in backends:
        assert _environment(backend)[PUBLIC_KEYS].startswith("${" + PUBLIC_KEYS + ":?"), backend


def test_every_route_names_an_audience_and_every_audience_is_a_backend():
    routes = GATEWAY_CONFIG["spring"]["cloud"]["gateway"]["routes"]
    without = [route["id"] for route in routes if not (route.get("metadata") or {}).get("audience")]

    assert without == []
    assert _route_audiences() == set(AUDIENCE_SOURCES)


def test_each_route_names_the_backend_its_uri_points_at():
    # The audience is declared beside the URI; a route copied to another backend with the
    # old audience would send that backend tokens it refuses.
    uri_variable = {
        "document-service": "DOCUMENT_SERVICE_URL",
        "admin-service": "ADMIN_SERVICE_URL",
        "rag-service": "RAG_SERVICE_URL",
        "ingestion-service": "INGESTION_SERVICE_URL",
        "data-loader": "DATA_LOADER_URL",
        "analytics-service": "ANALYTICS_SERVICE_URL",
    }
    routes = GATEWAY_CONFIG["spring"]["cloud"]["gateway"]["routes"]
    mismatched = [
        route["id"]
        for route in routes
        if uri_variable[route["metadata"]["audience"]] not in route["uri"]
    ]

    assert mismatched == []


def test_each_backend_accepts_the_audience_the_gateway_issues_for_it():
    for audience, source in AUDIENCE_SOURCES.items():
        text = (REPO_ROOT / source).read_text()
        declared = re.search(r'(?:IDENTITY_)?AUDIENCE\s*=\s*"([^"]+)"', text)
        assert declared, f"{source} declares no audience"
        assert declared.group(1) == audience, source
