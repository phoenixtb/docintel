"""
An idle connection to Qdrant is given up before Qdrant closes it (about 5 s): a request sent
on a connection that is being closed is lost. A local HTTP server counts the connections; the
pool's clock is moved instead of waiting.
"""

import threading
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace

import httpcore._sync.http11 as connection_module
import pytest
from qdrant_client import QdrantClient

from docintel_common.vector_store import connection_options

BODY = b'{"result": {"collections": []}, "status": "ok", "time": 0.0}'


class _Clock:
    now = 1000.0

    def monotonic(self) -> float:
        return self.now


@pytest.fixture
def clock(monkeypatch: pytest.MonkeyPatch) -> _Clock:
    clock = _Clock()
    monkeypatch.setattr(connection_module, "time", clock)
    return clock


@pytest.fixture
def server() -> Iterator[SimpleNamespace]:
    seen = SimpleNamespace(connections=0, url="")

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def setup(self) -> None:
            seen.connections += 1
            super().setup()

        def do_GET(self) -> None:
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(BODY)))
            self.end_headers()
            self.wfile.write(BODY)

        def log_message(self, *args: object) -> None:
            pass

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    httpd.daemon_threads = True
    seen.url = f"http://127.0.0.1:{httpd.server_port}"
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    yield seen
    httpd.shutdown()
    httpd.server_close()


def test_a_connection_idle_for_longer_than_qdrant_is_sure_to_keep_it_is_not_used_again(
    server: SimpleNamespace, clock: _Clock
) -> None:
    client = QdrantClient(url=server.url, check_compatibility=False, **connection_options())
    client.get_collections()

    clock.now += 4.0
    client.get_collections()

    assert server.connections == 2


def test_calls_that_follow_each_other_share_a_connection(
    server: SimpleNamespace, clock: _Clock
) -> None:
    client = QdrantClient(url=server.url, check_compatibility=False, **connection_options())
    client.get_collections()

    clock.now += 1.0
    client.get_collections()

    assert server.connections == 1
