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

# The last release of every Qdrant minor since the oldest one this repository has pinned.
# Qdrant reads the storage of the previous minor only, so an existing volume has to pass
# through each of them in turn. The last entry is the version docker-compose.yml pins
# (tests/scripts/test_qdrant_lib.bats checks it, and that no minor is left out); add a
# minor here when the pin moves to it.
QDRANT_RELEASES="v1.16.3 v1.17.1 v1.18.3 v1.19.2 v1.20.4"

# qdrant_minor <vX.Y.Z> — echoes Y; returns 1 for anything that is not a 1.x version tag.
qdrant_minor() {
    if [[ "$1" =~ ^v1\.([0-9]+)\.[0-9]+$ ]]; then
        printf '%s' "${BASH_REMATCH[1]}"
    else
        return 1
    fi
}

# qdrant_upgrade_steps <from> <to> — echoes, one a line, the versions storage written by
# <from> has to be started with to reach <to>: one release of every minor after <from>'s,
# up to <to>'s, ending with <to> itself. Nothing when <from> is already on <to>'s minor
# or a later one. Returns 1 when either version is not a 1.x tag or <from> is older than
# the first release listed (no known path).
qdrant_upgrade_steps() {
    local from_minor to_minor first_minor release minor
    from_minor=$(qdrant_minor "$1") || { echo "not a Qdrant version tag: $1" >&2; return 1; }
    to_minor=$(qdrant_minor "$2") || { echo "not a Qdrant version tag: $2" >&2; return 1; }
    first_minor=$(qdrant_minor "${QDRANT_RELEASES%% *}")
    if [ "$from_minor" -ge "$to_minor" ]; then
        return 0
    fi
    if [ "$from_minor" -lt "$first_minor" ]; then
        echo "no upgrade path is listed from $1 (older than ${QDRANT_RELEASES%% *})" >&2
        return 1
    fi
    for release in $QDRANT_RELEASES; do
        minor=$(qdrant_minor "$release")
        if [ "$minor" -gt "$from_minor" ] && [ "$minor" -lt "$to_minor" ]; then
            echo "$release"
        fi
    done
    echo "$2"
}
