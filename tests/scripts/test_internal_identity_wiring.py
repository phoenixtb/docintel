"""
Static-parse tests: who holds which half of the internal identity key pair.

The gateway signs every forwarded request's identity with a private key (docs/contracts/
internal-auth.md). The scheme is only worth something while no backend can sign: the private
key goes to the gateway alone, the public keys to exactly the backends the gateway routes to,
and each backend accepts tokens for its own name. These tests keep that wiring without
starting anything.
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
SERVICE_SECRET = "INTERNAL_GATEWAY_SECRET"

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


def test_the_gateway_no_longer_holds_the_service_secret():
    # It signs with its own key; holding the HMAC secret would let a compromised gateway
    # pass as any backend, and it has no use for it.
    assert SERVICE_SECRET not in _environment("api-gateway")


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
