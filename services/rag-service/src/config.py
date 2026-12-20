"""
Service configuration — single source of truth for all env vars.

All model inference runs through an OpenAI-compatible endpoint.
Switch engines by updating LLM_CHAT_URL / LLM_EMBED_URL:
  LMForge (macOS/Apple Silicon):  LLM_CHAT_URL=http://host.docker.internal:11430/v1
                                   LLM_EMBED_URL=http://host.docker.internal:11430/v1
  Ollama (any platform):          LLM_CHAT_URL=http://host.docker.internal:11434/v1
                                   LLM_EMBED_URL=http://host.docker.internal:11434/v1
  vLLM (Linux/NVIDIA):            LLM_CHAT_URL=http://host:8000/v1
                                   LLM_EMBED_URL=http://host:8001/v1  (separate embed instance)
  LM Studio (Windows/macOS):      LLM_CHAT_URL=http://host.docker.internal:1234/v1

Model tiers:
  LLM          → LLM_MODEL            (chat generation, streaming)
  Embeddings   → LLM_EMBED_MODEL      (dense vectors via the engine embed endpoint —
                                       LMForge/Ollama/vLLM)
  Sparse (BM25)→ fastembed local       (no server, CPU, lightweight)
  Reranker     → RERANKER_MODEL        (cross-encoder served by the inference engine at
                                       RERANKER_URL)
  Domain router→ RAG_DOMAIN_ROUTER_MODEL (optional, disabled by default)
"""

