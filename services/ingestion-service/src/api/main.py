"""
Ingestion Service — FastAPI application.

Endpoints:
  DELETE /vectors/{tid}/{did} — delete document vectors from Qdrant
  DELETE /vectors/{tid}       — delete all tenant vectors from Qdrant
  GET /health
  GET /metrics

Auth: all non-health endpoints require the gateway's X-Internal-Identity token for
this service or another backend's X-Internal-Service-Token
(docintel_common.internal_auth). The tenant, role and clearance come only from the
verified caller, never from the request body or an X-* header.

Documents are ingested from the documents.ready stream only (stream_worker): every run is
named by document-service, and a request could not name one.
"""

import asyncio
import logging
import uuid
from contextlib import asynccontextmanager
from typing import Annotated, Optional

from fastapi import Depends, FastAPI, HTTPException, Request
from pydantic import BaseModel

from ..job_registry import JobRegistry

from docintel_common.internal_auth import (
    CallerRefused,
    VerifiedCaller,
    authenticate_request,
    load_identity_public_keys,
    load_service_private_key,
    load_service_public_keys,
)
from docintel_common.telemetry import carry_trace_into_executor_threads, configure_tracing
from docintel_common.tracing import TraceContext, configure_trace_logging
from docintel_common.errors import ApiError, install_error_handlers

from ..adapters import default_object_store
from ..config import get_settings
from ..stream_worker import run_stream_worker
from ..pipeline import invalidate_pipeline_cache
from ..stores import delete_document_from_store, delete_tenant_from_store, invalidate_cache_for_tenant

logger = logging.getLogger(__name__)

_METRICS_ENABLED = False
try:
    from prometheus_fastapi_instrumentator import Instrumentator
    from prometheus_client import Counter

    _METRICS_ENABLED = True
except ImportError:
    pass


_job_registry = JobRegistry()


def _log_stream_worker_end(task: asyncio.Task) -> None:
    """A worker that dies leaves a service that answers health checks and ingests nothing."""
    if not task.cancelled() and task.exception() is not None:
        logger.error("Stream worker stopped; documents.ready is no longer consumed", exc_info=task.exception())


@asynccontextmanager
async def lifespan(app: FastAPI):
    logger.info("Ingestion service starting up")
    # Vector deletes run on the loop's default executor; the executor carries the request's
    # trace into the thread, so the vector-store call is a span of that request.
    carry_trace_into_executor_threads()
    # Fail at startup, not on the first request, when the gateway's key is missing or unusable.
    load_identity_public_keys(get_settings().internal_identity_public_keys)
    load_service_public_keys(get_settings().internal_service_public_keys)
    load_service_private_key(get_settings().internal_service_private_key)
    app.state.job_registry = _job_registry

    # Haystack emits "Warming up component X..." on every Pipeline.run(), even when
    # warm_up() is already a no-op. Silence that per-run noise at INFO level.
    logging.getLogger("haystack.core.pipeline.base").setLevel(logging.WARNING)

    # Pre-warm the tokenizer once at startup so the first user document is fast.
    # Combined with the HF_HOME volume fix, this is a local cache hit (~10ms).
    try:
        from ..pipeline import TokenAwareSplitter
        _splitter = TokenAwareSplitter()
        _splitter.warm_up()
        logger.info("TokenAwareSplitter pre-warmed at startup")
    except Exception as exc:  # noqa: BLE001
        logger.warning("TokenAwareSplitter pre-warm failed (non-fatal): %s", exc)

    async def _eviction_loop() -> None:
        while True:
            await asyncio.sleep(60)
            _job_registry.evict_expired()

    settings = get_settings()
    # Fail the boot, not the first document, on missing/invalid OBJECT_STORE_*.
    default_object_store()
    eviction_task = asyncio.create_task(_eviction_loop())
    stream_task: asyncio.Task | None = None
    if settings.stream_consumer_enabled:
        stream_task = asyncio.create_task(run_stream_worker(settings))
        stream_task.add_done_callback(_log_stream_worker_end)
        logger.info("Redis Stream consumer task started")

    try:
        yield
    finally:
        eviction_task.cancel()
        if stream_task is not None:
            stream_task.cancel()
            try:
                await stream_task
            except asyncio.CancelledError:
                pass
        logger.info("Ingestion service shutting down")


app = FastAPI(
    title="DocIntel Ingestion Service",
    version="1.0.0",
    docs_url="/docs",
    lifespan=lifespan,
)
install_error_handlers(app)

if _METRICS_ENABLED:
    Instrumentator().instrument(app).expose(app)

configure_trace_logging(service="ingestion-service")
# Requests served and httpx calls made become spans when TRACING_ENABLED=true (ADR-0013).
configure_tracing(app, service="ingestion-service")


@app.middleware("http")
async def tracing_middleware(request: Request, call_next):
    request_id = request.headers.get("X-Request-Id") or str(uuid.uuid4())
    # Tenant and user are unknown until require_internal_token has verified them.
    TraceContext.set(request_id, "-", "-")
    response = await call_next(request)
    response.headers["X-Request-Id"] = request_id
    return response


