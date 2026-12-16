"""
Ingestion Service — FastAPI application.

Endpoints:
  POST /ingest                — trigger async ingestion of a document from the object store
  DELETE /vectors/{tid}/{did} — delete document vectors from Qdrant
  DELETE /vectors/{tid}       — delete all tenant vectors from Qdrant
  GET /health
  GET /metrics

Auth: all non-health endpoints require the gateway-injected X-Internal-Service-Token.
tenant_id is always taken from the gateway-injected X-Tenant-Id header (never
trusted from the request body) to prevent cross-tenant isolation bypass.

Dataset loading (previously /ingest/dataset/*) has been moved to the data-loader
service which uses content-addressed dedup and proper data source lifecycle tracking.
"""

import asyncio
import logging
import shutil
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Annotated, Optional

from fastapi import BackgroundTasks, Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from ..job_registry import JobRegistry

from docintel_common.internal_auth import CallerKind, VerifiedCaller, verify_caller
from docintel_common.messaging import RedisStreamBus, TOPIC_INGESTION_COMPLETE
from docintel_common.security import CLASSIFICATION_ORDER, Classification, DocumentACL
from docintel_common.tracing import TraceContext, configure_trace_logging
from docintel_common.errors import ApiError, install_error_handlers

from ..adapters import ObjectStoreAdapter, default_object_store
from ..config import get_settings
from ..stream_worker import run_stream_worker
from ..document_client import ChunkPayload, DocumentServiceClient
from ..pipeline import invalidate_pipeline_cache, run_ingestion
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


@asynccontextmanager
async def lifespan(app: FastAPI):
    logger.info("Ingestion service starting up")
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

configure_trace_logging()


@app.middleware("http")
async def tracing_middleware(request: Request, call_next):
    request_id = request.headers.get("X-Request-Id") or str(uuid.uuid4())
    tenant_id  = request.headers.get("X-Tenant-Id", "-")
    user_id    = request.headers.get("X-User-Id", "-")
    TraceContext.set(request_id, tenant_id, user_id)
    response = await call_next(request)
    response.headers["X-Request-Id"] = request_id
    return response


# =============================================================================
# Gateway auth dependency
# =============================================================================


TENANT_IDENTITY_MISSING = "TENANT_IDENTITY_MISSING"
TENANT_SCOPE_VIOLATION = "TENANT_SCOPE_VIOLATION"
PLATFORM_ADMIN_ROLE = "platform_admin"


def require_internal_token(
    request: Request,
    x_internal_service_token: Annotated[str | None, Header(alias="X-Internal-Service-Token")] = None,
    x_request_id: Annotated[str | None, Header(alias="X-Request-Id")] = None,
    x_tenant_id: Annotated[str | None, Header(alias="X-Tenant-Id")] = None,
    x_user_id: Annotated[str | None, Header(alias="X-User-Id")] = None,
) -> VerifiedCaller:
    """
    Verify X-Internal-Service-Token HMAC before trusting any X-* headers.

    Accepts the gateway form HMAC("{requestId}:{tenantId}:{userId}") and the service
    form HMAC(":{tenantId}:") that document-service's VectorStoreClient sends, and
    returns which one matched; see docintel_common.internal_auth.verify_caller.
    """
    import os
    secret = os.environ.get("INTERNAL_GATEWAY_SECRET", "")
    if not secret:
        logger.error("INTERNAL_GATEWAY_SECRET is not set; rejecting all requests.")
        raise HTTPException(status_code=403, detail="Service misconfiguration.")

    caller = verify_caller(
        token=x_internal_service_token or "",
        request_id=x_request_id or "",
        tenant_id=x_tenant_id or "",
        user_id=x_user_id or "",
        secret=secret,
    )
    if caller is None:
        logger.warning(
            "Invalid X-Internal-Service-Token — request may have bypassed the gateway "
            "(request_id=%s, tenant=%s, user=%s)",
            x_request_id, x_tenant_id, x_user_id,
        )
        raise HTTPException(
            status_code=403,
            detail="Missing or invalid internal service token. All requests must pass through the API Gateway.",
        )
    return caller


def get_tenant_id(caller: Annotated[VerifiedCaller, Depends(require_internal_token)]) -> str:
    """The verified tenant. There is no fallback: a request without one is refused."""
    if not caller.tenant_id:
        raise ApiError(403, TENANT_IDENTITY_MISSING, "No tenant in the request identity.")
    return caller.tenant_id


