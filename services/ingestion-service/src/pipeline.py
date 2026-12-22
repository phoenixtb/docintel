"""
Hardware-aware Haystack ingestion pipeline.

Two-stage pipeline design:
  Stage 1 — Conversion (FileTypeRouter → per-format converter → DocumentJoiner):
    text/plain  → TextFileToDocument
    other types → DoclingConverter  (PDF, DOCX, PPTX, HTML — hardware-aware ONNX)
    Both branches merge via DocumentJoiner → raw Document objects with clean text

  Stage 2 — Ingestion (Embed + Index):
    MetadataEnricher → BM25SparseDocumentEmbedder → OpenAIDocumentEmbedder → DocumentWriter

Splitting into two stages allows domain classification to run between them:
  conversion → classify domain → build full metadata → ingestion

DoclingConverter accelerator selection (via docintel_common.detect_device):
  - MPS   on macOS Apple Silicon (dev / CI)
  - CUDA  on Linux with NVIDIA GPU (prod / K8s)
  - CPU   otherwise (ONNX with AVX-512 on server-class CPUs)

Sparse embedding model MUST match rag-service query side (Qdrant/bm25).
"""

import dataclasses
import gc
import hashlib
import logging
import threading
import uuid
from pathlib import Path
from typing import TYPE_CHECKING, List, Optional

import httpx

from haystack import Pipeline, component
from haystack.dataclasses import Document
from haystack.components.converters import TextFileToDocument
from haystack.components.joiners import DocumentJoiner
from haystack.components.routers import FileTypeRouter
from haystack.components.writers import DocumentWriter
from haystack.document_stores.types import DuplicatePolicy

from docintel_common.device import detect_device
from docintel_common.domain import get_domain_classifier
from docintel_common.security import DocumentACL

from .config import Settings, get_settings
from .stores import get_document_store

if TYPE_CHECKING:
    from .document_client import DocumentServiceClient, IngestCheckpoint

logger = logging.getLogger(__name__)

_conversion_pipeline_cache: dict[str, Pipeline] = {}
_ingestion_pipeline_cache: dict[str, Pipeline] = {}
_pdf_ingestion_pipeline_cache: dict[str, Pipeline] = {}
# Per-tenant threading.Locks: run_ingestion is called from ThreadPoolExecutor threads,
# so asyncio.Lock is not usable here — threading.Lock is the correct primitive.
_pipeline_locks: dict[str, threading.Lock] = {}
_pipeline_locks_guard = threading.Lock()  # protects writes to _pipeline_locks dict


# ---------------------------------------------------------------------------
# MetadataEnricher — Haystack component
# ---------------------------------------------------------------------------

@component
class MetadataEnricher:
    """
    Merges document-level metadata (document_id, tenant_id, filename, domain, …)
    into every Document's .meta before embedding and indexing.

    This ensures Qdrant payloads contain all fields needed for:
      - Document deletion (filter by document_id)
      - Tenant isolation verification
      - Domain-scoped retrieval (document_type field)
      - Source attribution in responses (filename)
      - RBAC (allowed_roles)
    """

    @component.output_types(documents=list[Document])
    def run(self, documents: list[Document], meta_override: dict) -> dict:
        for doc in documents:
            doc.meta = {**doc.meta, **meta_override}
        return {"documents": documents}


@component
class ChunkIdentity:
    """
    Gives each chunk the id and position of its place in one ingestion run.

    The id derives from (document, run, position), not from the content as Haystack's default
    does: the same run delivered twice overwrites its own points, two runs of a document never
    write the same point, and two documents with an identical page never share one.
    """

    @component.output_types(documents=list[Document])
    def run(self, documents: list[Document], document_id: str, attempt_id: str, offset: int = 0) -> dict:
        return {"documents": [
            dataclasses.replace(
                doc,
                id=chunk_id(document_id, attempt_id, offset + i),
                meta={**doc.meta, "chunk_index": offset + i},
            )
            for i, doc in enumerate(documents)
        ]}


# ---------------------------------------------------------------------------
# TokenAwareSplitter — exact BERT token counting, recursive splitting
# ---------------------------------------------------------------------------

