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


class EcsJsonFormatter(logging.Formatter):
    """
    One JSON object per line, ECS field names (docs/contracts/log-fields.md).

    The ids of the request come from the record (TraceLogFilter put them there) and are left
    out when unknown ("-"). A value passed with `extra=` becomes a field of the line under its
    own name; a value json cannot encode is written as its `str`.
    """

    def __init__(self, service: str) -> None:
        super().__init__()
        self._service = service

    def format(self, record: logging.LogRecord) -> str:
        line: dict[str, object] = {
            "@timestamp": datetime.fromtimestamp(record.created, tz=timezone.utc)
            .isoformat(timespec="microseconds")
            .replace("+00:00", "Z"),
            "log": {"level": record.levelname, "logger": record.name},
            "process": {"pid": record.process, "thread": {"name": record.threadName}},
            "service": {"name": self._service},
            "message": record.getMessage(),
        }
        for field, attribute in (("requestId", "request_id"), ("tenantId", "tenant_id"), ("userId", "user_id")):
            value = getattr(record, attribute, "-")
            if value and value != "-":
                line[field] = value
        for name, value in vars(record).items():
            if name not in _RECORD_ATTRIBUTES and not name.startswith("_"):
                line.setdefault(name, value)
        if record.exc_info and record.exc_info[0] is not None:
            kind, error, trace = record.exc_info
            line["error"] = {
                "type": f"{kind.__module__}.{kind.__qualname__}",
                "message": str(error),
                "stack_trace": "".join(traceback.format_exception(kind, error, trace)),
            }
        line["ecs"] = {"version": ECS_VERSION}
        return json.dumps(line, default=str, ensure_ascii=False)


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
