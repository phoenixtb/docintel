"""
The one error body of the DocIntel Python services.

Every error response (4xx/5xx) is an RFC 9457 problem document, served as
`application/problem+json` (docs/contracts/errors.md):

    {"type": "urn:docintel:problem:not-found", "title": "Not Found", "status": 404,
     "detail": "...", "code": "NOT_FOUND", "request_id": "..."}

Clients branch on `code`; `type` is the same name as a URI. Success payloads
are unaffected. Install once per FastAPI app:

    from docintel_common.errors import install_error_handlers
    install_error_handlers(app)

This registers handlers for `HTTPException` (including FastAPI's own
subclass), `RequestValidationError` (422s), and a catch-all for any
unhandled exception (mapped to 500 without leaking internals).

A plain `HTTPException` gets the generic code for its status (403 →
FORBIDDEN). Raise `ApiError` where a client must tell one refusal from
another (e.g. TENANT_IDENTITY_MISSING vs TENANT_SCOPE_VIOLATION).

A failure inside a stream that has already answered 200 is not an HTTP error
response and is not a problem document (docs/contracts/query-errors.md).
"""

from __future__ import annotations

import logging
import uuid
from http import HTTPStatus

from fastapi import Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from .tracing import TraceContext

logger = logging.getLogger(__name__)

_STATUS_CODES: dict[int, str] = {
    400: "BAD_REQUEST",
    401: "UNAUTHORIZED",
    403: "FORBIDDEN",
    404: "NOT_FOUND",
    405: "METHOD_NOT_ALLOWED",
    409: "CONFLICT",
    413: "PAYLOAD_TOO_LARGE",
    422: "VALIDATION_ERROR",
    429: "TOO_MANY_REQUESTS",
    500: "INTERNAL_ERROR",
    503: "SERVICE_UNAVAILABLE",
}


class ApiError(StarletteHTTPException):
    """An HTTP error with a stable, specific `code` in the problem document."""

    def __init__(self, status_code: int, code: str, message: str) -> None:
        super().__init__(status_code=status_code, detail=message)
        self.code = code


def _code_for_status(status_code: int) -> str:
    return _STATUS_CODES.get(status_code, f"HTTP_{status_code}")


def _current_request_id(request: Request) -> str:
    header_id = request.headers.get("X-Request-Id")
    if header_id:
        return header_id
    ctx_id = TraceContext.get_request_id()
    if ctx_id and ctx_id != "-":
        return ctx_id
    return str(uuid.uuid4())


PROBLEM_MEDIA_TYPE = "application/problem+json"


def problem_type(code: str) -> str:
    """`TENANT_NOT_FOUND` → `urn:docintel:problem:tenant-not-found`."""
    return "urn:docintel:problem:" + code.lower().replace("_", "-")


def _title(status_code: int) -> str:
    try:
        return HTTPStatus(status_code).phrase
    except ValueError:
        return f"HTTP {status_code}"


def problem(detail: str, status_code: int, request_id: str, code: str | None = None) -> dict:
    """The problem document for one error. Exposed for a response written
    outside the exception handlers."""
    code = code or _code_for_status(status_code)
    return {
        "type": problem_type(code),
        "title": _title(status_code),
        "status": status_code,
        "detail": detail,
        "code": code,
        "request_id": request_id,
    }


def _problem_response(detail: str, status_code: int, request: Request, code: str | None = None, headers=None):
    return JSONResponse(
        status_code=status_code,
        content=problem(detail, status_code, _current_request_id(request), code=code),
        headers=headers,
        media_type=PROBLEM_MEDIA_TYPE,
    )


def install_error_handlers(app) -> None:
    """Register the three handlers that standardize every error response."""

    @app.exception_handler(StarletteHTTPException)
    async def _http_exception_handler(request: Request, exc: StarletteHTTPException):
        detail = exc.detail
        message = detail if isinstance(detail, str) else str(detail)
        return _problem_response(
            message,
            exc.status_code,
            request,
            code=getattr(exc, "code", None),
            headers=getattr(exc, "headers", None),
        )

    @app.exception_handler(RequestValidationError)
    async def _validation_exception_handler(request: Request, exc: RequestValidationError):
        return _problem_response("Request validation failed.", 422, request, code="VALIDATION_ERROR")

    @app.exception_handler(Exception)
    async def _unhandled_exception_handler(request: Request, exc: Exception):
        logger.exception("Unhandled exception")
        return _problem_response("Internal server error.", 500, request)