# =============================================================================
# Gateway auth dependency
# =============================================================================


TENANT_IDENTITY_MISSING = "TENANT_IDENTITY_MISSING"
TENANT_SCOPE_VIOLATION = "TENANT_SCOPE_VIOLATION"
PLATFORM_ADMIN_ROLE = "platform_admin"


# The name the gateway issues identity tokens for on routes to this service.
IDENTITY_AUDIENCE = "ingestion-service"


async def require_internal_token(request: Request) -> VerifiedCaller:
    """
    Authenticate the request (docintel_common.internal_auth.authenticate_request): the
    gateway's identity token for this service, or the service token document-service's
    VectorStoreClient sends. No X-User-* or X-Tenant-* header is read after this point.

    async on purpose: a sync dependency runs in a worker thread, and the log context
    set there would not reach the endpoint.
    """
    settings = get_settings()
    try:
        caller = authenticate_request(
            request.headers,
            audience=IDENTITY_AUDIENCE,
            public_keys=load_identity_public_keys(settings.internal_identity_public_keys),
            service_keys=load_service_public_keys(settings.internal_service_public_keys),
        )
    except ValueError as e:
        logger.error("Identity public keys are unusable; rejecting all requests: %s", e)
        raise HTTPException(status_code=403, detail="Service misconfiguration.") from e
    except CallerRefused as refused:
        logger.warning("Request to %s refused: %s", request.url.path, refused.reason)
        raise HTTPException(
            status_code=403,
            detail=(
                "Missing or invalid internal credentials. "
                "All requests must pass through the API Gateway."
            ),
        ) from refused
    TraceContext.set(TraceContext.get_request_id(), caller.tenant_id or "-", caller.user_id or "-")
    return caller


def get_tenant_id(caller: Annotated[VerifiedCaller, Depends(require_internal_token)]) -> str:
    """The verified tenant. There is no fallback: a request without one is refused."""
    if not caller.tenant_id:
        raise ApiError(403, TENANT_IDENTITY_MISSING, "No tenant in the request identity.")
    return caller.tenant_id


GatewayUserDep = Annotated[VerifiedCaller, Depends(require_internal_token)]
TenantDep = Annotated[str, Depends(get_tenant_id)]


def authorise_vector_delete(path_tenant: str, caller: VerifiedCaller, caller_tenant: str) -> None:
    """
    Vectors are deleted only for the caller's own tenant.

    A service caller (document-service) signs for the tenant it deletes for, so the path
    tenant must be that tenant. Another tenant may be named only by a platform admin,
    which only a gateway user can be: the role is part of the signed identity.
    """
    if path_tenant == caller_tenant:
        return
    if caller.role == PLATFORM_ADMIN_ROLE:
        return
    raise ApiError(
        403,
        TENANT_SCOPE_VIOLATION,
        f"Cannot delete vectors for tenant '{path_tenant}': caller is tenant '{caller_tenant}'.",
    )


# =============================================================================
# Request / Response models
# =============================================================================


class VectorDeleteResponse(BaseModel):
    deleted: bool
    document_id: Optional[str] = None
    tenant_id: Optional[str] = None


class HealthResponse(BaseModel):
    status: str
    service: str = "ingestion-service"


# =============================================================================
# Endpoints
# =============================================================================


@app.get("/health", response_model=HealthResponse)
async def health():
    return HealthResponse(status="ok")


@app.delete("/vectors/{tenant_id}/{document_id}", response_model=VectorDeleteResponse)
async def delete_document_vectors(
    tenant_id: str,
    document_id: str,
    caller: GatewayUserDep,
    header_tenant_id: TenantDep,
):
    """Delete all Qdrant vectors for a specific document."""
    authorise_vector_delete(tenant_id, caller, header_tenant_id)
    loop = asyncio.get_running_loop()
    await loop.run_in_executor(None, delete_document_from_store, tenant_id, document_id)
    await loop.run_in_executor(None, invalidate_cache_for_tenant, tenant_id)
    return VectorDeleteResponse(deleted=True, document_id=document_id)


@app.delete("/vectors/{tenant_id}", response_model=VectorDeleteResponse)
async def delete_tenant_vectors(
    tenant_id: str,
    caller: GatewayUserDep,
    header_tenant_id: TenantDep,
):
    """Delete all Qdrant vectors and PG chunks for an entire tenant."""
    authorise_vector_delete(tenant_id, caller, header_tenant_id)
    loop = asyncio.get_running_loop()
    await loop.run_in_executor(None, delete_tenant_from_store, tenant_id)
    await loop.run_in_executor(None, invalidate_cache_for_tenant, tenant_id)
    invalidate_pipeline_cache(tenant_id)
    return VectorDeleteResponse(deleted=True, tenant_id=tenant_id)