from functools import lru_cache

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
        env_ignore_empty=True,  # LLM_TOP_P="" → None, not a parse error
    )

    # ── Qdrant ───────────────────────────────────────────────────────────────
    qdrant_url: str = "http://localhost:6333"
    # Sent with every Qdrant call. The compose stack always sets it (QDRANT_API_KEY);
    # None only suits a Qdrant that runs without a key, such as a local scratch instance.
    qdrant_api_key: str | None = None
    # Must match llm_embed_dim. Update both together when switching embed model.
    qdrant_embedding_dim: int = 1024

    # ── LLM Engine — OpenAI-compatible endpoint ───────────────────────────────
    # Chat completions (generation, streaming, thinking mode)
    llm_chat_url: str = "http://host.docker.internal:11434/v1"  # Ollama default
    # Embeddings — same engine as chat by default; override via LLM_EMBED_URL
    llm_embed_url: str = "http://host.docker.internal:11430/v1"  # LMForge default
    # API key — ignored by local engines; set for hosted APIs (OpenAI, Anthropic, etc.)
    llm_api_key: str = "none"

    # LLM — chat generation and streaming
    llm_model: str = "qwen3.5:4b:6bit"
    llm_fallback_model: str = "phi3:mini"

    # Embeddings — dense vectors (1024-dim for qwen3-embed). Must match qdrant_embedding_dim.
    llm_embed_model: str = "qwen3-embed:0.6b:8bit"
    llm_embed_dim: int = 1024

    # LLM generation sampling parameters — global env-level fallbacks.
    # Resolution order at query time:
    #   tenant DB profile → platform DB profile → built-in code defaults → these values.
    # Override in .env (generated from config/defaults.env) to change the baseline.
    llm_temperature: float = 0.1
    llm_top_p: float | None = None  # LLM_TOP_P="" in defaults.env → use model default
    llm_max_tokens: int = 1024
    llm_frequency_penalty: float = 0.3
    llm_presence_penalty: float = 0.0
    llm_repetition_penalty: float | None = 1.05  # NULL → LMForge oMLX derives from f+p penalty
    llm_top_k: int | None = None
    llm_min_p: float | None = None
    llm_thinking_temperature: float = 0.6
    llm_thinking_top_p: float = 0.95
    llm_thinking_max_tokens: int = 6144
    llm_thinking_frequency_penalty: float = 0.0  # Qwen3 spec: 0 in thinking mode
    llm_thinking_presence_penalty: float = 0.3  # Qwen3 spec
    llm_thinking_repetition_penalty: float = 1.2  # explicit; wins over oMLX derived value
    llm_thinking_top_k: int = 20  # Qwen3 spec
    llm_thinking_min_p: float = 0.0  # Qwen3 spec
    llm_thinking_budget: int = 4096  # LMForge two-call hard cap on reasoning tokens
    llm_stream_thinking: bool = True  # send stream_reasoning_deltas to LMForge
    # HTTP stream timeout (seconds). Haystack/OpenAI client default is 30s which
    # is far too short for thinking mode where the first token may take >60s.
    llm_stream_timeout_s: float = 120.0  # normal mode
    llm_thinking_stream_timeout_s: float = 360.0  # thinking mode (6 min for complex reasoning)
    llm_stream_max_retries: int = 1  # retries for normal mode
    llm_thinking_stream_max_retries: int = 0  # no retry for thinking — already waited long
    # Model for query expansion (G2, off by default). Setup does not install it: pull it
    # before switching expansion on. LMForge serves "qwen3:1.7b:4bit", not "qwen3:1.7b".
    llm_expansion_model: str = "qwen3:1.7b:4bit"

    # ── Conversation context compression ──────────────────────────────────────
    # Anchored iterative summarization — compresses evicted turns into a rolling
    # summary, keeping only the last N messages verbatim for the LLM.
    conversation_summary_threshold: int = 8  # compress when total messages exceed this
    conversation_verbatim_recent: int = 4  # always keep last N messages verbatim

    # ── Reranker — LMForge /v1/rerank (oMLX on Mac; replaces Infinity sidecar) ─
    # Qwen3-Reranker cross-encoder (MLX). 0.6b:8bit = fast on-device default;
    # 4b:8bit is the quality tier. jina/bge are not published in MLX format.
    reranker_model: str = "qwen3-reranker:0.6b:8bit"
    reranker_url: str = "http://host.docker.internal:11430/v1"
    use_reranking: bool = True
    # Bounds on a bad reranker (docs/contracts/reranker.md). reranker_timeout_s
    # is the deadline of one rerank, retries included; it must stay above a
    # healthy call on the slowest supported host: 30 long chunks took 2.4 s on
    # the reference Mac and up to 2 x rag_retriever_top_k chunks are sent.
    reranker_timeout_s: float = Field(default=15.0, gt=0)
    reranker_connect_timeout_s: float = Field(default=2.0, gt=0)
    reranker_max_retries: int = Field(default=1, ge=0, le=3)
    reranker_breaker_failures: int = Field(default=5, ge=1)
    reranker_breaker_open_s: float = Field(default=30.0, gt=0)

    # Dense query embedding: per-attempt timeout and retries of the OpenAI
    # client, which retries timeouts, connection errors, 408, 409, 429 and 5xx
    # with jittered backoff. Worst case about (retries + 1) x timeout.
    llm_embed_timeout_s: float = Field(default=10.0, gt=0)
    llm_embed_max_retries: int = Field(default=1, ge=0, le=5)

    # ── RAG parameters ────────────────────────────────────────────────────────
    rag_retriever_top_k: int = 50
    # Candidates each branch (dense, BM25) of a hybrid query hands to the fusion, so at most
    # twice this many chunks reach the reranker, whatever rag_retriever_top_k is (four times
    # with query expansion, which retrieves twice). More candidates cost reranker time on
    # every query: measure with the retrieval gate first.
    rag_hybrid_prefetch_limit: int = Field(default=10, ge=1)
    rag_reranker_top_k: int = 10
    rag_default_top_k: int = 5
    # Abstention gate on reranker relevance PROBABILITIES (LMForge score_type
    # "probability"; docs/contracts/reranker.md). Applied only when the reranker
    # actually scored the documents — never to fused scores.
    # Calibrated 2026-10-09 (qwen3-reranker:0.6b:8bit, harness seeded corpus,
    # --retrieval-only with the gate off, llama.cpp/Q8 and oMLX/mxfp8):
    # answerable top scores >= 0.79 on both engines, true absences ~0.002-0.16,
    # near-miss questions 0.50-0.97. 0.70 keeps 18/18 answerable on both engines
    # (margin 0.09) and abstains on 9/11. Recalibrate with
    # tests/integration/calibrate_threshold.py when the reranker model,
    # quantisation or LMForge engine changes.
    rag_min_relevance_score: float = 0.70
    # Context floor: once the TOP chunk clears rag_min_relevance_score (the
    # answerability decision, calibrated on top scores), supporting chunks are
    # kept down to this probability. 0.20 is where the former per-chunk gate sat
    # (0.55 on LMForge's old squeezed scale = 0.20 as a probability), so context
    # selection for answerable queries is unchanged. Gating every chunk at the
    # answerability bar stripped supporting clauses from the prompt.
    rag_min_context_score: float = 0.20
    # When no doc passes rag_min_relevance_score, how many top docs to return anyway.
    # 0 = strict (return empty → NO_RELEVANT_DOCUMENTS_RESPONSE).
    # Set to 1 to always return at least one result regardless of score.
    rag_min_score_fallback_topk: int = 0

    # G5 — conditional reranking: skip the LMForge rerank round-trip when the
    # top RRF-fused hybrid score already clears a calibrated confidence margin.
    # rag_rerank_skip_min_score is on the FUSED-SCORE scale, NOT the reranker
    # scale that rag_min_relevance_score above is calibrated on — the two
    # thresholds must never be swapped or compared directly (see the guard
    # comment in pipelines/query.py step 7).
    #
    # OFF BY DEFAULT — calibration evidence (golden-set fused-score sample via
    # the rerank_gate log line, n=29): legitimate abstain-worthy queries reach
    # fused scores up to 0.83, and several genuinely-answerable queries sit as
    # low as 0.50 — the two distributions fully overlap across [0.50, 0.83].
    # No threshold in that band separates them; skipping there measurably
    # regressed abstention-correct (28/31 -> 25/31 at 0.75) by returning
    # unfiltered fused-order docs for queries that should have abstained. Only
    # a narrow band above 0.83 (e.g. >=0.9) showed separation in this small
    # 31-query sample, but with too few queries clearing it (~7%) to justify
    # the risk on unproven statistics. rag_rerank_skip_min_score defaults above
    # the observed max (1.0) so an accidental enable is a no-op until this is
    # recalibrated on a larger production sample. Calibration evidence in the
    # G5 commit message (git log --grep G5); methodology per plan 05 G5.
    rag_rerank_skip_enabled: bool = False
    rag_rerank_skip_min_score: float = 1.01

    rag_cache_similarity_threshold: float = 0.92
    # Typewriter replay for cache hits: chunk the cached response into small
    # TokenEvents to preserve the streaming UX. Set delay_ms=0 for instant replay.
    rag_cache_replay_chunk_chars: int = 24
    rag_cache_replay_chunk_delay_ms: int = 15

    # ── Hybrid search (BM25 sparse via fastembed, always local) ──────────────
    rag_use_hybrid_search: bool = True

    # ── Concurrency ───────────────────────────────────────────────────────────
    # Max concurrent LLM generation tasks across ALL tenants.
    # Local engines (single GPU, serial): 2-4 is optimal.
    # Hosted APIs (OpenAI, Anthropic): 20-50+ (rate-limited server-side by TPM/RPM).
    # vLLM with tensor-parallelism: gpu_count * 4 or higher.
    llm_concurrency_limit: int = 3

    # ── Semantic caching ──────────────────────────────────────────────────────
    use_cache: bool = True

    # ── Domain routing ────────────────────────────────────────────────────────
    rag_use_domain_routing: bool = True
    rag_domain_router_model: str = "MoritzLaurer/deberta-v3-base-zeroshot-v1.1-all-33"
    rag_domain_routing_confidence: float = 0.6

    # ── Follow-up questions ───────────────────────────────────────────────────
    # A question in a conversation is rewritten to stand alone before it is searched for
    # ("What about part-timers?"), by the model that answers it. Measured with the "Follow-ups"
    # golden suites, which is also the reason for the switch.
    rag_rewrite_follow_ups: bool = True
    # Waiting for a free LLM slot included. Past it the question is searched for as typed.
    rag_follow_up_timeout_s: float = Field(default=5.0, gt=0)

    # ── Query expansion (G2, optional, disabled by default pending A/B) ──────
    use_query_expansion: bool = False
    # Hard wall-clock budget for the expansion LLM call. Expansion fails open
    # (falls back to the original query) on timeout — never blocks retrieval.
    rag_query_expansion_timeout_s: float = 2.0

    # ── Langfuse tracing ──────────────────────────────────────────────────────
    langfuse_public_key: str = ""
    langfuse_secret_key: str = ""
    langfuse_host: str = "http://localhost:3000"

    # ── External services ─────────────────────────────────────────────────────
    document_service_url: str = "http://document-service:8081"
    postgres_url: str = "postgresql://docintel:docintel_secret@postgres:5432/docintel"

    # ── OPA ───────────────────────────────────────────────────────────────────
    opa_url: str = "http://opa:8181"

    # ── Redis Streams (A7 — query telemetry producer, replaces HTTP POST to
    # analytics-service; see docintel_common.messaging.TOPIC_ANALYTICS_QUERY) ──
    redis_host: str = "redis"
    redis_port: int = 6379
    redis_password: str | None = None

    # ── Inter-service auth ────────────────────────────────────────────────────
    # The services this one accepts calls from and their public keys:
    # `issuer=key[,key];issuer=key` (base64 SPKI DER, EC P-256). Empty: no service may call.
    internal_service_public_keys: str = ""
    # Public keys the gateway's X-Internal-Identity token is verified with: comma-separated
    # base64 SPKI DER, EC P-256. Required; the service does not start without a usable key.
    internal_identity_public_keys: str = ""

    # ── Service metadata ──────────────────────────────────────────────────────
    service_version: str = "0.1.0"

    # ── Derived properties ────────────────────────────────────────────────────

    @property
    def langfuse_enabled(self) -> bool:
        return bool(self.langfuse_public_key and self.langfuse_secret_key)


@lru_cache
def get_settings() -> Settings:
    return Settings()
