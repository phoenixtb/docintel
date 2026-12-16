#!/bin/bash
# scripts/lib/qdrant.sh
# ==============================================================================
# Host-side calls to Qdrant's REST API. Qdrant refuses every request without its
# API key except /healthz, /livez and /readyz, so the scripts that list, create
# or snapshot collections go through qdrant_curl.
#
# Source from a script that sets PROJECT_DIR. bash 3.2 compatible.
# ==============================================================================

[ -n "${_QDRANT_LIB_LOADED:-}" ] && return 0
_QDRANT_LIB_LOADED=1

# Echoes the API key: QDRANT_API_KEY from the environment, else from .env. Returns 1
# with a message on stderr when neither holds one.
qdrant_api_key() {
    local key="${QDRANT_API_KEY:-}"
    if [ -z "$key" ] && [ -f "$PROJECT_DIR/.env" ]; then
        key=$(grep -E '^QDRANT_API_KEY=' "$PROJECT_DIR/.env" | head -1 | cut -d= -f2-)
    fi
    if [ -z "$key" ]; then
        echo "QDRANT_API_KEY is missing from .env, run ./scripts/setup-lmforge.sh or ./scripts/setup.sh" >&2
        return 1
    fi
    printf '%s' "$key"
}

# qdrant_curl <curl arguments…> — curl with the api-key header. The header reaches curl
# as a config on stdin (-K -), never as an argument, so the key is not in the process
# list. A request body therefore has to come from -d or a file, not from stdin.
qdrant_curl() {
    local key
    key=$(qdrant_api_key) || return 1
    printf 'header = "api-key: %s"\n' "$key" | curl -K - "$@"
}