def get_user_clearance(
    _: Annotated[VerifiedCaller, Depends(require_internal_token)],
    x_user_clearance: Annotated[str | None, Header(alias="X-User-Clearance")] = None,
) -> Classification:
    try:
        return Classification((x_user_clearance or "internal").lower())
    except ValueError:
        return Classification.INTERNAL


GatewayUserDep = Annotated[VerifiedCaller, Depends(require_internal_token)]
TenantDep = Annotated[str, Depends(get_tenant_id)]
UserClearanceDep = Annotated[Classification, Depends(get_user_clearance)]


def authorise_vector_delete(
    path_tenant: str,
    caller: VerifiedCaller,
    caller_tenant: str,
    x_user_role: str | None,
) -> None:
    """
    Vectors are deleted only for the caller's own tenant.

    A service caller (document-service) signs for the tenant it deletes for, so the path
    tenant must be that tenant. A gateway-forwarded caller may name another tenant only
    as a platform admin (X-User-Role, set by the gateway from the token).
    """
    if path_tenant == caller_tenant:
        return
    if caller.kind is CallerKind.GATEWAY and x_user_role == PLATFORM_ADMIN_ROLE:
        return
    raise ApiError(
        403,
        TENANT_SCOPE_VIOLATION,
        f"Cannot delete vectors for tenant '{path_tenant}': caller is tenant '{caller_tenant}'.",
    )


# =============================================================================
# Request / Response models
# =============================================================================


class IngestRequest(BaseModel):
    document_id: str
    # Ignored: the tenant is the verified X-Tenant-Id. Kept so clients that still send
    # it are not refused.
    tenant_id: str = ""
    bucket: str
    object_path: str
    filename: str = Field(default="document")
    domain_hint: str = Field(default="auto")
    metadata: dict = Field(default_factory=dict)
    acl: DocumentACL = Field(default_factory=DocumentACL)


class IngestResponse(BaseModel):
    status: str
    document_id: str


class VectorDeleteResponse(BaseModel):
    deleted: bool
    document_id: Optional[str] = None
    tenant_id: Optional[str] = None


class HealthResponse(BaseModel):
    status: str
    service: str = "ingestion-service"


# =============================================================================
# Background ingestion task
# =============================================================================


async def _ingest_document_background(
    request: IngestRequest,
    effective_tenant_id: str,
    acl: DocumentACL | None = None,
) -> None:
    """
    Full ingestion pipeline executed in a background task:
      1. Download from the object store
      2. DoclingConverter → BM25 + Ollama embed → Qdrant write
      3. Persist chunks to PG
      4. Update document status in PG
    """
    adapter = ObjectStoreAdapter(default_object_store())
    tmp_paths: list[Path] = []

    try:
        tmp_paths = await adapter.fetch(
            {
                "bucket": request.bucket,
                "object_path": request.object_path,
                "filename": request.filename,
            }
        )

        loop = asyncio.get_running_loop()
        result = await loop.run_in_executor(
            None,
            run_ingestion,
            tmp_paths,
            request.document_id,
            effective_tenant_id,
            request.filename,
            request.domain_hint,
            request.metadata,
            None,
            acl or request.acl,
        )

        chunk_payloads = [
            ChunkPayload(
                chunk_id=c["chunk_id"],
                chunk_index=c["chunk_index"],
                content=c["content"],
                start_char=c["start_char"],
                end_char=c["end_char"],
                token_count=c["token_count"],
                metadata=c["metadata"],
            )
            for c in result["chunks"]
        ]

        doc_client = DocumentServiceClient()
        loop = asyncio.get_running_loop()
        await loop.run_in_executor(
            None,
            doc_client.persist_chunks,
            request.document_id,
            effective_tenant_id,
            chunk_payloads,
        )

        # Publish COMPLETED so IngestionCompleteConsumer (not bulkPersistChunks) drives status.
        cfg = get_settings()
        bus = RedisStreamBus(host=cfg.redis_host, port=cfg.redis_port, password=cfg.redis_password)
        await bus.publish(TOPIC_INGESTION_COMPLETE, {
            "documentId": request.document_id,
            "tenantId":   effective_tenant_id,
            "chunkCount": result["chunk_count"],
            "domain":     result["domain"],
            "status":     "COMPLETED",
        })
        await bus.close()

        logger.info(
            "Ingestion complete: document_id=%s chunks=%d domain=%s",
            request.document_id,
            result["chunk_count"],
            result["domain"],
        )

    except Exception as e:
        logger.exception("Ingestion failed for document %s", request.document_id)
        try:
            cfg = get_settings()
            bus = RedisStreamBus(
                host=cfg.redis_host,
                port=cfg.redis_port,
                password=cfg.redis_password,
            )
            await bus.publish(TOPIC_INGESTION_COMPLETE, {
                "documentId":   request.document_id,
                "tenantId":     effective_tenant_id,
                "chunkCount":   0,
                "domain":       "general",
                "status":       "FAILED",
                "errorMessage": str(e),
            })
            await bus.close()
        except Exception as publish_err:
            logger.error(
                "Failed to publish ingestion.complete FAILED for document %s: %s",
                request.document_id, publish_err,
            )
    finally:
        for p in tmp_paths:
            try:
                shutil.rmtree(p.parent, ignore_errors=True)
            except Exception:
                pass


