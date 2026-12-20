"""ask_follow_up() against a stub of the conversation API: no stack needed."""

import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from run_tests import ask_follow_up


@pytest.fixture
def api():
    """Stores an exchange on the second look, as the service stores it after the stream."""

    class Api(HTTPServer):
        looks = 0
        stored_after = 2
        exchanges = 0
        refuses = ""
        deleted: list = []

    class Handler(BaseHTTPRequestHandler):
        def _json(self, body: dict) -> None:
            data = json.dumps(body).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_POST(self):
            self.rfile.read(int(self.headers["Content-Length"]))
            if self.server.refuses == "POST":
                return self.send_error(503)
            self._json({"id": "c-1"})

        def do_GET(self):
            self.server.looks += 1
            if self.server.refuses == "GET":
                return self.send_error(401)
            stored = self.server.looks >= self.server.stored_after
            self._json({"messages": [{}, {}] * self.server.exchanges if stored else []})

        def do_DELETE(self):
            self.server.deleted.append(self.path)
            if self.server.refuses != "DELETE":  # else the connection just closes
                self._json({})

        def log_message(self, *_):
            pass

    server = Api(("127.0.0.1", 0), Handler)
    server.deleted = []
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield server
    server.shutdown()
    server.server_close()


def _run(api, ask_stub, first=("first",), **kwargs):
    def ask(question, extra):
        api.exchanges += 1
        return ask_stub(question, extra)

    return ask_follow_up(
        base_url=f"http://127.0.0.1:{api.server_port}", first_questions=first, follow_up="and then?",
        tenant_id="e2e", bearer_token="t", ask=ask, sleep=lambda _: None, **kwargs,
    )


def _result(error=None, **extra):
    return {"error": error, "sources": ["s"], "source_count": 1, **extra}


def test_asks_the_first_question_in_full_and_the_follow_up_once_it_is_stored(api):
    asked = []

    def ask(question, extra):
        asked.append((question, extra, api.looks))
        return _result(of=question)

    assert _run(api, ask)["of"] == "and then?"
    assert asked == [
        ("first", {"conversation_id": "c-1", "retrieve_only": False}, 0),
        ("and then?", {"conversation_id": "c-1"}, 2),
    ]
    assert api.deleted == ["/api/v1/conversations/c-1"]


def test_a_failed_first_question_is_an_error_and_not_a_missed_document(api):
    result = _run(api, lambda question, extra: _result(error="boom"))
    assert result["error"] == "first question failed: boom"
    assert api.deleted


def test_an_exchange_that_is_never_stored_is_an_error(api):
    api.stored_after = 10_000
    result = _run(api, lambda question, extra: _result(), stored_within_s=2)
    assert result["error"] == "first exchange was not stored"
    assert result["source_count"] == 0


@pytest.mark.parametrize(("refused", "error"), [("POST", "conversation not created"), ("GET", "conversation not read")])
def test_a_failing_conversation_api_is_an_error_of_this_question_only(api, refused, error):
    api.refuses = refused
    result = _run(api, lambda question, extra: _result())
    assert result["error"].startswith(error)
    assert result["sources"] == []


def test_a_conversation_that_cannot_be_deleted_costs_nothing(api):
    api.refuses = "DELETE"
    assert _run(api, lambda question, extra: _result())["error"] is None


def test_several_first_questions_are_asked_in_turn_each_once_the_one_before_is_stored(api):
    asked = []

    def ask(question, extra):
        asked.append((question, api.exchanges))
        return _result()

    _run(api, ask, first=["first", "second"])
    assert asked == [("first", 1), ("second", 2), ("and then?", 3)]
