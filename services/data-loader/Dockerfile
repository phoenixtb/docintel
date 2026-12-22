FROM python:3.14-slim

WORKDIR /app

# Hardware profile build arguments.
# TORCH_INDEX selects the PyTorch wheel channel (cpu / cu126 / cu128 / cu129 / cu130).
# Default is CPU-only — keeps images ~3.4 GB lighter on hosts without GPU.
# torch is a transitive dependency (datasets → transformers → torch); pre-installing
# the CPU wheel here prevents the CUDA-bundled PyPI default from being pulled.
# scripts/build.sh sets this automatically based on detected hardware.
ARG TORCH_INDEX=https://download.pytorch.org/whl/cpu
ARG TORCH_VERSION=2.11.0+cpu

COPY --from=ghcr.io/astral-sh/uv:0.12.22 /uv /usr/local/bin/uv

# The base image's pip is never used (uv installs everything), so it is taken out: one
# tool less at run time, and no bundled copies of its own dependencies for a scanner to find.
RUN uv pip uninstall --system pip

RUN apt-get update && apt-get install -y curl && rm -rf /var/lib/apt/lists/*

# ── Layer 1: pre-install torch from the hardware-specific wheel index ─────────
# MUST run before docintel-common and project deps: those pull torch transitively
# (datasets → transformers → torch), and if installed first they drag in the
# CUDA-bundled PyPI torch (~5 GB of nvidia-* wheels) that the later pin can't
# remove. Pinning torch here first means everything downstream finds it satisfied.
RUN --mount=type=cache,target=/root/.cache/uv \
    uv pip install --system \
        --index-strategy unsafe-best-match \
        --index-url "${TORCH_INDEX}" \
        --extra-index-url https://pypi.org/simple \
        "torch==${TORCH_VERSION}"

# ── Layer 2: locked service deps (reruns only when pyproject.toml / uv.lock change) ─
# Versions come from uv.lock, never from a fresh resolve — see
# scripts/docker/install-locked-deps.sh. The lib's pyproject.toml is enough for
# uv to validate the path dependency recorded in the lock.
COPY scripts/docker/install-locked-deps.sh /usr/local/bin/install-locked-deps
COPY services/data-loader/pyproject.toml services/data-loader/uv.lock /build/services/data-loader/
COPY lib/docintel-common/pyproject.toml /build/lib/docintel-common/
RUN --mount=type=cache,target=/root/.cache/uv \
    install-locked-deps /build/services/data-loader

# ── Layer 2b: local common lib (its own deps are already pinned above) ─────────
COPY lib/docintel-common/ /app/lib/docintel-common/
RUN uv pip install --system --no-deps /app/lib/docintel-common/ \
    && uv pip check --system

# ── Layer 3: actual source ─────────────────────────────────────────────────────
COPY services/data-loader/src/ ./src/

RUN useradd -r -u 1001 -g root -m appuser

# Datasets it loads, in a volume of its own; a new volume takes this owner and mode.
ENV HF_HOME=/opt/hf-cache
RUN mkdir -p /opt/hf-cache && chown 1001:0 /opt/hf-cache && chmod 0770 /opt/hf-cache
ENV HOME=/home/appuser
USER 1001

EXPOSE 8002

HEALTHCHECK --interval=30s --timeout=10s --start-period=30s --retries=3 \
    CMD curl -f http://localhost:8002/health || exit 1

# Idle connections outlive those of every caller (the gateway gives one up after 30 s): a
# server that closes first loses the request that is being sent at that moment.
CMD ["uvicorn", "src.api.main:app", "--host", "0.0.0.0", "--port", "8002", "--timeout-keep-alive", "75"]
