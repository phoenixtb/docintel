"""
config/alertmanager/start.sh: where Alertmanager delivers, with which token, and what it never
sends where (docs/adr/0018-alerts-to-ntfy.md). The script is run with a stand-in for the
Alertmanager binary; check-alert-rules.sh validates the configurations it writes with amtool.
"""

import os
import pathlib
import stat
import subprocess

import pytest
import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
START = REPO_ROOT / "config/alertmanager/start.sh"
CONFIG = REPO_ROOT / "config/alertmanager/alertmanager.yml"
BUNDLED = "http://ntfy/docintel-alerts?template=alertmanager"


def _start(tmp_path: pathlib.Path, **env: str) -> dict:
    fake = tmp_path / "alertmanager"
    fake.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$(dirname "$0")/args"\n')
    fake.chmod(0o755)
    subprocess.run(
        ["sh", str(START)],
        env={
            "PATH": os.environ["PATH"],
            "ALERTMANAGER_CONFIG_IN": str(CONFIG),
            "ALERTMANAGER_WORK_DIR": str(tmp_path),
            "ALERTMANAGER_BIN": str(fake),
            **env,
        },
        check=True,
    )
    return yaml.safe_load((tmp_path / "alertmanager.yml").read_text())


def _read(path: pathlib.Path) -> str:
    return path.read_text()


def _webhooks(config: dict) -> dict[str, dict]:
    return {r["name"]: r["webhook_configs"][0] for r in config["receivers"]}


def test_with_no_url_alerts_go_to_the_bundled_ntfy_server_with_its_token(tmp_path):
    config = _start(tmp_path, NTFY_ALERT_TOKEN="tk_bundled")

    assert _read(tmp_path / "alert_webhook_url") == BUNDLED
    assert _read(tmp_path / "alert_webhook_token") == "tk_bundled"
    for hook in _webhooks(config).values():
        assert hook["http_config"]["authorization"]["credentials_file"] == str(tmp_path / "alert_webhook_token")


def test_critical_alerts_go_to_the_same_destination_with_urgent_priority(tmp_path):
    config = _start(tmp_path, NTFY_ALERT_TOKEN="tk_bundled")

    assert _read(tmp_path / "alert_webhook_url_urgent") == BUNDLED + "&priority=urgent"
    critical = [r for r in config["route"]["routes"] if r["matchers"] == ['severity="critical"']]
    assert [r["receiver"] for r in critical] == ["operators-urgent"]
    assert _webhooks(config)["operators-urgent"]["url_file"] == str(tmp_path / "alert_webhook_url_urgent")


def test_a_url_without_a_query_gets_the_priority_as_its_query(tmp_path):
    _start(tmp_path, ALERT_WEBHOOK_URL="https://hooks.example/alerts", NTFY_ALERT_TOKEN="tk_bundled")

    assert _read(tmp_path / "alert_webhook_url_urgent") == "https://hooks.example/alerts?priority=urgent"


def test_the_priority_goes_before_a_fragment_and_never_replaces_one_set_in_the_url(tmp_path):
    _start(tmp_path, ALERT_WEBHOOK_URL="https://hooks.example/a?x=1#part")
    assert _read(tmp_path / "alert_webhook_url_urgent") == "https://hooks.example/a?x=1&priority=urgent#part"

    _start(tmp_path, ALERT_WEBHOOK_URL="https://ntfy.sh/t?template=alertmanager&priority=high")
    assert _read(tmp_path / "alert_webhook_url_urgent") == "https://ntfy.sh/t?template=alertmanager&priority=high"


def test_another_destination_never_receives_the_bundled_servers_token(tmp_path):
    config = _start(tmp_path, ALERT_WEBHOOK_URL="https://ntfy.sh/team-topic?template=alertmanager", NTFY_ALERT_TOKEN="tk_bundled")

    assert _read(tmp_path / "alert_webhook_url") == "https://ntfy.sh/team-topic?template=alertmanager"
    assert not (tmp_path / "alert_webhook_token").exists()
    assert all("http_config" not in hook for hook in _webhooks(config).values())
    assert "tk_bundled" not in (tmp_path / "alertmanager.yml").read_text()


def test_another_destination_gets_its_own_token(tmp_path):
    config = _start(tmp_path, ALERT_WEBHOOK_URL="https://ntfy.sh/team-topic", ALERT_WEBHOOK_TOKEN="tk_team", NTFY_ALERT_TOKEN="tk_bundled")

    assert _read(tmp_path / "alert_webhook_token") == "tk_team"
    assert all("authorization" in hook["http_config"] for hook in _webhooks(config).values())


def test_the_written_destination_and_token_are_readable_by_their_owner_only(tmp_path):
    _start(tmp_path, NTFY_ALERT_TOKEN="tk_bundled")

    for name in ("alert_webhook_url", "alert_webhook_url_urgent", "alert_webhook_token", "alertmanager.yml"):
        assert stat.S_IMODE((tmp_path / name).stat().st_mode) == 0o600, name


def test_alertmanager_is_started_on_the_written_configuration_with_no_cluster_port(tmp_path):
    _start(tmp_path, NTFY_ALERT_TOKEN="tk_bundled")

    args = (tmp_path / "args").read_text().splitlines()
    assert f"--config.file={tmp_path / 'alertmanager.yml'}" in args
    assert "--cluster.listen-address=" in args


@pytest.mark.parametrize("variable", ["ALERT_WEBHOOK_URL", "ALERT_WEBHOOK_TOKEN", "NTFY_ALERT_TOKEN"])
def test_alertmanager_does_not_inherit_the_destination_or_tokens(tmp_path, variable):
    fake = tmp_path / "alertmanager"
    fake.write_text('#!/bin/sh\nenv > "$(dirname "$0")/env"\n')
    fake.chmod(0o755)
    subprocess.run(
        ["sh", str(START)],
        env={
            "PATH": os.environ["PATH"], "ALERTMANAGER_CONFIG_IN": str(CONFIG), "ALERTMANAGER_WORK_DIR": str(tmp_path),
            "ALERTMANAGER_BIN": str(fake), "ALERT_WEBHOOK_URL": "https://x.example", "ALERT_WEBHOOK_TOKEN": "tk_x",
            "NTFY_ALERT_TOKEN": "tk_bundled",
        },
        check=True,
    )

    assert f"{variable}=" not in (tmp_path / "env").read_text()