@component
class TokenAwareSplitter:
    """
    Splits documents into chunks that are guaranteed to fit within the embedding
    model's token budget, using the exact tokenizer the model uses.

    nomic-embed-text-v1/v1.5 uses bert-base-uncased (WordPiece, 30k vocab).
    Counting tokens with that tokenizer — not characters, not tiktoken — is the
    only way to guarantee no chunk ever exceeds the model's context window,
    regardless of content (legal TOC dot leaders, code, binary-looking strings).

    Algorithm (recursive descent, no truncation):
      1. If text fits within max_tokens → keep as one chunk.
      2. Otherwise, try splitting on each separator in order:
         "\n\n", "\n", ". ", " "
         Any resulting piece that still exceeds max_tokens is recursed with the
         next separator.
      3. If all separators are exhausted and a piece still overflows (single
         long "word"), binary-search for the largest prefix that fits and emit
         it, then continue with the remainder. This is the only code path that
         splits inside a word, and it only fires for truly pathological input.
      4. Adjacent chunks are assembled with overlap_tokens of token overlap to
         preserve cross-boundary context.

    Haystack lifecycle:
      warm_up() is called automatically by Pipeline before the first run().
      [tokenizer] is a Hugging Face id or a folder; the image passes the folder it bakes
      (SPLITTER_TOKENIZER), so loading makes no network call.
    """

    def __init__(self, max_tokens: int = 512, overlap_tokens: int = 64, tokenizer: str = "bert-base-uncased") -> None:
        self.max_tokens = max_tokens
        self.overlap_tokens = overlap_tokens
        self.tokenizer = tokenizer
        self._tokenizer = None

    def warm_up(self) -> None:
        # Guard: Haystack calls warm_up() on every Pipeline.run(). Without this
        # check, AutoTokenizer.from_pretrained makes 4+ HuggingFace HEAD/GET
        # requests per document even when the model is locally cached, because
        # the transformers library validates cache freshness on every call.
        if self._tokenizer is not None:
            return
        from transformers import AutoTokenizer
        # model_max_length=int(1e9): we use this tokenizer only for counting tokens,
        # not for model inference. Setting an effectively unlimited model_max_length
        # prevents the "sequence too long (N > M)" warning that fires when encoding
        # a full pre-split document — which can be tens of thousands of tokens.
        self._tokenizer = AutoTokenizer.from_pretrained(self.tokenizer, model_max_length=int(1e9))
        logger.info("TokenAwareSplitter: tokenizer loaded (vocab=%d)", self._tokenizer.vocab_size)

    def _count(self, text: str) -> int:
        assert self._tokenizer is not None, "warm_up() was not called"
        # truncation=False + no max_length suppresses the "sequence too long" warning
        # that fires when encoding the full document before the first split.
        return len(self._tokenizer.encode(text, add_special_tokens=False, truncation=False))

    def _split_text(self, text: str) -> list[str]:
        """Return a list of non-empty chunks each fitting within max_tokens."""
        if not text.strip():
            return []
        if self._count(text) <= self.max_tokens:
            return [text]

        separators = ["\n\n", "\n", ". ", " "]
        return self._recurse(text, separators)

    def _recurse(self, text: str, separators: list[str]) -> list[str]:
        if self._count(text) <= self.max_tokens:
            return [text]

        if not separators:
            # Last resort: binary-search for the largest token-safe prefix.
            return self._hard_split(text)

        sep = separators[0]
        rest = separators[1:]
        parts = text.split(sep)

        # Re-attach the separator (except after last part) and recurse
        pieces: list[str] = []
        buf = ""
        for i, part in enumerate(parts):
            candidate = buf + part + (sep if i < len(parts) - 1 else "")
            if self._count(candidate) <= self.max_tokens:
                buf = candidate
            else:
                if buf.strip():
                    pieces.append(buf)
                # The current part alone might still be too big → recurse
                buf = part + (sep if i < len(parts) - 1 else "")
                if self._count(buf) > self.max_tokens:
                    sub = self._recurse(buf, rest)
                    pieces.extend(sub)
                    buf = ""
        if buf.strip():
            if self._count(buf) > self.max_tokens:
                pieces.extend(self._recurse(buf, rest))
            else:
                pieces.append(buf)

        return pieces if pieces else [text]

    def _hard_split(self, text: str) -> list[str]:
        """
        Split a single token-overflowing unit (no whitespace separators work)
        by binary-searching for the token boundary. Only fires for strings with
        no spaces/newlines that are individually longer than max_tokens.
        """
        words = text.split(" ")
        chunks: list[str] = []
        lo, hi = 0, 0
        while hi < len(words):
            candidate = " ".join(words[lo : hi + 1])
            if self._count(candidate) <= self.max_tokens:
                hi += 1
            else:
                if hi == lo:
                    # Single word exceeds limit — emit it anyway (unavoidable)
                    logger.warning(
                        "TokenAwareSplitter: single word exceeds %d tokens (%d chars); "
                        "emitting as-is",
                        self.max_tokens, len(words[lo]),
                    )
                    chunks.append(words[lo])
                    lo = hi = lo + 1
                else:
                    chunks.append(" ".join(words[lo:hi]))
                    lo = hi
        if lo < len(words):
            chunks.append(" ".join(words[lo:]))
        return [c for c in chunks if c.strip()]

    def _add_overlap(self, chunks: list[str]) -> list[str]:
        """
        Prepend the tail of the previous chunk (up to overlap_tokens) to each
        subsequent chunk so cross-boundary context is preserved.
        """
        if self.overlap_tokens == 0 or len(chunks) <= 1:
            return chunks

        result = [chunks[0]]
        for i in range(1, len(chunks)):
            prev_ids = self._tokenizer.encode(chunks[i - 1], add_special_tokens=False)
            tail_ids = prev_ids[-self.overlap_tokens:]
            tail_text = self._tokenizer.decode(tail_ids, skip_special_tokens=True)
            result.append(tail_text + " " + chunks[i])
        return result

    @component.output_types(documents=list[Document])
    def run(self, documents: list[Document]) -> dict:
        if self._tokenizer is None:
            self.warm_up()

        output: list[Document] = []
        for doc in documents:
            content = doc.content or ""
            raw_chunks = self._split_text(content)
            chunks_with_overlap = self._add_overlap(raw_chunks)

            for idx, chunk_text in enumerate(chunks_with_overlap):
                # Compute char offsets from the pre-overlap raw chunk position in the
                # original document. The overlap-extended chunk_text has a prefix from
                # the previous chunk, so using chunk_text.find() would give wrong offsets.
                if idx < len(raw_chunks):
                    raw_start = content.find(raw_chunks[idx])
                    raw_end = raw_start + len(raw_chunks[idx]) if raw_start >= 0 else 0
                    bert_tokens = self._count(raw_chunks[idx])
                else:
                    raw_start = 0
                    raw_end = 0
                    bert_tokens = 0

                output.append(Document(
                    content=chunk_text,
                    meta={
                        **doc.meta,
                        "split_id": idx,
                        "split_idx_start": raw_start,
                        "split_idx_end": raw_end,
                        "bert_token_count": bert_tokens,
                    },
                ))

        return {"documents": output}


def load_models(cfg: Settings) -> None:
    """Load the tokenizers every document needs, or raise.

    Called at startup: a model missing from the image, or a path that points away from it,
    stops the service before it reports healthy, instead of failing every document.
    """
    if cfg.docling_do_ocr or not cfg.ingestion_use_page_routing:
        # Docling's own OCR (RapidOCR) looks for its models in DOCLING_ARTIFACTS_PATH, and the
        # image carries none: OCR runs in the page router (Tesseract, VLM) instead.
        raise ValueError(
            "DOCLING_DO_OCR=true and INGESTION_USE_PAGE_ROUTING=false need Docling's OCR models, "
            "which this image does not carry; leave them at false and true"
        )
    TokenAwareSplitter(tokenizer=cfg.splitter_tokenizer).warm_up()
    # HybridChunker's default tokenizer, from DOCLING_ARTIFACTS_PATH as docling-core finds it.
    from docling_core.transforms.chunker.tokenizer import huggingface

    huggingface.get_default_tokenizer()


