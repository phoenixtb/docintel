"""
A server that closes an idle connection first loses the request being sent on it at that
moment. Every uvicorn service must therefore keep one longer than its callers do.
"""

import re
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
GATEWAY = ROOT / "services/api-gateway/src/main/resources/application.yml"
VECTOR_STORE_CLIENT = (
    ROOT / "services/document-service/src/main/kotlin/com/docintel/document/service/VectorStoreClient.kt"
)
PYTHON_SERVICES = sorted(
    path for path in (ROOT / "services").glob("*/Dockerfile") if '"uvicorn"' in path.read_text()
)


def _longest_idle_of_a_caller() -> int:
    gateway = re.search(r"max-idle-time: \$\{GATEWAY_POOL_MAX_IDLE:(\d+)s\}", GATEWAY.read_text())
    document_service = re.search(
        r"maxIdleTime\(Duration\.ofSeconds\((\d+)\)\)", VECTOR_STORE_CLIENT.read_text()
    )
    assert gateway and document_service
    return max(int(gateway[1]), int(document_service[1]))


def test_there_are_python_services_to_check():
    assert len(PYTHON_SERVICES) == 4


@pytest.mark.parametrize("dockerfile", PYTHON_SERVICES, ids=lambda path: path.parent.name)
def test_a_python_service_keeps_idle_connections_longer_than_its_callers(dockerfile):
    keep_alive = re.search(r'"--timeout-keep-alive", "(\d+)"', dockerfile.read_text())
    assert keep_alive, f"{dockerfile.parent.name} uses uvicorn's 5 s"
    assert int(keep_alive[1]) > _longest_idle_of_a_caller()
