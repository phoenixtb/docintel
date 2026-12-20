"""
Distributed trace context for DocIntel Python services.

Stores request_id / tenant_id / user_id in contextvars so every log record
emitted during a request carries the same trace fields, even across async
boundaries and thread-pool executors.

Usage
-----
Middleware (FastAPI):
    from docintel_common.tracing import TraceContext
    TraceContext.set(request_id, tenant_id, user_id)

Logging, once at start-up:
    from docintel_common.tracing import configure_trace_logging
    configure_trace_logging(service="rag-service")

The format is text unless LOG_FORMAT=ecs (set by docker-compose.yml), which writes one JSON
object per line with the field names of docs/contracts/log-fields.md, the same the Kotlin
services write.
"""

from __future__ import annotations

import json
import logging
import os
import sys
import traceback
import uuid
from contextvars import ContextVar
from datetime import datetime, timezone

from docintel_common.telemetry import current_trace_ids

_request_id: ContextVar[str] = ContextVar("request_id", default="-")
_tenant_id:  ContextVar[str] = ContextVar("tenant_id",  default="-")
_user_id:    ContextVar[str] = ContextVar("user_id",    default="-")


class TraceContext:
    """Thread/coroutine-safe store for the current request's trace context."""

    @staticmethod
    def set(request_id: str, tenant_id: str, user_id: str) -> None:
        _request_id.set(request_id or str(uuid.uuid4()))
        _tenant_id.set(tenant_id or "-")
        _user_id.set(user_id or "-")

    @staticmethod
    def get_request_id() -> str:
        return _request_id.get()

    @staticmethod
    def get_tenant_id() -> str:
        return _tenant_id.get()

    @staticmethod
    def get_user_id() -> str:
        return _user_id.get()

    @staticmethod
    def as_headers() -> dict[str, str]:
        """Build headers dict for forwarding trace context to downstream services."""
        return {"X-Request-Id": _request_id.get()}


class TraceLogFilter(logging.Filter):
    """
    Injects trace context fields into every LogRecord so formatters can use them.

    Add to every handler:
        handler.addFilter(TraceLogFilter())

    Then use in format string:
        "%(asctime)s [%(request_id)s] [%(tenant_id)s] [%(user_id)s] %(levelname)-5s %(name)s - %(message)s"
    """

    def filter(self, record: logging.LogRecord) -> bool:
        record.request_id = _request_id.get()  # type: ignore[attr-defined]
        record.tenant_id  = _tenant_id.get()   # type: ignore[attr-defined]
        record.user_id    = _user_id.get()      # type: ignore[attr-defined]
        return True


LOG_FORMAT = (
    "%(asctime)s [%(request_id)s] [%(tenant_id)s] [%(user_id)s]"
    " %(levelname)-5s %(name)s - %(message)s"
)

# Attributes every LogRecord has; anything else on a record came from `extra=` and is a field.
_RECORD_ATTRIBUTES = frozenset(vars(logging.LogRecord("", 0, "", 0, "", None, None))) | {
    "message", "asctime", "taskName", "request_id", "tenant_id", "user_id",
    # uvicorn's access logger puts the coloured line here
    "color_message",
}

ECS_VERSION = "8.11"


# Fields of the contract a caller may set with `extra=`; any other key goes under "labels".
_EXTRA_FIELDS = frozenset({"traceId"})


def _plain(value: object, depth: int = 0) -> object:
    """A value json can write: containers copied with string keys, anything else as its `str`."""
    if value is None or isinstance(value, (bool, int, str)):
        return value
    if isinstance(value, float):
        return value if value == value and value not in (float("inf"), float("-inf")) else str(value)
    if depth < 4:
        if isinstance(value, dict):
            return {str(key): _plain(item, depth + 1) for key, item in value.items()}
        if isinstance(value, (list, tuple, set, frozenset)):
            return [_plain(item, depth + 1) for item in value]
    return str(value)


def _described(message: object) -> str:
    """The message template for the fallback line; its `repr` can raise as well."""
    try:
        return repr(message)[:500]
    except Exception:  # noqa: BLE001
        return f"<{type(message).__name__}>"