# ---------------------------------------------------------------------------
# Pipeline factories
# ---------------------------------------------------------------------------

def _build_pdf_pipeline_options(cfg: Settings, profile=None) -> "PdfPipelineOptions":
    """Build PdfPipelineOptions for a given PDF profile (or safe defaults)."""
    from docling.datamodel.pipeline_options import PdfPipelineOptions

    options = PdfPipelineOptions()
    options.do_table_structure = True  # TableFormer only fires on layout-detected tables

    if cfg.ingestion_use_page_routing:
        # Per-page router handles OCR externally — Docling only does layout + TableFormer
        options.do_ocr = False
    elif profile is not None:
        # Legacy Docling path: respect the profile's OCR recommendation
        options.do_ocr = profile.do_ocr
        if hasattr(options, "force_full_page_ocr") and profile.force_full_page_ocr:
            options.force_full_page_ocr = True
        if hasattr(options, "force_backend_text") and profile.force_backend_text:
            options.force_backend_text = True
    else:
        options.do_ocr = cfg.docling_do_ocr

    device = detect_device()
    options.accelerator_options.device = device
    logger.info(
        "Docling PDF options: strategy=%s ocr=%s table_structure=%s device=%s",
        getattr(profile, "strategy", "default"),
        options.do_ocr,
        options.do_table_structure,
        device.upper(),
    )
    return options


# The readers Docling may use on the plain path, by the format it finds in the content (not the
# name): those of the extensions document-service accepts (AcceptedFileTypes) and no other. .txt
# is read as text; .pdf takes the sharded path, so a PDF here is one under another name and is
# refused rather than read without page routing. Docling allows every format it knows by default,
# among them images, HTML, e-mail and audio: a file named notes.md could reach any of them.
DOCLING_FORMATS = ("docx", "doc", "pptx", "xlsx", "md", "csv", "rtf", "odt")
# A zip Docling recognises as no format it may read is unpacked, and each member converted as a
# document, by default. These are the smallest limits Docling takes (it refuses 0): at most one
# member of one byte, so nothing of substance is read (archive_guard refuses such a zip first).
DOCLING_CONVERT_LIMITS = {"max_zip_member_count": 1, "max_zip_member_size": 1, "max_zip_expanded_size": 1}


def _get_docling_converter(cfg: Settings, profile=None):
    """Return a hardware-aware DoclingConverter Haystack component (used for text/single-shard path)."""
    from docling.datamodel.base_models import InputFormat
    from docling.document_converter import DocumentConverter, PdfFormatOption
    from haystack_integrations.components.converters.docling import DoclingConverter, ExportType

    options = _build_pdf_pipeline_options(cfg, profile)

    return DoclingConverter(
        converter=DocumentConverter(
            allowed_formats=[InputFormat(name) for name in DOCLING_FORMATS],
            format_options={InputFormat.PDF: PdfFormatOption(pipeline_options=options)},
        ),
        export_type=ExportType.DOC_CHUNKS,
        convert_kwargs=dict(DOCLING_CONVERT_LIMITS),
    )


def _build_raw_docling_converter(cfg: Settings, profile=None) -> "DocumentConverter":
    """
    Build a raw docling DocumentConverter (not wrapped in Haystack) for the sharded PDF path.

    The sharded path calls converter.convert(path, page_range=...) directly per shard,
    then chunks with HybridChunker outside the Haystack pipeline.
    """
    from docling.datamodel.base_models import InputFormat
    from docling.document_converter import DocumentConverter, PdfFormatOption

    options = _build_pdf_pipeline_options(cfg, profile)
    return DocumentConverter(
        allowed_formats=[InputFormat.PDF],
        format_options={InputFormat.PDF: PdfFormatOption(pipeline_options=options)},
    )


def _build_conversion_pipeline(cfg: Settings) -> Pipeline:
    """
    Stage 1: file paths → raw Haystack Documents.

    FileTypeRouter dispatches by MIME type:
      text/plain  → TextFileToDocument (no extraction needed, already clean text)
      unclassified → DoclingConverter, limited to DOCLING_FORMATS
                     (PDF, Word, PowerPoint, Excel, Markdown, … — structure-aware extraction)
    DocumentJoiner merges both branches into a single document list.
    """
    pipeline = Pipeline()
    pipeline.add_component(
        "router",
        FileTypeRouter(mime_types=["text/plain"]),
    )
    pipeline.add_component(
        "text_converter",
        TextFileToDocument(encoding="utf-8"),
    )
    pipeline.add_component("docling_converter", _get_docling_converter(cfg))
    pipeline.add_component("joiner", DocumentJoiner())

    pipeline.connect("router.text/plain", "text_converter.sources")
    pipeline.connect("router.unclassified", "docling_converter.sources")
    pipeline.connect("text_converter.documents", "joiner.documents")
    pipeline.connect("docling_converter.documents", "joiner.documents")

    return pipeline


