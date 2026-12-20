#!/usr/bin/env bats
# ==============================================================================
# test_qdrant_lib.bats — scripts/lib/qdrant.sh: where the API key comes from and
# how it reaches curl. A stub curl records its arguments and stdin. No Docker.
# ==============================================================================

REPO_ROOT="$(cd "$(dirname "$BATS_TEST_FILENAME")/../.." && pwd)"

setup() {
    export PROJECT_DIR="$(mktemp -d)"
    STUB_DIR="$(mktemp -d)"
    cat > "$STUB_DIR/curl" <<'STUB'
#!/bin/bash
printf '%s\n' "$@" > "$CURL_ARGS_FILE"
cat > "$CURL_STDIN_FILE"
STUB
    chmod +x "$STUB_DIR/curl"
    export CURL_ARGS_FILE="$STUB_DIR/args" CURL_STDIN_FILE="$STUB_DIR/stdin"
    PATH="$STUB_DIR:$PATH"
    unset QDRANT_API_KEY _QDRANT_LIB_LOADED
    # shellcheck source=../../scripts/lib/qdrant.sh
    source "$REPO_ROOT/scripts/lib/qdrant.sh"
}

teardown() {
    rm -rf "$PROJECT_DIR" "$STUB_DIR"
}

@test "the key comes from the environment when it is set there" {
    echo "QDRANT_API_KEY=from-file" > "$PROJECT_DIR/.env"
    QDRANT_API_KEY=from-env run qdrant_api_key
    [ "$status" -eq 0 ]
    [ "$output" = "from-env" ]
}

@test "the key comes from .env when the environment has none" {
    printf 'POSTGRES_PASSWORD=x\nQDRANT_API_KEY=from-file\n' > "$PROJECT_DIR/.env"
    run qdrant_api_key
    [ "$status" -eq 0 ]
    [ "$output" = "from-file" ]
}

@test "a missing key fails and names the setup scripts" {
    echo "QDRANT_API_KEY=" > "$PROJECT_DIR/.env"
    run qdrant_api_key
    [ "$status" -eq 1 ]
    [[ "$output" == *"QDRANT_API_KEY is missing"* ]] || false
    [[ "$output" == *"setup.sh"* ]] || false
}

@test "qdrant_curl hands the key to curl on stdin and never as an argument" {
    QDRANT_API_KEY=s3cr3t-key qdrant_curl -sf "http://localhost:6333/collections"

    [ "$(cat "$CURL_STDIN_FILE")" = 'header = "api-key: s3cr3t-key"' ]
    # A bare `! cmd` cannot fail a bats test; `run` + status can.
    run grep -c "s3cr3t-key" "$CURL_ARGS_FILE"
    [ "$output" = "0" ]
    grep -qx -- "-K" "$CURL_ARGS_FILE"
    grep -qx -- "http://localhost:6333/collections" "$CURL_ARGS_FILE"
}

@test "qdrant_curl does not call curl without a key" {
    run qdrant_curl -sf "http://localhost:6333/collections"
    [ "$status" -eq 1 ]
    [ ! -e "$CURL_ARGS_FILE" ]
}

# ---- upgrade path ------------------------------------------------------------

@test "storage four minors behind passes through one release of every minor" {
    run qdrant_upgrade_steps v1.16.3 v1.20.4
    [ "$status" -eq 0 ]
    [ "$output" = "$(printf 'v1.17.1\nv1.18.3\nv1.19.2\nv1.20.4')" ]
}

@test "storage one minor behind goes straight to the target" {
    run qdrant_upgrade_steps v1.19.0 v1.20.4
    [ "$status" -eq 0 ]
    [ "$output" = "v1.20.4" ]
}

@test "a patch release of the same minor needs no steps" {
    run qdrant_upgrade_steps v1.20.1 v1.20.4
    [ "$status" -eq 0 ]
    [ -z "$output" ]
}

@test "storage newer than the target needs no steps" {
    run qdrant_upgrade_steps v1.21.0 v1.20.4
    [ "$status" -eq 0 ]
    [ -z "$output" ]
}

@test "storage older than the first listed release has no known path" {
    run qdrant_upgrade_steps v1.12.4 v1.20.4
    [ "$status" -eq 1 ]
    [[ "$output" == *"no upgrade path"* ]] || false
}

@test "a tag that is not a version is refused" {
    run qdrant_upgrade_steps latest v1.20.4
    [ "$status" -eq 1 ]
    [[ "$output" == *"not a Qdrant version tag"* ]] || false
}

@test "the last listed release is the one docker-compose.yml pins" {
    pinned=$(grep -E '^[[:space:]]+image: qdrant/qdrant:' "$REPO_ROOT/docker-compose.yml" | sed 's/.*qdrant\/qdrant://' | sort -u)
    [ "${QDRANT_RELEASES##* }" = "$pinned" ]
}

@test "the listed releases leave out no minor" {
    previous=""
    for release in $QDRANT_RELEASES; do
        minor=$(qdrant_minor "$release")
        if [ -n "$previous" ]; then
            [ "$minor" -eq $((previous + 1)) ]
        fi
        previous="$minor"
    done
}

@test "a version with letters in it is not a version" {
    run qdrant_minor v1.2a.3
    [ "$status" -eq 1 ]
}