class EcsJsonFormatter(logging.Formatter):
    """
    One JSON object per line, ECS field names (docs/contracts/log-fields.md).

    The ids of the request come from the record (TraceLogFilter put them there) and are left
    out when unknown ("-"). A value passed with `extra=` is written under "labels", so a
    library's keyword (haystack logs `error=`, `url=`, `source=`) cannot take the name of a
    field of the contract; `traceId` alone is written at the top.

    A record that cannot be written as asked (an argument whose `str` raises, a message that
    does not format) is still written, as a line that says so: `logging` would otherwise
    print a traceback in its place and the line would be lost.
    """

    def __init__(self, service: str) -> None:
        super().__init__()
        self._service = service

    def format(self, record: logging.LogRecord) -> str:
        try:
            line = self._line(record)
        except Exception as failure:  # noqa: BLE001 - whatever a record holds, a line is written
            line = self._base(record, f"log line could not be formatted: {_described(record.msg)}")
            line["error"] = {"type": type(failure).__name__, "message": "while formatting the log line"}
        line["ecs"] = {"version": ECS_VERSION}
        return json.dumps(line, ensure_ascii=True, allow_nan=False)

    def _base(self, record: logging.LogRecord, message: str) -> dict[str, object]:
        return {
            "@timestamp": datetime.fromtimestamp(record.created, tz=timezone.utc)
            .isoformat(timespec="microseconds")
            .replace("+00:00", "Z"),
            "log": {"level": record.levelname, "logger": record.name},
            "process": {"pid": record.process, "thread": {"name": record.threadName}},
            "service": {"name": self._service},
            "message": message,
        }

    def _line(self, record: logging.LogRecord) -> dict[str, object]:
        line = self._base(record, record.getMessage())
        for field, attribute in (("requestId", "request_id"), ("tenantId", "tenant_id"), ("userId", "user_id")):
            value = getattr(record, attribute, "-")
            if value and value != "-":
                line[field] = str(value)
        # The span this line was written under. An explicit `extra={"traceId": ...}` wins, and
        # then the span id, which belongs to another trace, is left out.
        ids = current_trace_ids()
        if ids is not None and "traceId" not in vars(record):
            line["traceId"], line["spanId"] = ids
        labels: dict[str, object] = {}
        for name, value in vars(record).items():
            if name in _RECORD_ATTRIBUTES or not isinstance(name, str) or name.startswith("_"):
                continue
            if name in _EXTRA_FIELDS:
                line[name] = _plain(value)
            else:
                labels[name] = _plain(value)
        if record.stack_info:
            labels["stack_info"] = str(record.stack_info)
        if labels:
            line["labels"] = labels
        if record.exc_info and record.exc_info[0] is not None:
            kind, error, trace = record.exc_info
            line["error"] = {
                "type": f"{kind.__module__}.{kind.__qualname__}",
                "message": str(error),
                "stack_trace": "".join(traceback.format_exception(kind, error, trace)),
            }
        return line


# uvicorn gives these their own handlers and stops them at the logger; their lines would
# bypass the root handler and its format.
_UVICORN_LOGGERS = ("uvicorn", "uvicorn.error", "uvicorn.access")


def configure_trace_logging(
    level: int = logging.INFO, *, service: str = "unknown", log_format: str | None = None
) -> None:
    """
    Send every log line of the process through one handler on the root logger, with the
    request's ids on it. Call once at start-up.

    `log_format` "ecs" writes JSON; anything else the text pattern. It defaults to the
    LOG_FORMAT environment variable, which docker-compose.yml sets to "ecs".
    """
    chosen = (log_format if log_format is not None else os.environ.get("LOG_FORMAT", "")).strip().lower()
    handler = logging.StreamHandler(sys.stderr)
    handler.addFilter(TraceLogFilter())
    handler.setFormatter(EcsJsonFormatter(service) if chosen == "ecs" else logging.Formatter(LOG_FORMAT))
    root = logging.getLogger()
    root.handlers.clear()
    root.addHandler(handler)
    root.setLevel(level)
    for name in _UVICORN_LOGGERS:
        uvicorn_logger = logging.getLogger(name)
        uvicorn_logger.handlers.clear()
        uvicorn_logger.propagate = True
    # `warnings.warn` of a library prints to stderr on its own; as a record of the logger
    # "py.warnings" it is a line like any other.
    logging.captureWarnings(True)