def _build_ingestion_pipeline(tenant_id: str, cfg: Settings) -> Pipeline:
    """Stage 2: enriched Documents → split → BM25 + dense embed → Qdrant write."""
    from haystack.components.embedders.openai_document_embedder import OpenAIDocumentEmbedder
    from haystack.utils import Secret
    from haystack_integrations.components.embedders.fastembed import FastembedSparseDocumentEmbedder

    document_store = get_document_store(tenant_id, cfg)

    pipeline = Pipeline()
    pipeline.add_component("enricher", MetadataEnricher())
    pipeline.add_component("identity", ChunkIdentity())
    # TokenAwareSplitter counts tokens with bert-base-uncased — the exact tokenizer
    # nomic-embed-text uses — so chunk limits are precise regardless of content.
    # 512 tokens/chunk, 64-token overlap: industry standard for 2048-context models.
    pipeline.add_component(
        "splitter",
        TokenAwareSplitter(max_tokens=512, overlap_tokens=64, tokenizer=cfg.splitter_tokenizer),
    )
    pipeline.add_component(
        "sparse_embedder",
        # model must match rag-service BM25SparseTextEmbedder(model_name="Qdrant/bm25")
        FastembedSparseDocumentEmbedder(model="Qdrant/bm25"),
    )
    pipeline.add_component(
        "embedder",
        OpenAIDocumentEmbedder(
            model=cfg.llm_embed_model,
            api_base_url=cfg.llm_embed_url,
            api_key=Secret.from_token(cfg.llm_api_key),
        ),
    )
    pipeline.add_component(
        "writer",
        DocumentWriter(
            document_store=document_store,
            policy=DuplicatePolicy.OVERWRITE,
        ),
    )

    pipeline.connect("enricher.documents", "splitter.documents")
    pipeline.connect("splitter.documents", "identity.documents")
    pipeline.connect("identity.documents", "sparse_embedder.documents")
    pipeline.connect("sparse_embedder.documents", "embedder.documents")
    pipeline.connect("embedder.documents", "writer.documents")

    logger.info("Built ingestion pipeline for tenant=%s", tenant_id)
    return pipeline


def _get_conversion_pipeline(cfg: Settings) -> Pipeline:
    """Conversion pipeline is tenant-independent; cached globally."""
    key = "conversion"
    if key not in _conversion_pipeline_cache:
        _conversion_pipeline_cache[key] = _build_conversion_pipeline(cfg)
    return _conversion_pipeline_cache[key]


def _get_ingestion_pipeline(tenant_id: str, cfg: Settings) -> Pipeline:
    """
    Ingestion pipeline is per-tenant (separate Qdrant collection per tenant).

    Thread-safe: per-tenant threading.Lock prevents concurrent first-time builds
    for the same tenant from producing duplicate pipelines. run_ingestion is called
    from ThreadPoolExecutor threads so threading.Lock (not asyncio.Lock) is used.
    """
    # Double-checked locking: fast path skips lock acquisition when already cached.
    if tenant_id in _ingestion_pipeline_cache:
        return _ingestion_pipeline_cache[tenant_id]

    with _pipeline_locks_guard:
        if tenant_id not in _pipeline_locks:
            _pipeline_locks[tenant_id] = threading.Lock()
    lock = _pipeline_locks[tenant_id]

    with lock:
        if tenant_id not in _ingestion_pipeline_cache:
            _ingestion_pipeline_cache[tenant_id] = _build_ingestion_pipeline(tenant_id, cfg)
    return _ingestion_pipeline_cache[tenant_id]


def _build_pdf_ingestion_pipeline(tenant_id: str, cfg: Settings) -> Pipeline:
    """
    Ingestion pipeline for pre-chunked PDF shard documents.

    Skips TokenAwareSplitter — chunks come from docling's HybridChunker which already
    produces appropriately-sized segments. Applies: MetadataEnricher → BM25 sparse embed
    → dense embed → Qdrant write.
    """
    from haystack.components.embedders.openai_document_embedder import OpenAIDocumentEmbedder
    from haystack.utils import Secret
    from haystack_integrations.components.embedders.fastembed import FastembedSparseDocumentEmbedder

    document_store = get_document_store(tenant_id, cfg)

    pipeline = Pipeline()
    pipeline.add_component("enricher", MetadataEnricher())
    pipeline.add_component("identity", ChunkIdentity())
    pipeline.add_component(
        "sparse_embedder",
        FastembedSparseDocumentEmbedder(model="Qdrant/bm25"),
    )
    pipeline.add_component(
        "embedder",
        OpenAIDocumentEmbedder(
            model=cfg.llm_embed_model,
            api_base_url=cfg.llm_embed_url,
            api_key=Secret.from_token(cfg.llm_api_key),
        ),
    )
    pipeline.add_component(
        "writer",
        DocumentWriter(
            document_store=document_store,
            policy=DuplicatePolicy.OVERWRITE,
        ),
    )

    pipeline.connect("enricher.documents", "identity.documents")
    pipeline.connect("identity.documents", "sparse_embedder.documents")
    pipeline.connect("sparse_embedder.documents", "embedder.documents")
    pipeline.connect("embedder.documents", "writer.documents")

    logger.info("Built PDF shard ingestion pipeline for tenant=%s", tenant_id)
    return pipeline


def _get_pdf_ingestion_pipeline(tenant_id: str, cfg: Settings) -> Pipeline:
    """PDF shard pipeline — no splitter. Thread-safe, per-tenant cached."""
    if tenant_id in _pdf_ingestion_pipeline_cache:
        return _pdf_ingestion_pipeline_cache[tenant_id]

    with _pipeline_locks_guard:
        if tenant_id not in _pipeline_locks:
            _pipeline_locks[tenant_id] = threading.Lock()
    lock = _pipeline_locks[tenant_id]

    with lock:
        if tenant_id not in _pdf_ingestion_pipeline_cache:
            _pdf_ingestion_pipeline_cache[tenant_id] = _build_pdf_ingestion_pipeline(tenant_id, cfg)
    return _pdf_ingestion_pipeline_cache[tenant_id]


def invalidate_pipeline_cache(tenant_id: str) -> None:
    _ingestion_pipeline_cache.pop(tenant_id, None)
    _pdf_ingestion_pipeline_cache.pop(tenant_id, None)


# ---------------------------------------------------------------------------
# Checkpoints of sharded PDF runs, kept by document-service
# ---------------------------------------------------------------------------
#
# A run whose instance stopped is delivered again (to this or another instance) and continues
# after its last saved shard. A checkpoint is the run's own: another run of the document starts
# at page one. document-service removes it when the document completes or fails. A checkpoint
# is an optimisation: when it cannot be read or saved the run goes on, at worst writing pages
# again under the same chunk ids.