# =============================================================================
# Endpoints
# =============================================================================


@app.get("/health", response_model=HealthResponse)
async def health():
    return HealthResponse(status="ok")


@app.post("/ingest", response_model=IngestResponse, status_code=202)
async def ingest_document(
    request: IngestRequest,
    background_tasks: BackgroundTasks,
    _user_id: GatewayUserDep,
    tenant_id: TenantDep,
    user_clearance: UserClearanceDep,
):
    """
    Accept a document ingestion job via REST (test/debug path only).

    Production traffic flows exclusively through the [documents.ready] Redis stream.
    Disabled by default (INGESTION_REST_ENABLED=false). Enable only for integration tests.
    """
    cfg = get_settings()
    if not cfg.ingestion_rest_enabled:
        raise HTTPException(
            status_code=404,
            detail="REST /ingest is disabled. Production ingestion runs through the documents.ready stream.",
        )

    if CLASSIFICATION_ORDER[request.acl.classification] > CLASSIFICATION_ORDER[user_clearance]:
        raise HTTPException(
            status_code=403,
            detail=(
                f"Cannot classify document as '{request.acl.classification.value}': "
                f"your clearance is '{user_clearance.value}'."
            ),
        )

    logger.info(
        "Ingestion job accepted via REST (test path): document_id=%s tenant=%s file=%s",
        request.document_id, tenant_id, request.filename,
    )
    background_tasks.add_task(_ingest_document_background, request, tenant_id, request.acl)
    return IngestResponse(status="accepted", document_id=request.document_id)


@app.delete("/vectors/{tenant_id}/{document_id}", response_model=VectorDeleteResponse)
async def delete_document_vectors(
    tenant_id: str,
    document_id: str,
    caller: GatewayUserDep,
    header_tenant_id: TenantDep,
    x_user_role: Annotated[str | None, Header(alias="X-User-Role")] = None,
):
    """Delete all Qdrant vectors for a specific document."""
    authorise_vector_delete(tenant_id, caller, header_tenant_id, x_user_role)
    loop = asyncio.get_running_loop()
    await loop.run_in_executor(None, delete_document_from_store, tenant_id, document_id)
    await loop.run_in_executor(None, invalidate_cache_for_tenant, tenant_id)
    return VectorDeleteResponse(deleted=True, document_id=document_id)


@app.delete("/vectors/{tenant_id}", response_model=VectorDeleteResponse)
async def delete_tenant_vectors(
    tenant_id: str,
    caller: GatewayUserDep,
    header_tenant_id: TenantDep,
    x_user_role: Annotated[str | None, Header(alias="X-User-Role")] = None,
):
    """Delete all Qdrant vectors and PG chunks for an entire tenant."""
    authorise_vector_delete(tenant_id, caller, header_tenant_id, x_user_role)
    loop = asyncio.get_running_loop()
    await loop.run_in_executor(None, delete_tenant_from_store, tenant_id)
    await loop.run_in_executor(None, invalidate_cache_for_tenant, tenant_id)
    invalidate_pipeline_cache(tenant_id)
    return VectorDeleteResponse(deleted=True, tenant_id=tenant_id)
