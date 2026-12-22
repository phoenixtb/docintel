# Two stages: the builder installs (compiler, git, uv) and bakes the models; the runtime stage
# copies /usr/local and /opt/models and nothing else.
FROM python:3.14-slim AS builder

WORKDIR /app

# Hardware profile build arguments.
# TORCH_INDEX selects the PyTorch wheel channel (cpu / cu126 / cu128 / cu129 / cu130).
# Default is CPU-only — keeps images ~3.4 GB lighter on hosts without GPU.
# scripts/build.sh sets this automatically based on detected hardware.
ARG TORCH_INDEX=https://download.pytorch.org/whl/cpu
ARG TORCH_VERSION=2.11.0+cpu

# Pull uv binary — 10-100x faster than pip
COPY --from=ghcr.io/astral-sh/uv:0.12.22 /uv /usr/local/bin/uv

# The base image's pip is never used (uv installs everything), so it is taken out: one
# tool less at run time, and no bundled copies of its own dependencies for a scanner to find.
RUN uv pip uninstall --system pip

RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential \
    git \
    && rm -rf /var/lib/apt/lists/*

# ── Layer 1: pre-install the torch family from the hardware-specific index ────
# MUST run before docintel-common and project deps: those depend on torch, and
# if installed first they pull the CUDA-bundled PyPI torch (~5 GB of nvidia-*
# wheels). Pinning torch here first means everything downstream finds it already
# satisfied. torchvision is pulled transitively by docling — pin it to the SAME
# wheel channel so their compiled ABIs match (otherwise: "operator
# torchvision::nms does not exist"). torchvision is left unpinned; uv resolves
# the build matching torch from the same index. --extra-index-url pypi lets all
# other packages resolve from PyPI normally.
RUN --mount=type=cache,target=/root/.cache/uv \
    uv pip install --system \
        --index-strategy unsafe-best-match \
        --index-url "${TORCH_INDEX}" \
        --extra-index-url https://pypi.org/simple \
        "torch==${TORCH_VERSION}" torchvision

# ── Layer 2: locked service deps (reruns only when pyproject.toml / uv.lock change) ─
# Versions come from uv.lock, never from a fresh resolve — see
# scripts/docker/install-locked-deps.sh. The lib's pyproject.toml is enough for
# uv to validate the path dependency recorded in the lock.
COPY scripts/docker/install-locked-deps.sh /usr/local/bin/install-locked-deps
COPY services/ingestion-service/pyproject.toml services/ingestion-service/uv.lock /build/services/ingestion-service/
COPY lib/docintel-common/pyproject.toml /build/lib/docintel-common/
RUN --mount=type=cache,target=/root/.cache/uv \
    install-locked-deps /build/services/ingestion-service

# ── Layer 2b: local common lib (its own deps are already pinned above) ─────────
COPY lib/docintel-common/ /app/lib/docintel-common/
RUN uv pip install --system --no-deps /app/lib/docintel-common/ \
    && uv pip check --system

# ── Layer 3: models, at pinned revisions (docker/bake_models.py) ──────────────
# Everything the service loads, so that it runs offline (HF_HUB_OFFLINE below). Root-owned and
# read-only to the service user: nothing at run time can replace a model.
COPY services/ingestion-service/docker/bake_models.py /build/bake_models.py
RUN python3 /build/bake_models.py /opt/models \
    && docling-tools models download layout tableformer -o /opt/models/docling --quiet \
    && chmod -R a+rX,go-w /opt/models

# Build tools stay in this stage.
RUN rm -f /usr/local/bin/uv /usr/local/bin/uvx /usr/local/bin/install-locked-deps

# ════════════════════════════════════════════════════════════════════════════════
FROM python:3.14-slim

WORKDIR /app

# Shared libraries the wheels load (OpenCV, OpenMP) and Tesseract for OCR; no compiler, git or curl.
RUN apt-get update && apt-get install -y --no-install-recommends \
    libglib2.0-0 \
    libgl1 \
    libgomp1 \
    tesseract-ocr \
    tesseract-ocr-eng \
    && rm -rf /var/lib/apt/lists/* \
    && python3 -m pip uninstall -y pip

COPY --from=builder /usr/local /usr/local
COPY --from=builder /opt/models /opt/models

# Models come from the image only: a missing one fails at load instead of being downloaded.
ENV HF_HUB_OFFLINE=1 \
    TRANSFORMERS_OFFLINE=1 \
    HF_HUB_DISABLE_TELEMETRY=1 \
    DOCLING_ARTIFACTS_PATH=/opt/models/docling \
    SPLITTER_TOKENIZER=/opt/models/bert-base-uncased \
    DOMAIN_CLASSIFIER_MODEL=/opt/models/deberta-v3-base-zeroshot-v1.1-all-33 \
    FASTEMBED_CACHE_PATH=/opt/models/fastembed

# ── Layer 4: actual source (changes here don't bust dep layers above) ─────────
COPY services/ingestion-service/src/ ./src/

RUN useradd -r -u 1001 -g root -m appuser
ENV HOME=/home/appuser
USER 1001

EXPOSE 8001

HEALTHCHECK --interval=30s --timeout=10s --start-period=120s --retries=3 \
    CMD ["python3", "-c", "import urllib.request; urllib.request.urlopen('http://localhost:8001/health', timeout=5)"]

# Idle connections outlive those of every caller (the gateway gives one up after 30 s): a
# server that closes first loses the request that is being sent at that moment.
CMD ["uvicorn", "src.api.main:app", "--host", "0.0.0.0", "--port", "8001", "--timeout-keep-alive", "75"]