def _load_checkpoint(
    client: DocumentServiceClient,
    document_id: str,
    tenant_id: str,
    attempt_id: str,
    total_pages: int,
) -> IngestCheckpoint | None:
    """The run's checkpoint, or None to start at page one. SupersededRunError propagates."""
    from .document_client import SupersededRunError

    try:
        checkpoint = client.load_checkpoint(document_id, tenant_id, attempt_id)
    except SupersededRunError:
        raise
    except (httpx.HTTPError, ValueError, KeyError, TypeError) as e:
        logger.warning(
            "Checkpoint of run %s of document %s not readable, starting at page 1: %s",
            attempt_id, document_id, e,
        )
        return None
    if checkpoint is not None and checkpoint.total_pages != total_pages:
        # The same run reads the same object; a different page count means the probe changed.
        logger.warning(
            "Checkpoint of run %s of document %s is for %d pages, the file has %d: "
            "starting at page 1",
            attempt_id, document_id, checkpoint.total_pages, total_pages,
        )
        return None
    return checkpoint


def _save_checkpoint(
    client: DocumentServiceClient, document_id: str, tenant_id: str, attempt_id: str,
    checkpoint: IngestCheckpoint,
) -> None:
    """Records the run's progress; a failure is logged and the next shard saves again."""
    from .document_client import SupersededRunError

    try:
        client.save_checkpoint(document_id, tenant_id, attempt_id, checkpoint)
    except SupersededRunError:
        raise
    except httpx.HTTPError as e:
        logger.warning(
            "Checkpoint of run %s of document %s at page %d/%d not saved: %s",
            attempt_id, document_id, checkpoint.last_completed_page + 1, checkpoint.total_pages, e,
        )
        return
    logger.debug(
        "Checkpoint: document_id=%s page=%d/%d chunks_so_far=%d",
        document_id,
        checkpoint.last_completed_page + 1,
        checkpoint.total_pages,
        checkpoint.chunk_count,
    )


def chunk_id(document_id: str, attempt_id: str, index: int) -> str:
    """The id of chunk [index] of one run of a document: of its row and, through Haystack, of its point."""
    raw = hashlib.sha256(f"{document_id}:{attempt_id}:{index}".encode()).digest()[:16]
    return str(uuid.UUID(bytes=raw))


def _publish_progress_sync(
    document_id: str,
    tenant_id: str,
    filename: str,
    current_page: int,
    total_pages: int,
    stage: str,
    cfg: Settings,
) -> None:
    """
    Publish a shard-level progress event to documents.progress (synchronous).

    Runs inside the ProcessPoolExecutor subprocess, so uses the synchronous
    redis-py client rather than the async one. Non-fatal if Redis is unavailable.
    """
    import json as _json
    try:
        import redis as _redis
        from docintel_common.messaging import DEFAULT_MAXLEN, TOPIC_DOCUMENTS_PROGRESS
        r = _redis.Redis(
            host=cfg.redis_host,
            port=cfg.redis_port,
            password=cfg.redis_password or None,
            decode_responses=True,
        )
        payload = _json.dumps({
            "documentId":  document_id,
            "tenantId":    tenant_id,
            "filename":    filename,
            "currentPage": current_page,
            "totalPages":  total_pages,
            "stage":       stage,
        })
        # Raw client (this runs in a worker thread), same bound as RedisStreamBus.publish.
        r.xadd(
            TOPIC_DOCUMENTS_PROGRESS, {"payload": payload},
            maxlen=DEFAULT_MAXLEN[TOPIC_DOCUMENTS_PROGRESS], approximate=True,
        )
        r.close()
    except Exception as e:
        logger.debug("Progress publish failed (non-fatal): %s", e)


# ---------------------------------------------------------------------------
# Shared helpers
# ---------------------------------------------------------------------------

def escalated_page_text(vlm_text: str, tesseract_text: str, page: int) -> tuple[str, str]:
    """
    The text of a page escalated from Tesseract to the VLM, and its extraction path.

    The VLM's text when it gave any. When it gave none (model unavailable, a refusal, an empty
    answer), Tesseract's text is kept, whatever the reason the page was escalated: imperfect text
    is retrievable, a dropped page is not. Dropping it lost a scanned table that Tesseract had read
    at confidence 94, escalated only because its numbers are not dictionary words. The path
    "tesseract_fallback" tells these pages apart in the index.
    """
    if vlm_text.strip():
        return vlm_text, "vlm"
    if tesseract_text.strip():
        logger.warning("Page %d: the VLM gave no text; kept the Tesseract text", page)
    return tesseract_text, "tesseract_fallback"


def _classify_domain(sample_text: str, filename: str) -> str:
    try:
        clf = get_domain_classifier()
        clf_result = clf.classify(sample_text)
        logger.info(
            "Auto-classified '%s' as domain='%s' (confidence=%.2f)",
            filename, clf_result.domain, clf_result.confidence,
        )
        return clf_result.domain
    except Exception as e:
        logger.warning("Domain classification failed (non-fatal): %s — using 'general'", e)
        return "general"


# Chunk metadata the pipeline sets while converting (file_path, page_number, dl_meta),
# splitting and extracting, plus chunk_index, which rag-service reads for a citation label.
# With the system and ACL keys of chunk_meta these are the names upload metadata may not use.
_PIPELINE_META_KEYS = frozenset({
    "file_path", "page_number", "dl_meta",
    "split_id", "split_idx_start", "split_idx_end", "bert_token_count", "page", "extraction_path",
    "chunk_index",
})


