"""
Static-parse tests: which compose service shares a network with which.

Services are grouped into networks so that a service name resolves only for the services
that work with it. These tests pin the membership and check that the hosts named in the
compose file and in the nginx, Grafana, Prometheus and claims-webhook configuration are on
a shared network. They compare network membership only: a route through the host or
through a store that several groups share is outside what they can see.
"""

import pathlib
import re

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
COMPOSE = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())
SERVICES = COMPOSE["services"]

MEMBERS = {
    "edge": {"api-gateway", "web-ui", "zitadel-proxy"},
    "backend": {
        "api-gateway", "document-service", "rag-service", "data-loader", "ingestion-service",
        "analytics-service", "admin-service", "opa", "qdrant", "postgres", "redis",
        "object-store", "object-store-init", "clickhouse", "zitadel-oidc",
        "redis-exporter", "postgres-exporter", "prometheus", "tempo",
    },
    "identity": {"zitadel-proxy", "zitadel-api", "zitadel-login", "zitadel-oidc", "docintel-actions", "postgres"},
    "langfuse": {"langfuse-web", "langfuse-worker", "langfuse-redis", "postgres", "clickhouse", "object-store", "rag-service"},
    "monitoring": {"prometheus", "grafana", "clickhouse", "tempo", "alertmanager", "ntfy"},
    "gateway-session": {"api-gateway", "gateway-redis"},
}


def _networks(service: str) -> set[str]:
    return set(SERVICES[service].get("networks") or [])


def _reachable(a: str, b: str) -> bool:
    return bool(_networks(a) & _networks(b))


def test_every_network_has_exactly_its_members():
    actual = {net: {s for s in SERVICES if net in _networks(s)} for net in COMPOSE["networks"]}
    assert actual == MEMBERS


def test_every_service_names_its_networks():
    # A service without `networks` would land on the implicit default network, alone.
    assert [s for s in SERVICES if not _networks(s)] == []
    for overlay in REPO_ROOT.glob("docker-compose.*.yml"):
        services = (yaml.safe_load(overlay.read_text()) or {}).get("services") or {}
        assert [s for s, body in services.items() if "networks" in (body or {})] == [], overlay.name


def _configured_peers(service: str) -> set[str]:
    """Other compose services whose name appears as a host in this service's settings."""
    body = SERVICES[service]
    environment = body.get("environment") or []
    if isinstance(environment, dict):
        environment = [f"{k}={v}" for k, v in environment.items()]
    text = " ".join(map(str, environment)) + " " + str(body.get("command", ""))
    return {
        other
        for other in SERVICES
        if other != service and re.search(rf"(?<![\w-]){re.escape(other)}(?![\w-])", text)
    }


def test_every_service_shares_a_network_with_the_services_it_is_configured_to_call():
    unreachable = sorted(
        (service, peer)
        for service in SERVICES
        for peer in _configured_peers(service)
        if not _reachable(service, peer)
    )
    assert unreachable == []


def test_prometheus_shares_a_network_with_every_scrape_target():
    scrape = yaml.safe_load((REPO_ROOT / "config/prometheus/prometheus.yml").read_text())["scrape_configs"]
    hosts = {
        target.split(":")[0]
        for job in scrape
        for static in job.get("static_configs", [])
        for target in static["targets"]
    } - {"localhost"}
    assert hosts <= set(SERVICES)
    assert sorted(h for h in hosts if not _reachable("prometheus", h)) == []


def test_prometheus_shares_a_network_with_the_alertmanager_it_sends_to():
    alerting = yaml.safe_load((REPO_ROOT / "config/prometheus/prometheus.yml").read_text())["alerting"]
    hosts = {
        target.split(":")[0]
        for manager in alerting["alertmanagers"]
        for static in manager.get("static_configs", [])
        for target in static["targets"]
    }
    assert hosts == {"alertmanager"}
    assert sorted(h for h in hosts if not _reachable("prometheus", h)) == []


def test_grafana_shares_a_network_with_every_provisioned_data_source():
    hosts = set()
    for source_file in (REPO_ROOT / "config/grafana/provisioning/datasources").glob("*.yml"):
        for source in yaml.safe_load(source_file.read_text())["datasources"]:
            url = source.get("url") or ""
            host = re.sub(r"^https?://", "", url).split(":")[0] or (source.get("jsonData") or {}).get("host")
            hosts.add(host)
    assert hosts == {"prometheus", "clickhouse", "tempo"}
    assert sorted(h for h in hosts if not _reachable("grafana", h)) == []


def test_the_nginx_in_front_of_zitadel_shares_a_network_with_its_upstream():
    conf = (REPO_ROOT / "config/nginx/zitadel-oidc.conf").read_text()
    upstreams = set(re.findall(r"proxy_pass\s+https?://([a-z0-9-]+)", conf))
    assert upstreams == {"zitadel-api"}
    assert _reachable("zitadel-oidc", "zitadel-api")
    # The gateway and admin-service reach Zitadel only through this proxy.
    for caller in ("api-gateway", "admin-service"):
        assert _reachable(caller, "zitadel-oidc") and not _reachable(caller, "zitadel-api"), caller


