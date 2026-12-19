"""Log lines: the JSON a line becomes, and that every logger of the process goes through it."""

from __future__ import annotations

import io
import json
import logging

import pytest

from docintel_common.tracing import (
    EcsJsonFormatter,
    TraceContext,
    TraceLogFilter,
    configure_trace_logging,
)


@pytest.fixture
def lines():
    """A logger writing JSON lines to a buffer; yields a function returning them parsed."""
    buffer = io.StringIO()
    handler = logging.StreamHandler(buffer)
    handler.addFilter(TraceLogFilter())
    handler.setFormatter(EcsJsonFormatter("rag-service"))
    logger = logging.getLogger("test.tracing")
    logger.handlers = [handler]
    logger.propagate = False
    logger.setLevel(logging.INFO)
    TraceContext.set("-", "-", "-")
    yield logger, lambda: [json.loads(line) for line in buffer.getvalue().splitlines()]
    logger.handlers = []
    TraceContext.set("-", "-", "-")


@pytest.fixture
def restored_logging():
    """configure_trace_logging rewires the root and uvicorn loggers; put them back."""
    names = ("", "uvicorn", "uvicorn.error", "uvicorn.access")
    before = {n: (logging.getLogger(n).handlers[:], logging.getLogger(n).propagate, logging.getLogger(n).level) for n in names}
    yield
    logging.captureWarnings(False)
    for name, (handlers, propagate, level) in before.items():
        logger = logging.getLogger(name)
        logger.handlers = handlers
        logger.propagate = propagate
        logger.setLevel(level)


def test_a_line_is_one_json_object_with_the_ecs_names(lines):
    logger, read = lines
    logger.info("Queued %s", "doc-1")

    raw = read()
    assert len(raw) == 1
    line = raw[0]
    assert line["message"] == "Queued doc-1"
    assert line["log"] == {"level": "INFO", "logger": "test.tracing"}
    assert line["service"] == {"name": "rag-service"}
    assert line["ecs"] == {"version": "8.11"}
    assert line["@timestamp"].endswith("Z") and "T" in line["@timestamp"]
    assert isinstance(line["process"]["pid"], int)
    assert line["process"]["thread"]["name"]


def test_the_ids_of_the_request_are_fields_and_unknown_ones_are_left_out(lines):
    logger, read = lines
    logger.info("before the request")
    TraceContext.set("req-1", "acme", "user-1")
    logger.info("during")
    TraceContext.set("req-2", "", "")
    logger.info("unverified caller")

    before, during, unverified = read()
    assert not {"requestId", "tenantId", "userId"} & before.keys()
    assert (during["requestId"], during["tenantId"], during["userId"]) == ("req-1", "acme", "user-1")
    assert unverified["requestId"] == "req-2"
    assert not {"tenantId", "userId"} & unverified.keys()


def test_a_message_with_a_newline_or_a_quote_stays_one_line(lines):
    logger, read = lines
    logger.info('first\nsecond "quoted"')

    assert read()[0]["message"] == 'first\nsecond "quoted"'


def test_an_exception_becomes_the_error_fields(lines):
    logger, read = lines
    try:
        raise ValueError("bad value")
    except ValueError:
        logger.exception("failed")

    error = read()[0]["error"]
    assert error["type"] == "builtins.ValueError"
    assert error["message"] == "bad value"
    assert "Traceback" in error["stack_trace"] and "ValueError: bad value" in error["stack_trace"]


def test_extra_values_are_fields_and_cannot_replace_the_lines_own(lines):
    logger, read = lines
    logger.info("processing", extra={"traceId": "0af7651916cd43dd8448eb211c80319c", "service": "forged", "odd": {1, 2}})

    line = read()[0]
    assert line["traceId"] == "0af7651916cd43dd8448eb211c80319c"
    assert line["service"] == {"name": "rag-service"}
    assert isinstance(line["odd"], str)


def test_json_is_chosen_by_the_argument_or_by_LOG_FORMAT_and_text_is_the_default(
    restored_logging, monkeypatch, capsys
):
    monkeypatch.delenv("LOG_FORMAT", raising=False)
    configure_trace_logging(service="svc")
    logging.getLogger("a").info("as text")
    monkeypatch.setenv("LOG_FORMAT", "ecs")
    configure_trace_logging(service="svc")
    logging.getLogger("a").info("as json")
    configure_trace_logging(service="svc", log_format="text")
    logging.getLogger("a").info("text again")

    text, as_json, again = capsys.readouterr().err.splitlines()
    assert text.endswith("a - as text") and not text.startswith("{")
    assert json.loads(as_json)["message"] == "as json"
    assert again.endswith("a - text again")


def test_uvicorns_loggers_write_through_the_same_handler(restored_logging, capsys):
    own = logging.StreamHandler(io.StringIO())
    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        logging.getLogger(name).handlers = [own]
        logging.getLogger(name).propagate = False

    configure_trace_logging(service="svc", log_format="ecs")
    logging.getLogger("uvicorn.error").info("Application startup complete.")
    logging.getLogger("uvicorn.access").info('%s - "%s %s HTTP/%s" %d', "10.0.0.1:1", "GET", "/health", "1.1", 200)

    startup, access = [json.loads(line) for line in capsys.readouterr().err.splitlines()]
    assert startup["log"]["logger"] == "uvicorn.error"
    assert access["message"] == '10.0.0.1:1 - "GET /health HTTP/1.1" 200'
    assert own.stream.getvalue() == ""


def test_a_librarys_warning_is_a_line_too(restored_logging, capsys):
    configure_trace_logging(service="svc", log_format="ecs")

    import warnings

    with warnings.catch_warnings():
        warnings.simplefilter("always")
        # catch_warnings put the plain printer back; logging's hook is what a service runs with.
        logging.captureWarnings(False)
        logging.captureWarnings(True)
        warnings.warn("Api key is used with an insecure connection.", UserWarning, stacklevel=1)

    (line,) = [json.loads(raw) for raw in capsys.readouterr().err.splitlines()]
    assert line["log"]["logger"] == "py.warnings"
    assert "Api key is used with an insecure connection." in line["message"]