def chunk_meta(
    *,
    tenant_id: str,
    document_id: str,
    attempt_id: str,
    filename: str,
    domain: str,
    acl: DocumentACL,
    extra_meta: dict | None,
) -> dict:
    """
    The metadata merged into every chunk of a document, attempt_id naming the run that wrote it.

    Upload metadata is free-form and chosen by the uploader, so it only adds keys: one that
    names a system, ACL or pipeline key is dropped. Otherwise an uploader could give chunks
    another document's id (they would survive its deletion and be cited as that document),
    another tenant id or a wider ACL, or a domain other than the one the document row records.
    """
    system = {
        "tenant_id":     tenant_id,
        "document_id":   document_id,
        "attempt_id":    attempt_id,
        "filename":      filename,
        "domain":        domain,
        "document_type": domain,
    }
    owned = {**system, **acl.to_meta()}
    reserved = owned.keys() | _PIPELINE_META_KEYS
    extra = extra_meta or {}
    # A key repeating the value set here anyway (data-loader sends tenant_id and domain) is
    # no conflict and not worth a log line.
    conflicting = sorted(k for k in extra if k in reserved and not (k in owned and extra[k] == owned[k]))
    if conflicting:
        # Names only: the values are the uploader's.
        logger.warning(
            "Upload metadata of document %s uses reserved keys, ignored: %s", document_id, conflicting
        )
    return {**{k: v for k, v in extra.items() if k not in reserved}, **owned}


def _build_chunk_payload(doc: Document, chunk_index: int) -> dict:
    """The chunk row of a Haystack Document that ChunkIdentity has given its id."""
    content = doc.content or ""
    start_char = doc.meta.get("split_idx_start", 0)
    end_char   = doc.meta.get("split_idx_end", start_char + len(content))
    token_count = doc.meta.get("bert_token_count", max(1, len(content.split())))
    return {
        "chunk_id":    doc.id,
        "content":     content,
        "chunk_index": chunk_index,
        "start_char":  start_char,
        "end_char":    end_char,
        "token_count": token_count,
        "metadata":    doc.meta,
    }


# ---------------------------------------------------------------------------
# Public entry point
# ---------------------------------------------------------------------------

def run_ingestion(
    file_paths: list[Path],
    document_id: str,
    tenant_id: str,
    filename: str,
    domain_hint: str = "auto",
    extra_meta: dict | None = None,
    settings: Settings | None = None,
    acl: DocumentACL | None = None,
    *,
    attempt_id: str,
) -> dict:
    """
    Run the full ingestion pipeline with smart PDF routing and sharded processing, as run
    [attempt_id] of the document (attemptId of its documents.ready event): chunk ids, the
    chunks' attempt_id and the checkpoint are that run's own.

    For PDF files:
      1. probe_pdf() → PdfProfile (digital / hybrid / scanned)
      2. Page-range shard loop (DOCLING_SHARD_PAGES pages per iteration)
         Each shard: convert → chunk (HybridChunker) → embed → Qdrant write → PG append
      3. Crash-resume: a checkpoint (document-service) after each shard

    For text/* files:
      Single pass through the existing Haystack conversion + ingestion pipeline.
      Behavior identical to pre-redesign; no sharding overhead for small files.

    Returns:
        {
          "embedded_count": int,
          "chunk_count":    int,
          "domain":         str,
          "collection":     str,
          "chunks":         list[dict]   # only populated for single-shard path
        }
    """
    cfg = settings or get_settings()
    path = file_paths[0]
    is_pdf = path.suffix.lower() in {".pdf"}

    if is_pdf:
        return _run_pdf_sharded(path, document_id, tenant_id, filename, domain_hint, extra_meta, cfg, acl, attempt_id)
    else:
        return _run_text(file_paths, document_id, tenant_id, filename, domain_hint, extra_meta, cfg, acl, attempt_id)


def _run_text(
    file_paths: list[Path],
    document_id: str,
    tenant_id: str,
    filename: str,
    domain_hint: str,
    extra_meta: dict | None,
    cfg: Settings,
    acl: DocumentACL | None,
    attempt_id: str,
) -> dict:
    """Single-pass ingestion for text/* and other non-PDF files (unchanged from pre-redesign)."""
    str_paths = [str(p) for p in file_paths]

    conv_pipeline = _get_conversion_pipeline(cfg)
    conv_result = conv_pipeline.run({"router": {"sources": str_paths}})
    raw_docs: list[Document] = conv_result.get("joiner", {}).get("documents", [])

    if not raw_docs:
        logger.warning("No documents produced by Docling for %s", filename)
        return {"embedded_count": 0, "chunk_count": 0, "domain": "general",
                "collection": f"documents_{tenant_id}", "chunks": []}

    domain = domain_hint
    if domain == "auto":
        sample_text = " ".join((d.content or "") for d in raw_docs[:10])[:5000]
        domain = _classify_domain(sample_text, filename)

    effective_acl = acl or DocumentACL()
    meta_override = chunk_meta(
        tenant_id=tenant_id, document_id=document_id, attempt_id=attempt_id, filename=filename,
        domain=domain, acl=effective_acl, extra_meta=extra_meta,
    )

    ing_pipeline = _get_ingestion_pipeline(tenant_id, cfg)
    ing_result = ing_pipeline.run(
        {
            "enricher": {"documents": raw_docs, "meta_override": meta_override},
            "identity": {"document_id": document_id, "attempt_id": attempt_id},
        },
        include_outputs_from={"embedder"},
    )

    written_docs: int = ing_result.get("writer", {}).get("documents_written", 0)
    embedded_docs: list[Document] = ing_result.get("embedder", {}).get("documents", [])

    chunks = [_build_chunk_payload(doc, i) for i, doc in enumerate(embedded_docs)]

    return {
        "embedded_count": written_docs,
        "chunk_count":    len(chunks),
        "domain":         domain,
        "collection":     f"documents_{tenant_id}",
        "chunks":         chunks,
    }