def test_the_nginx_in_front_of_zitadel_presents_the_public_host_port_included():
    # Zitadel writes the Host it is called with into `iss`. The gateway exchanges sign-in
    # codes through this proxy and refuses a token whose issuer is not the public one.
    conf = (REPO_ROOT / "config/nginx/zitadel-oidc.conf").read_text()
    env = COMPOSE["services"]["zitadel-api"]["environment"]
    public_host = f'{env["ZITADEL_EXTERNALDOMAIN"]}:{env["ZITADEL_EXTERNALPORT"]}'
    assert re.findall(r"^\s*proxy_set_header\s+Host\s+(\S+);", conf, re.M) == [public_host]
    gateway_env = COMPOSE["services"]["api-gateway"]["environment"]
    issuer = next(e.split("=", 1)[1] for e in gateway_env if e.startswith("ZITADEL_ISSUER_URI="))
    assert issuer == f"http://{public_host}"


def test_zitadel_shares_a_network_with_the_claims_webhook_it_is_told_to_call():
    start = (REPO_ROOT / "scripts/start.sh").read_text()
    endpoints = set(re.findall(r'"endpoint":\s*"http://([a-z0-9-]+):\d+/claims"', start))
    assert endpoints == {"docintel-actions"}
    assert _reachable("zitadel-api", "docintel-actions")


def test_the_clickhouse_healthcheck_carries_no_password():
    assert SERVICES["clickhouse"]["healthcheck"]["test"] == ["CMD-SHELL", "clickhouse-client --query 'SELECT 1' || exit 1"]
    assert {"CLICKHOUSE_USER", "CLICKHOUSE_PASSWORD"} <= set(SERVICES["clickhouse"]["environment"])


def test_the_web_ui_reaches_only_the_other_edge_services():
    assert {s for s in SERVICES if s != "web-ui" and _reachable("web-ui", s)} == {"api-gateway", "zitadel-proxy"}


def test_langfuse_reaches_no_docintel_service_and_not_docintels_redis_or_qdrant():
    allowed = {"langfuse-web", "langfuse-worker", "langfuse-redis", "postgres", "clickhouse", "object-store", "rag-service"}
    for service in ("langfuse-web", "langfuse-worker", "langfuse-redis"):
        assert {s for s in SERVICES if _reachable(service, s)} <= allowed, service
    environment = SERVICES["langfuse-worker"]["environment"]
    assert environment["REDIS_HOST"] == "langfuse-redis"
    assert environment["REDIS_AUTH"].startswith("${LANGFUSE_REDIS_PASSWORD:?")


def test_zitadel_reaches_no_docintel_service_or_data_store_but_its_database():
    for service in ("zitadel-api", "zitadel-login", "docintel-actions"):
        reachable = {s for s in SERVICES if s != service and _reachable(service, s)}
        assert reachable == MEMBERS["identity"] - {service}, service


def test_the_proxied_zitadel_containers_sit_on_one_network_the_proxy_shares():
    # Traefik picks the address of a container's network itself; with a single network
    # there is nothing to pick wrongly, and no network name has to be configured.
    for service in ("zitadel-api", "zitadel-login"):
        assert _networks(service) == {"identity"}
    assert "identity" in _networks("zitadel-proxy")
    assert "docker.network" not in (REPO_ROOT / "docker-compose.yml").read_text()


def test_browser_sessions_are_kept_where_only_the_gateway_reaches_and_never_on_disk():
    assert {s for s in SERVICES if s != "gateway-redis" and _reachable(s, "gateway-redis")} == {"api-gateway"}
    assert {s for s in SERVICES if s != "gateway-redis" and _reachable("gateway-redis", s)} == {"api-gateway"}
    holders = {
        name for name, body in SERVICES.items()
        if "SESSION_REDIS_PASSWORD" in yaml.safe_dump(body)
    }
    assert holders == {"api-gateway", "gateway-redis"}
    gateway = SERVICES["api-gateway"]["environment"]
    assert "SESSION_REDIS_HOST=gateway-redis" in gateway
    store = SERVICES["gateway-redis"]
    assert "volumes" not in store
    command = " ".join(store["command"].split())
    assert '--save ""' in command and "--appendonly no" in command and "--maxmemory-policy volatile-ttl" in command


def test_every_redis_healthcheck_authenticates_and_looks_for_the_reply():
    for service, variable in (
        ("redis", "REDIS_PASSWORD"), ("langfuse-redis", "LANGFUSE_REDIS_PASSWORD"), ("gateway-redis", "SESSION_REDIS_PASSWORD"),
    ):
        body = SERVICES[service]
        assert f"REDISCLI_AUTH=${{{variable}:?" in " ".join(body["environment"]), service
        assert body["healthcheck"]["test"] == ["CMD-SHELL", "redis-cli ping | grep -q PONG"], service


def test_alertmanager_shares_a_network_with_the_ntfy_server_it_delivers_to_by_default():
    start = (REPO_ROOT / "config/alertmanager/start.sh").read_text()
    host = re.search(r"bundled='https?://([\w-]+)", start).group(1)
    assert host == "ntfy"
    assert _reachable("alertmanager", host)
