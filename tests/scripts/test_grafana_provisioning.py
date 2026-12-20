"""
Grafana starts with a broken data source or panel and says so only when someone opens the
dashboard, so the parts that failed that way are checked here.
"""

import json
import pathlib
import re

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
GRAFANA = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())["services"]["grafana"]
ENVIRONMENT = dict(entry.split("=", 1) for entry in GRAFANA["environment"])
DATASOURCES = sorted((REPO_ROOT / "config/grafana/provisioning/datasources").glob("*.yml"))
CLICKHOUSE_PLUGIN = "grafana-clickhouse-datasource"
# The plugin's numbers for the two result shapes; it refuses the name "time_series".
FORMAT = {"timeseries": 0, "table": 1}


def test_data_sources_use_only_variables_the_grafana_container_receives():
    assert DATASOURCES
    # Grafana knows ${NAME} but not ${NAME:-default}, which becomes an empty value.
    used = {
        name
        for path in DATASOURCES
        for line in path.read_text().splitlines()
        if not line.lstrip().startswith("#")
        for name in re.findall(r"\$\{([^}]*)\}", line)
    }
    assert used - set(ENVIRONMENT) == set()


def test_clickhouse_panels_name_their_result_shape_as_the_plugin_expects():
    targets = [
        (panel["title"], panel["type"], target)
        for path in (REPO_ROOT / "config/grafana/dashboards").glob("*.json")
        for panel in json.loads(path.read_text())["panels"]
        if panel.get("datasource", {}).get("type") == CLICKHOUSE_PLUGIN
        for target in panel["targets"]
    ]
    assert targets
    wrong = [
        title
        for title, panel_type, target in targets
        if target.get("queryType") != ("timeseries" if panel_type == "timeseries" else "table")
        or target.get("format") != FORMAT[target["queryType"]]
    ]
    assert wrong == []


def test_installed_plugins_have_a_version():
    unpinned = [p for p in ENVIRONMENT["GF_INSTALL_PLUGINS"].split(",") if not re.fullmatch(r"\S+ \d+\.\d+\.\d+", p)]
    assert unpinned == []
