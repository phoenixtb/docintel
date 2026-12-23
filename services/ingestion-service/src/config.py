"""Ingestion service configuration."""

from functools import lru_cache

from pydantic import Field, model_validator
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    # Object storage is configured by OBJECT_STORE_* and read by
    # docintel_common.object_store.ObjectStoreConfig.from_env().

    # --- Qdrant ---
    qdrant_url: str = Field(default="http://qdrant:6333", alias="QDRANT_URL")
    qdrant_api_key: str | None = Field(default=None, alias="QDRANT_API_KEY")

    # --- LLM Engine (OpenAI-compatible) ---
    # Embeddings endpoint — LMForge by default
    llm_embed_url: str = Field(default="http://host.docker.internal:11430/v1", alias="LLM_EMBED_URL")
    llm_embed_model: str = Field(default="qwen3-embed:0.6b:8bit", alias="LLM_EMBED_MODEL")
    llm_embed_dim: int = Field(default=1024, alias="LLM_EMBED_DIM")
    llm_api_key: str = Field(default="none", alias="LLM_API_KEY")

    # VLM (escalation path — multimodal OCR for bitmap-heavy / complex pages)
    llm_vlm_url: str = Field(default="http://host.docker.internal:11430/v1", alias="LLM_VLM_URL")
    llm_vlm_model: str = Field(default="qwen2.5-vl:3b:4bit", alias="LLM_VLM_MODEL")
    vlm_max_concurrency: int = Field(default=2, alias="VLM_MAX_CONCURRENCY")
    vlm_render_dpi: int = Field(default=150, alias="VLM_RENDER_DPI")
    # How long a document's pages wait, together, for a busy LMForge (a 503 other than "model not
    # on disk") before escalated pages keep their Tesseract text. Assumes LMForge's 503 wording.
    vlm_busy_wait_s: float = Field(default=180.0, ge=0, alias="VLM_BUSY_WAIT_S")

    # --- Zip archives (Office files: .docx, .pptx, .xlsx) — src/archive_guard.py ---
    # Refused before a reader opens them when their parts would unpack to more than this in all,
    # or there are more parts. The readers load parts whole, so the size bounds their memory;
    # 256 MiB of XML stays well inside the service's 3G memory limit.
    archive_max_unpacked_mb: int = Field(default=256, ge=1, alias="ARCHIVE_MAX_UNPACKED_MB")
    archive_max_members: int = Field(default=10_000, ge=1, alias="ARCHIVE_MAX_MEMBERS")

    # --- Document service (chunk persist + status callback) ---
    document_service_url: str = Field(
        default="http://document-service:8081",
        alias="DOCUMENT_SERVICE_URL",
    )
    # The services this one accepts calls from and their public keys:
    # `issuer=key[,key];issuer=key` (base64 SPKI DER, EC P-256). Empty: no service may call.
    internal_service_public_keys: str = Field(default="", alias="INTERNAL_SERVICE_PUBLIC_KEYS")
    # This service's own key, base64 PKCS#8 DER (EC P-256): signs its calls to document-service.
    internal_service_private_key: str = Field(default="", alias="INTERNAL_SERVICE_PRIVATE_KEY")
    # Public keys the gateway's X-Internal-Identity token is verified with: comma-separated
    # base64 SPKI DER, EC P-256. Required; the service does not start without a usable key.
    internal_identity_public_keys: str = Field(
        default="",
        alias="INTERNAL_IDENTITY_PUBLIC_KEYS",
    )

    # --- PostgreSQL (read-only access to admin.model_profiles for VLM sampling) ---
    # docintel_documents role has SELECT on admin.model_profiles via init.sql grant.
    postgres_url: str = Field(
        default=(
            "postgresql://docintel_documents:docintel_documents_secret"
            "@postgres:5432/docintel"
        ),
        alias="POSTGRES_URL",
    )

    # --- Docling ---
    # The image's models (docker/bake_models.py); outside the image Docling downloads.
    docling_artifacts_path: str = Field(
        default="/opt/models/docling",
        alias="DOCLING_ARTIFACTS_PATH",
    )
    # TokenAwareSplitter's tokenizer: a Hugging Face id, or the folder the image bakes it into.
    splitter_tokenizer: str = Field(default="bert-base-uncased", alias="SPLITTER_TOKENIZER")
    docling_do_ocr: bool = Field(default=False, alias="DOCLING_DO_OCR")

    # Feature flag: enable per-page router (Phase 2/3). Set to True after smoke tests pass.
    ingestion_use_page_routing: bool = Field(default=True, alias="INGESTION_USE_PAGE_ROUTING")
    docling_do_table_structure: bool = Field(default=True, alias="DOCLING_DO_TABLE_STRUCTURE")

    # --- Ingestion pipeline ---
    # Maximum concurrent documents processed (asyncio.Semaphore + ProcessPoolExecutor size)
    docling_max_workers: int = Field(default=2, ge=1, alias="DOCLING_MAX_WORKERS")

    # Pages per shard for memory-bounded PDF processing (Phase 3)
    docling_shard_pages: int = Field(default=25, alias="DOCLING_SHARD_PAGES")

    # Embedding batch size (chunks per OpenAI API call)
    embedding_batch_size: int = Field(default=32, alias="EMBEDDING_BATCH_SIZE")

    # Minimum content length (chars) for a chunk to be indexed
    min_chunk_chars: int = Field(default=20, alias="MIN_CHUNK_CHARS")

    # --- Redis Streams ---
    redis_host: str = Field(default="redis", alias="REDIS_HOST")
    redis_port: int = Field(default=6379, alias="REDIS_PORT")
    redis_password: str | None = Field(default=None, alias="REDIS_PASSWORD")

    # documents.ready consumer (ADR-0006). An entry is delivered at most this many times;
    # the last failure marks the document FAILED and moves the entry to documents.ready.dlq.
    stream_max_deliveries: int = Field(default=3, ge=1, le=20, alias="STREAM_MAX_DELIVERIES")
    # Entries in flight are refreshed this often; one not refreshed for
    # stream_claim_idle_s belongs to a worker that stopped, or failed and is to be retried.
    stream_heartbeat_s: float = Field(default=20.0, gt=0, alias="STREAM_HEARTBEAT_S")
    stream_claim_idle_s: float = Field(default=120.0, gt=0, alias="STREAM_CLAIM_IDLE_S")
    stream_claim_every_s: float = Field(default=30.0, gt=0, alias="STREAM_CLAIM_EVERY_S")
    # A document still running after this long loses its heartbeat (hung parser): the entry is
    # delivered again and, after the last delivery, the document is FAILED.
    stream_document_deadline_s: float = Field(default=7200.0, gt=0, alias="STREAM_DOCUMENT_DEADLINE_S")

    @model_validator(mode="after")
    def _heartbeat_well_inside_claim_idle(self) -> "Settings":
        # One missed heartbeat must not be enough to lose an entry that is being worked on.
        if self.stream_heartbeat_s * 3 > self.stream_claim_idle_s:
            raise ValueError("STREAM_CLAIM_IDLE_S must be at least three times STREAM_HEARTBEAT_S")
        # Shorter than the claim time, every document would lose its entry while being worked on.
        if self.stream_document_deadline_s <= self.stream_claim_idle_s:
            raise ValueError("STREAM_DOCUMENT_DEADLINE_S must be longer than STREAM_CLAIM_IDLE_S")
        return self

    # Disable stream consumer in local dev / tests
    stream_consumer_enabled: bool = Field(default=True, alias="STREAM_CONSUMER_ENABLED")

    model_config = {"env_file": ".env", "extra": "ignore"}


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    return Settings()
