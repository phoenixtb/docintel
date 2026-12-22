# RAG Service Dockerfile
# Python 3.14 with Haystack and LiteLLM

FROM python:3.14-slim

WORKDIR /app

# Pull uv binary — 10-100x faster than pip
COPY --from=ghcr.io/astral-sh/uv:0.12.22 /uv /usr/local/bin/uv

# The base image's pip is never used (uv installs everything), so it is taken out: one
# tool less at run time, and no bundled copies of its own dependencies for a scanner to find.
RUN uv pip uninstall --system pip

RUN apt-get update && apt-get install -y \
    curl \
    build-essential \
    git \
    && rm -rf /var/lib/apt/lists/*

# ── Layer 1: locked service deps (reruns only when pyproject.toml / uv.lock change) ─
# Versions come from uv.lock, never from a fresh resolve — see
# scripts/docker/install-locked-deps.sh. The lib's pyproject.toml is enough for
# uv to validate the path dependency recorded in the lock.
COPY scripts/docker/install-locked-deps.sh /usr/local/bin/install-locked-deps
COPY services/rag-service/pyproject.toml services/rag-service/uv.lock /build/services/rag-service/
COPY lib/docintel-common/pyproject.toml /build/lib/docintel-common/
RUN --mount=type=cache,target=/root/.cache/uv \
    install-locked-deps /build/services/rag-service

# ── Layer 1b: local common lib (its own deps are already pinned above) ─────────
COPY lib/docintel-common/ /app/lib/docintel-common/
RUN uv pip install --system --no-deps /app/lib/docintel-common/ \
    && uv pip check --system

# ── Layer 1c: the BM25 model, at a pinned revision (docker/bake_models.py) ─────
# Root-owned and read-only to the service user; the service runs offline.
COPY services/rag-service/docker/bake_models.py /build/bake_models.py
RUN python3 /build/bake_models.py /opt/models/fastembed && chmod -R a+rX,go-w /opt/models
ENV HF_HUB_OFFLINE=1 \
    HF_HUB_DISABLE_TELEMETRY=1 \
    FASTEMBED_CACHE_PATH=/opt/models/fastembed

# ── Layer 2: actual source (changes here don't bust dep layers above) ─────────
COPY services/rag-service/src/ ./src/

# ── Layer 3: non-root user ────────────────────────────────────────────────────
# -m creates home dir so Haystack/HF libs that write to ~/.config
# don't fail with PermissionError at startup.
# Reranker runs in the Infinity sidecar (no model weights in this image).
RUN useradd -r -u 1001 -g root -m appuser
ENV HOME=/home/appuser
USER 1001

EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=10s --start-period=120s --retries=3 \
    CMD curl -f http://localhost:8000/health || exit 1

# Idle connections outlive those of every caller (the gateway gives one up after 30 s): a
# server that closes first loses the request that is being sent at that moment.
CMD ["uvicorn", "src.api.main:app", "--host", "0.0.0.0", "--port", "8000", "--timeout-keep-alive", "75"]
