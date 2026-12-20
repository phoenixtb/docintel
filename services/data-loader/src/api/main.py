"""
Data Loader Service — FastAPI application.

Endpoints:
  GET  /datasets                           — list available sample datasets
  POST /datasets/load                      — start async bulk dataset load job
  GET  /datasets/load/{job_id}/progress    — SSE stream for job progress
  GET  /health

Auth: every endpoint except /health and /metrics requires the gateway's
X-Internal-Identity token for this service or another backend's
X-Internal-Service-Token (docintel_common.internal_auth). The tenant comes only
from the verified caller; a request without one is refused.
"""

import asyncio
import logging
from contextlib import asynccontextmanager
from typing import Annotated, NamedTuple
from uuid import UUID, uuid4

from docintel_common.errors import install_error_handlers
from docintel_common.internal_auth import (
    CallerRefused,
    VerifiedCaller,
    authenticate_request,
    load_identity_public_keys,
    load_service_private_key,
    load_service_public_keys,
)
from docintel_common.object_store import ObjectStore
from docintel_common.telemetry import configure_tracing
from docintel_common.tracing import TraceContext, configure_trace_logging
from fastapi import BackgroundTasks, Depends, FastAPI, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from ..adapters import HuggingFaceAdapter, LoadedFile
from ..config import get_settings
from ..document_client import (
    complete_data_source,
    create_data_source,
    fail_data_source,
)
from ..job_registry import JobRegistry
from ..storage import compute_content_hash, upload_file
from ..stream_publisher import StreamPublisher

logger = logging.getLogger(__name__)

_METRICS_ENABLED = False
try:
    from prometheus_fastapi_instrumentator import Instrumentator
    _METRICS_ENABLED = True
except ImportError:
    pass

_job_registry = JobRegistry()


@asynccontextmanager
async def lifespan(app: FastAPI):
    logger.info("Data loader service starting up")
    app.state.job_registry = _job_registry
    # Built at startup so missing/invalid OBJECT_STORE_* settings fail the boot,
    # not the first dataset load.
    app.state.object_store = ObjectStore.from_env()

    settings = get_settings()
    # Fail at startup, not on the first request, when a key is missing or unusable.
    load_identity_public_keys(settings.internal_identity_public_keys)
    load_service_public_keys(settings.internal_service_public_keys)
    load_service_private_key(settings.internal_service_private_key)
    publisher = StreamPublisher(
        host=settings.redis_host,
        port=settings.redis_port,
        password=settings.redis_password,
    )
    # Ensure the files.available stream + consumer group exist so document-service
    # consumers can subscribe before the first publish.
    await publisher.ensure_consumer_group()
    app.state.stream_publisher = publisher

    async def _eviction_loop() -> None:
        while True:
            await asyncio.sleep(60)
            _job_registry.evict_expired()

    eviction_task = asyncio.create_task(_eviction_loop())
    try:
        yield
    finally:
        eviction_task.cancel()
        await publisher.close()
        logger.info("Data loader service shutting down")


app = FastAPI(
    title="DocIntel Data Loader",
    version="1.0.0",
    docs_url="/docs",
    lifespan=lifespan,
)
install_error_handlers(app)

if _METRICS_ENABLED:
    Instrumentator().instrument(app).expose(app)

configure_trace_logging(service="data-loader")
# Requests served and httpx calls made become spans when TRACING_ENABLED=true (ADR-0013).
configure_tracing(app, service="data-loader")


@app.middleware("http")
async def tracing_middleware(request: Request, call_next):
    request_id = request.headers.get("X-Request-Id") or str(uuid4())
    # Tenant and user are unknown until require_internal_token has verified them.
    TraceContext.set(request_id, "-", "-")
    response = await call_next(request)
    response.headers["X-Request-Id"] = request_id
    return response


# =============================================================================
# Auth dependencies
# =============================================================================


# The name the gateway issues identity tokens for on routes to this service.
IDENTITY_AUDIENCE = "data-loader"


