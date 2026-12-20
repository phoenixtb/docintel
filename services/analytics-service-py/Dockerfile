FROM python:3.14-slim

WORKDIR /app

# uv installs the locked dependencies and the docintel-common path dependency.
COPY --from=ghcr.io/astral-sh/uv:0.12.22 /uv /usr/local/bin/uv

# The base image's pip is never used (uv installs everything), so it is taken out: one
# tool less at run time, and no bundled copies of its own dependencies for a scanner to find.
RUN uv pip uninstall --system pip

# This service takes only the `otel` extra of docintel-common, so its lock (and image)
# carries no torch/transformers/psycopg2.

# ── Layer 2: locked service deps (reruns only when pyproject.toml / uv.lock change) ─
# Versions come from uv.lock, never from a fresh resolve — see
# scripts/docker/install-locked-deps.sh. The lib's pyproject.toml is enough for
# uv to validate the path dependency recorded in the lock.
COPY scripts/docker/install-locked-deps.sh /usr/local/bin/install-locked-deps
COPY services/analytics-service-py/pyproject.toml services/analytics-service-py/uv.lock /build/services/analytics-service-py/
COPY lib/docintel-common/pyproject.toml /build/lib/docintel-common/
RUN --mount=type=cache,target=/root/.cache/uv \
    install-locked-deps /build/services/analytics-service-py

# ── Layer 2b: local common lib (its own deps are already pinned above) ─────────
COPY lib/docintel-common/ /app/lib/docintel-common/
RUN uv pip install --system --no-deps /app/lib/docintel-common/ \
    && uv pip check --system

# ── Layer 3: actual source ────────────────────────────────────────────────────
COPY services/analytics-service-py/src/ ./src/

RUN useradd -r -u 1001 -g root appuser
USER 1001

EXPOSE 8001

# Idle connections outlive those of every caller (the gateway gives one up after 30 s): a
# server that closes first loses the request that is being sent at that moment.
CMD ["uvicorn", "src.main:app", "--host", "0.0.0.0", "--port", "8001", "--timeout-keep-alive", "75"]
