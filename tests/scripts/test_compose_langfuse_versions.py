"""
Static-parse tests: Langfuse web and worker run the same exact version, and the worker starts
after web. Web registers the
background migrations of its release and the worker carries their code; an older worker logs
"Cannot find module" at each start and no later migration runs.
"""

import pathlib
import re

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
SERVICES = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())["services"]


def test_langfuse_web_and_worker_are_pinned_to_one_version():
    web = re.fullmatch(r"langfuse/langfuse:(\d+\.\d+\.\d+)", SERVICES["langfuse-web"]["image"])
    worker = re.fullmatch(r"langfuse/langfuse-worker:(\d+\.\d+\.\d+)", SERVICES["langfuse-worker"]["image"])

    assert web and worker, "pin both to an exact version, not to a rolling tag or a digest"
    assert web.group(1) == worker.group(1)


def test_the_langfuse_worker_waits_for_a_healthy_web_but_not_forever():
    # A background migration that does not find the tables web creates fails for good.
    assert SERVICES["langfuse-web"]["healthcheck"]["test"]
    assert SERVICES["langfuse-worker"]["depends_on"]["langfuse-web"] == {
        "condition": "service_healthy",
        "required": False,
    }