async def require_internal_token(request: Request) -> VerifiedCaller:
    """
    Authenticate the request (docintel_common.internal_auth.authenticate_request): the
    gateway's identity token for this service, or another backend's service token.
    No X-User-* or X-Tenant-* header is read after this point.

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
        raise HTTPException(status_code=403, detail="No tenant in the request identity.")
    return caller.tenant_id


InternalAuthDep = Annotated[VerifiedCaller, Depends(require_internal_token)]
TenantDep = Annotated[str, Depends(get_tenant_id)]


# =============================================================================
# Models
# =============================================================================


class DatasetInfo(BaseModel):
    key: str
    name: str
    domain: str
    description: str


class DatasetLoadRequest(BaseModel):
    datasets: list[str] = Field(default_factory=list)
    samples_per_dataset: int = Field(default=100, ge=1, le=1_000_000)
    # No tenant_id: the tenant comes only from the verified X-Tenant-Id header. The web UI
    # still sends one in the body; pydantic ignores unknown fields.


class DatasetLoadResponse(BaseModel):
    status: str
    datasets: list[str]
    message: str  # job_id — kept in `message` for web-UI backward compat


class HealthResponse(BaseModel):
    status: str
    service: str = "data-loader"


# =============================================================================
# Available datasets
# =============================================================================

_AVAILABLE_DATASETS: list[DatasetInfo] = [
    DatasetInfo(
        key="techqa",
        name="TechQA",
        domain="technical",
        description="Technical documentation Q&A pairs",
    ),
    DatasetInfo(
        key="hr_policies",
        name="HR Policies",
        domain="hr_policy",
        description="HR policy Q&A pairs",
    ),
    DatasetInfo(
        key="cuad",
        name="Legal Cases",
        domain="contracts",
        description="European Court legal cases (CUAD)",
    ),
]

_DOMAIN_HINTS: dict[str, str] = {d.key: d.domain for d in _AVAILABLE_DATASETS}


# =============================================================================
# Background load task
# =============================================================================


# One file can fail for a reason of its own. This many in a row mean that the object store or
# Redis is unavailable: each further file would wait through the clients' retries as well.
_MAX_FAILURES_IN_A_ROW = 3


class LoadResult(NamedTuple):
    published: int
    failed: int


class LoadStopped(Exception):
    """A dataset that was given up after `published` of its files."""

    def __init__(self, published: int) -> None:
        super().__init__(f"{published} files were queued before the load was stopped")
        self.published = published


async def _load_dataset_background(
    dataset_key: str,
    tenant_id: str,
    samples: int,
    data_source_id: UUID,
    registry: JobRegistry,
    job_id: str,
    publisher: "StreamPublisher",
    store: ObjectStore,
) -> LoadResult:
    """
    Per-dataset load pipeline (async bus path):
      1. HuggingFaceAdapter.fetch() → LoadedFile iterator (sync, run in executor)
      2. For each file: compute SHA-256 → upload to the object store → publish to files.available
      3. Emit SSE progress events after each published file
      4. Return how many files were published and how many were not

    Raises LoadStopped when no file could be published or _MAX_FAILURES_IN_A_ROW failed.
    """
    adapter = HuggingFaceAdapter()
    domain_hint = _DOMAIN_HINTS.get(dataset_key, "auto")
    loop = asyncio.get_running_loop()

    files: list[LoadedFile] = await loop.run_in_executor(
        None,
        lambda: list(adapter.fetch({"dataset_key": dataset_key, "samples": samples}, tenant_id)),
    )

    if not files:
        return LoadResult(0, 0)

    registry.set_total(job_id, len(files))
    published = failed = failed_in_a_row = 0

    for loaded_file in files:
        if failed_in_a_row == _MAX_FAILURES_IN_A_ROW:
            break
        content_hash = compute_content_hash(tenant_id, loaded_file.content)

        try:
            object_path = await loop.run_in_executor(
                None,
                lambda lf=loaded_file, ch=content_hash: upload_file(
                    store,
                    tenant_id=tenant_id,
                    content_hash=ch,
                    content=lf.content,
                    filename=lf.filename,
                    content_type="text/plain",
                ),
            )
        except Exception as e:
            logger.warning(
                "Object-store upload failed for %s (dataset=%s): %s",
                loaded_file.filename, dataset_key, e,
            )
            failed += 1
            failed_in_a_row += 1
            continue

        try:
            await publisher.publish_file_available({
                "objectPath":   object_path,
                "contentHash":  content_hash,
                "tenantId":     tenant_id,
                "filename":     loaded_file.filename,
                "contentType":  "text/plain",
                "fileSize":     len(loaded_file.content),
                "dataSourceId": str(data_source_id),
                "domainHint":   domain_hint,
                "metadata":     {
                    **loaded_file.metadata,
                    "source_dataset": dataset_key,
                },
            })
        except Exception as e:
            logger.warning(
                "Stream publish failed for %s (dataset=%s): %s",
                loaded_file.filename, dataset_key, e,
            )
            failed += 1
            failed_in_a_row += 1
            continue

        published += 1
        failed_in_a_row = 0
        registry.file_done(
            job_id, loaded_file.filename, domain_hint, deduplicated=False
        )

    if failed_in_a_row == _MAX_FAILURES_IN_A_ROW or published == 0:
        raise LoadStopped(published)
    return LoadResult(published, failed)


async def _run_bulk_load(
    datasets: list[str],
    tenant_id: str,
    samples_per_dataset: int,
    registry: JobRegistry,
    job_id: str,
    publisher: "StreamPublisher",
    store: ObjectStore,
) -> None:
    """
    Background worker: sequentially load each dataset.

    Files are uploaded to the object store and published to the files.available stream.
    document-service consumes the stream asynchronously, so there is no
    synchronous dedup result here. The data source document_count reflects
    the number of files published (not final registered count after dedup).
    """
    total_published = total_failed = 0

    for dataset_key in datasets:
        data_source: dict = {}
        try:
            data_source = await create_data_source(
                tenant_id=tenant_id,
                source_type="huggingface",
                source_config={
                    "dataset_key": dataset_key,
                    "samples": samples_per_dataset,
                },
            )
            data_source_id = UUID(data_source["id"])

            published, failed = await _load_dataset_background(
                dataset_key=dataset_key,
                tenant_id=tenant_id,
                samples=samples_per_dataset,
                data_source_id=data_source_id,
                registry=registry,
                job_id=job_id,
                publisher=publisher,
                store=store,
            )
            total_published += published
            total_failed += failed

            await complete_data_source(
                tenant_id=tenant_id,
                data_source_id=data_source_id,
                document_count=published,
            )
            logger.info(
                "Dataset load complete: key=%s tenant=%s published=%d failed=%d",
                dataset_key, tenant_id, published, failed,
            )

        except Exception as e:
            logger.exception("Dataset load failed for %s (tenant=%s)", dataset_key, tenant_id)
            if data_source.get("id"):
                try:
                    await fail_data_source(
                        tenant_id=tenant_id,
                        data_source_id=UUID(data_source["id"]),
                    )
                except Exception:
                    pass
            reason = f"Failed to load dataset '{dataset_key}'."
            if isinstance(e, LoadStopped):
                total_published += e.published
                reason = f"Loading stopped at '{dataset_key}': files could not be stored or queued."
            # About the whole job: an earlier dataset may miss files, a later one was not tried.
            registry.fail(
                job_id,
                f"{reason} Files queued: {total_published}. "
                f"Load again to add the rest: {', '.join(datasets)}.",
            )
            return

    registry.finish(job_id, registered=total_published, deduplicated=0, failed=total_failed)


# =============================================================================
# Endpoints
# =============================================================================


@app.get("/health", response_model=HealthResponse)
async def health() -> HealthResponse:
    return HealthResponse(status="ok")


@app.get("/datasets")
async def list_datasets(_: InternalAuthDep) -> dict:
    """Return the list of available sample datasets. Consumed by the web-UI Documents page."""
    return {"available_datasets": [d.model_dump() for d in _AVAILABLE_DATASETS]}


@app.post("/datasets/load", response_model=DatasetLoadResponse, status_code=202)
async def start_dataset_load(
    request: DatasetLoadRequest,
    background_tasks: BackgroundTasks,
    http_request: Request,
    tenant_id: TenantDep,
) -> DatasetLoadResponse:
    """
    Start bulk-loading sample datasets; returns 202 + job_id immediately.

    Subscribe to GET /datasets/load/{job_id}/progress for SSE progress updates.
    Isolation: job is scoped to the requesting tenant (JWT-derived X-Tenant-Id).
    """
    if not request.datasets:
        raise HTTPException(status_code=400, detail="No datasets specified.")

    unknown = [k for k in request.datasets if k not in _DOMAIN_HINTS]
    if unknown:
        raise HTTPException(
            status_code=400,
            detail=f"Unknown dataset key(s): {unknown}. Valid: {list(_DOMAIN_HINTS)}",
        )

    registry: JobRegistry = http_request.app.state.job_registry
    job_id = registry.create(tenant_id, request.datasets)

    publisher: StreamPublisher = http_request.app.state.stream_publisher
    background_tasks.add_task(
        _run_bulk_load,
        request.datasets,
        tenant_id,
        request.samples_per_dataset,
        registry,
        job_id,
        publisher,
        http_request.app.state.object_store,
    )

    return DatasetLoadResponse(
        status="started",
        datasets=request.datasets,
        message=job_id,
    )


@app.get("/datasets/load/{job_id}/progress")
async def dataset_load_progress(
    job_id: str,
    http_request: Request,
    tenant_id: TenantDep,
) -> StreamingResponse:
    """
    SSE stream for dataset load job progress.

    Isolation: job_id is UUID4 (unguessable) AND we validate X-Tenant-Id so
    cross-tenant reads are impossible.
    """
    registry: JobRegistry = http_request.app.state.job_registry
    job = registry.get_validated(job_id, tenant_id)
    if job is None:
        raise HTTPException(status_code=404, detail="Job not found or access denied.")

    return StreamingResponse(
        registry.stream(job_id, tenant_id),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )
