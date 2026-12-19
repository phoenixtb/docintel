"""
Static-parse tests: each container loads only the Zitadel env files it reads.

start.sh writes four files (scripts/lib/zitadel_env.sh): generated.env (ids, no
secrets), actions.env (read-only PAT, actions signing key, project id), admin-service.env
(the PAT of the account that can create orgs and change role grants) and gateway.env
(the client secret of the browser session). A container that loads a file gets every
secret in it, so these assertions are the boundary that keeps the writer PAT inside
admin-service, the session secret inside the gateway, and every secret out of the
browser-facing web-ui.
"""

import pathlib
import subprocess

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
COMPOSE_FILES = sorted(REPO_ROOT.glob("docker-compose*.yml"))

GENERATED = "config/zitadel/generated.env"
ACTIONS = "config/zitadel/actions.env"
ADMIN_SERVICE = "config/zitadel/admin-service.env"
GATEWAY = "config/zitadel/gateway.env"
SECRET_FILES = {ACTIONS, ADMIN_SERVICE, GATEWAY}


def _env_files(compose_file: pathlib.Path) -> dict[str, set[str]]:
    """service → env_file paths (normalised, either list form), for one compose file."""
    services = (yaml.safe_load(compose_file.read_text()) or {}).get("services") or {}
    result = {}
    for name, service in services.items():
        entries = (service or {}).get("env_file") or []
        if isinstance(entries, str):
            entries = [entries]
        paths = {(e["path"] if isinstance(e, dict) else e).removeprefix("./") for e in entries}
        result[name] = paths
    return result


BASE = _env_files(REPO_ROOT / "docker-compose.yml")


def test_api_gateway_loads_the_ids_and_its_own_session_client_only():
    assert BASE["api-gateway"] == {GENERATED, GATEWAY}


def test_web_ui_loads_no_zitadel_file_at_all():
    # The app signs in through the gateway and is told nothing about the IdP.
    assert BASE["web-ui"] == set()


def test_admin_service_loads_the_ids_and_its_own_writer_pat_only():
    assert BASE["admin-service"] - {"config/defaults.env"} == {GENERATED, ADMIN_SERVICE}


def test_docintel_actions_loads_its_own_file_only():
    assert BASE["docintel-actions"] == {ACTIONS}


def test_no_compose_file_gives_a_secret_file_to_any_other_service():
    owners = {ACTIONS: "docintel-actions", ADMIN_SERVICE: "admin-service", GATEWAY: "api-gateway"}
    for compose_file in COMPOSE_FILES:
        for service, paths in _env_files(compose_file).items():
            for secret_file in paths & SECRET_FILES:
                assert service == owners[secret_file], f"{compose_file.name}: {service} loads {secret_file}"


def test_the_admin_service_pat_is_listed_after_generated_env_so_it_cannot_be_overridden():
    # Compose applies env_file entries in order; a later file wins for a repeated key.
    services = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())["services"]
    entries = [e.removeprefix("./") for e in services["admin-service"]["env_file"]]
    assert entries.index(ADMIN_SERVICE) > entries.index(GENERATED)


def test_every_zitadel_env_file_is_gitignored():
    for path in (
        GENERATED,
        ACTIONS,
        ADMIN_SERVICE,
        GATEWAY,
        "config/zitadel/e2e-sa-key.json",
        "config/zitadel/e2e-reader-sa-key.json",
    ):
        ignored = subprocess.run(["git", "check-ignore", "-q", path], cwd=REPO_ROOT, check=False)
        assert ignored.returncode == 0, f"{path} is not gitignored"