def _run_pdf_sharded(
    path: Path,
    document_id: str,
    tenant_id: str,
    filename: str,
    domain_hint: str,
    extra_meta: dict | None,
    cfg: Settings,
    acl: DocumentACL | None,
    attempt_id: str,
) -> dict:
    """
    Memory-bounded, crash-resumable PDF ingestion via page_range sharding.

    Each shard converts DOCLING_SHARD_PAGES pages, chunks with HybridChunker,
    embeds in batches, writes to Qdrant, appends to PG, and saves a checkpoint.
    Memory from the previous shard is explicitly released before the next.
    """
    from .pdf_probe import probe_pdf
    from .document_client import ChunkPayload, DocumentServiceClient, IngestCheckpoint

    profile = probe_pdf(path)
    total_pages = profile.page_count
    shard_size  = cfg.docling_shard_pages

    if total_pages == 0:
        raise ValueError(
            f"PDF probe returned 0 pages for '{filename}' — file may be corrupted or unreadable by pypdfium2. "
            "Re-upload the document."
        )

    logger.info(
        "PDF sharded ingestion: document_id=%s file=%s pages=%d strategy=%s shard_size=%d",
        document_id, filename, total_pages, profile.strategy, shard_size,
    )

    doc_client  = DocumentServiceClient()

    # Continue after the run's last saved shard, if an earlier delivery of it got that far.
    checkpoint     = _load_checkpoint(doc_client, document_id, tenant_id, attempt_id, total_pages)
    start_page     = (checkpoint.last_completed_page + 1) if checkpoint else 0
    chunk_offset   = checkpoint.chunk_count if checkpoint else 0
    total_chunks   = chunk_offset
    if domain_hint != "auto":
        domain, domain_decided = domain_hint, True
    elif checkpoint is not None and checkpoint.domain:
        # The pages left are labelled as the pages written were.
        domain, domain_decided = checkpoint.domain, True
    else:
        domain, domain_decided = "general", False
    if checkpoint is not None:
        logger.info(
            "Resuming run %s of document %s at page %d/%d with %d chunks written, domain=%s",
            attempt_id, document_id, start_page + 1, total_pages, chunk_offset, domain,
        )

    converter   = _build_raw_docling_converter(cfg, profile)
    ing_pipeline = _get_pdf_ingestion_pipeline(tenant_id, cfg)
    effective_acl = acl or DocumentACL()

    try:
        from docling.chunking import HybridChunker
        chunker = HybridChunker()
    except ImportError:
        logger.warning("HybridChunker not available — falling back to text path for PDF")
        return _run_text([path], document_id, tenant_id, filename, domain_hint, extra_meta, cfg, acl, attempt_id)

    rows_sent = False

    def append_rows(chunk_payloads: list) -> None:
        """
        One shard's rows. document-service removes the rows of other runs on every write and
        refuses the call (SupersededRunError) once the document no longer waits for this run.
        """
        nonlocal rows_sent
        doc_client.append_chunks(document_id, tenant_id, attempt_id, chunk_payloads)
        rows_sent = True

    use_page_routing = cfg.ingestion_use_page_routing

    if use_page_routing:
        import asyncio
        from docintel_common.model_profile_resolver import ModelProfileResolver
        from .active_model_resolver import resolve_active_vlm_model
        from .page_router import ExtractionPath, initial_path, should_escalate_to_vlm
        from .pdf_probe import probe_pages
        from .extractors.digital import extract_digital
        from .extractors.layout import extract_layout
        from .extractors.ocr_tesseract import extract_tesseract
        from .extractors.vlm import VlmAvailability, VlmSamplingParams, extract_vlm
        vlm_semaphore = asyncio.Semaphore(cfg.vlm_max_concurrency)
        vlm_availability = VlmAvailability(cfg.vlm_busy_wait_s)  # shared by the document's pages

        # Resolve the **active VLM model id** for this tenant: platform override
        # → tenant pref → env fallback. Done per-document (not cached) so a
        # platform/tenant admin who just changed the VLM model in the UI sees
        # the new model used on the very next upload.
        active_vlm_model = resolve_active_vlm_model(
            cfg.postgres_url, tenant_id, cfg.llm_vlm_model
        )
        # Resolve VLM sampling params for that model. Resolver caches per
        # (model, tenant) for TTL, so subsequent docs skip the DB hit.
        # Fail-open: PG unreachable → resolver falls through to qwen2.5-vl builtin.
        _profile_resolver = ModelProfileResolver(postgres_url=cfg.postgres_url)
        _resolved = _profile_resolver.resolve_sync(active_vlm_model, tenant_id)
        vlm_sampling = VlmSamplingParams(
            temperature=_resolved.temperature,
            top_p=_resolved.top_p,
            max_tokens=_resolved.max_tokens,
            frequency_penalty=_resolved.frequency_penalty,
            presence_penalty=_resolved.presence_penalty,
            repetition_penalty=_resolved.repetition_penalty,
            top_k=_resolved.top_k,
            min_p=_resolved.min_p,
        )
        logger.info(
            "PDF sharded ingestion: per-page router (document_id=%s) "
            "active_vlm=%s (env_default=%s) sampling: temp=%s top_p=%s "
            "freq_pen=%s rep_pen=%s max_tok=%s",
            document_id, active_vlm_model, cfg.llm_vlm_model,
            vlm_sampling.temperature, vlm_sampling.top_p,
            vlm_sampling.frequency_penalty, vlm_sampling.repetition_penalty,
            vlm_sampling.max_tokens,
        )

    meta_override: dict | None = None
    while start_page < total_pages:
        end_page   = min(start_page + shard_size - 1, total_pages - 1)
        # Docling page_range is 1-based inclusive [start, end]
        page_range = (start_page + 1, end_page + 1)

        logger.info(
            "PDF shard: document_id=%s pages=%d-%d/%d",
            document_id, start_page + 1, end_page + 1, total_pages,
        )

        _publish_progress_sync(
            document_id, tenant_id, filename,
            current_page=start_page + 1,
            total_pages=total_pages,
            stage=f"Converting pages {start_page + 1}-{end_page + 1}/{total_pages}",
            cfg=cfg,
        )

        if use_page_routing:
            # ── Per-page router path ──────────────────────────────────────────
            page_profiles = probe_pages(path, page_range=(start_page, end_page))
            shard_docs: list[Document] = []

            for pp in page_profiles:
                path_choice = initial_path(pp)
                extraction_path_label = path_choice.value

                if path_choice == ExtractionPath.DIGITAL:
                    text = extract_digital(path, pp.page_index)
                    if not text:
                        # fallback to layout
                        text = extract_layout(path, pp.page_index, cfg.docling_artifacts_path)
                        extraction_path_label = "layout_fallback"

                elif path_choice == ExtractionPath.LAYOUT:
                    text = extract_layout(path, pp.page_index, cfg.docling_artifacts_path)

                elif path_choice == ExtractionPath.TESSERACT:
                    text, conf, wv_ratio, noise = extract_tesseract(
                        path, pp.page_index, cfg.vlm_render_dpi
                    )
                    escalate, reason = should_escalate_to_vlm(
                        conf,
                        word_validity_ratio=wv_ratio,
                        noise_markers=noise,
                        has_table=pp.has_table_hint,
                        has_math=pp.has_math_hint,
                    )
                    logger.info(
                        "Page %d: tesseract conf=%.0f word_ratio=%.2f noise=%d → %s (%s)",
                        pp.page_index + 1, conf, wv_ratio, noise,
                        "VLM" if escalate else "tesseract", reason,
                    )
                    if escalate:
                        loop = asyncio.new_event_loop()
                        try:
                            vlm_text = loop.run_until_complete(
                                extract_vlm(
                                    path, pp.page_index,
                                    cfg.llm_vlm_url, active_vlm_model,
                                    vlm_semaphore,
                                    dpi=cfg.vlm_render_dpi,
                                    sampling=vlm_sampling,
                                    availability=vlm_availability,
                                )
                            )
                        finally:
                            loop.close()
                        text, extraction_path_label = escalated_page_text(vlm_text, text, pp.page_index + 1)
                    else:
                        extraction_path_label = "tesseract"

                else:
                    text = extract_layout(path, pp.page_index, cfg.docling_artifacts_path)

                if not text.strip():
                    continue

                shard_docs.append(Document(
                    content=text,
                    meta={
                        "split_id":         chunk_offset + len(shard_docs),
                        "split_idx_start":  0,
                        "split_idx_end":    len(text),
                        "bert_token_count": max(1, len(text.split())),
                        "page":             pp.page_index + 1,
                        "extraction_path":  extraction_path_label,
                    },
                ))

            # Domain classify from first shard's text concatenation
            if not domain_decided and shard_docs:
                sample_text = " ".join(d.content or "" for d in shard_docs[:5])[:5000]
                domain = _classify_domain(sample_text, filename)
                domain_decided = True

        else:
            # ── Existing Docling shard path (flag=False) ──────────────────────
            try:
                result = converter.convert(path, page_range=page_range)
            except Exception as e:
                logger.error(
                    "Docling conversion failed for shard pages=%d-%d of %s: %s",
                    start_page, end_page, document_id, e,
                )
                raise

            if not domain_decided:
                sample_text = result.document.export_to_markdown()[:5000]
                domain = _classify_domain(sample_text, filename)
                domain_decided = True

            shard_docs = []
            for raw_chunk in chunker.chunk(dl_doc=result.document):
                try:
                    text = chunker.serialize(raw_chunk)
                except Exception:
                    text = str(raw_chunk.text or "")
                if not text.strip():
                    continue
                shard_docs.append(Document(
                    content=text,
                    meta={
                        "split_id":         chunk_offset + len(shard_docs),
                        "split_idx_start":  0,
                        "split_idx_end":    len(text),
                        "bert_token_count": max(1, len(text.split())),
                    },
                ))

            del result
            gc.collect()

        # Once per document, again only if the first shard decided the domain: the same
        # warning for every shard of a long PDF says nothing new.
        if meta_override is None or meta_override["domain"] != domain:
            meta_override = chunk_meta(
                tenant_id=tenant_id, document_id=document_id, attempt_id=attempt_id, filename=filename,
                domain=domain, acl=effective_acl, extra_meta=extra_meta,
            )

        if shard_docs:
            # Embed + write to Qdrant via the shard ingestion pipeline
            ing_result = ing_pipeline.run(
                {
                    "enricher": {"documents": shard_docs, "meta_override": meta_override},
                    "identity": {"document_id": document_id, "attempt_id": attempt_id, "offset": chunk_offset},
                },
                include_outputs_from={"embedder"},
            )
            embedded_docs: list[Document] = ing_result.get("embedder", {}).get("documents", [])

            # Build PG chunk payloads with globally-unique deterministic IDs
            chunk_payloads = []
            for i, doc in enumerate(embedded_docs):
                global_idx = chunk_offset + i
                content    = doc.content or ""
                chunk_payloads.append(ChunkPayload(
                    chunk_id    = doc.id,
                    chunk_index = global_idx,
                    content     = content,
                    start_char  = 0,
                    end_char    = len(content),
                    token_count = doc.meta.get("bert_token_count", max(1, len(content.split()))),
                    metadata    = doc.meta,
                ))

            append_rows(chunk_payloads)

            chunk_offset += len(chunk_payloads)
            total_chunks  = chunk_offset

            del embedded_docs, shard_docs, chunk_payloads
            gc.collect()

        # The domain is the run's to keep only when it classified it; a hint is given again.
        classified = domain if domain_decided and domain_hint == "auto" else None
        _save_checkpoint(
            doc_client, document_id, tenant_id, attempt_id,
            IngestCheckpoint(end_page, chunk_offset, total_pages, classified),
        )
        start_page  = end_page + 1

    if not rows_sent:
        # Nothing was written in this delivery (no page produced a chunk, or it only finished
        # a resumed run's empty tail): the rows other runs left still have to go.
        append_rows([])
    # The checkpoint stays until document-service records the run's outcome, which removes it:
    # a delivery that stops between here and the outcome continues after the last shard.

    logger.info(
        "PDF sharded ingestion complete: document_id=%s total_chunks=%d domain=%s",
        document_id, total_chunks, domain,
    )

    return {
        "embedded_count": total_chunks,
        "chunk_count":    total_chunks,
        "domain":         domain,
        "collection":     f"documents_{tenant_id}",
        "chunks":         None,  # rows already written shard by shard
    }


