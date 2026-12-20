#!/usr/bin/env bats
# ==============================================================================
# test_qdrant_storage_guard.bats — config/qdrant/storage-guard.sh, the check that
# compose runs before every start of Qdrant, on a temporary directory in place of
# the volume; and scripts/upgrade-qdrant.sh against a Qdrant that does not answer,
# with stub docker and curl. No Docker.
# ==============================================================================

REPO_ROOT="$(cd "$(dirname "$BATS_TEST_FILENAME")/../.." && pwd)"
GUARD="$REPO_ROOT/config/qdrant/storage-guard.sh"

setup() {
    export QDRANT_STORAGE_DIR="$(mktemp -d)"
    MARKER="$QDRANT_STORAGE_DIR/.docintel-qdrant-version"
}

teardown() {
    rm -rf "$QDRANT_STORAGE_DIR" "${STUB_DIR:-/nonexistent}"
}

with_collections() {
    mkdir -p "$QDRANT_STORAGE_DIR/collections/documents_alpha"
}

@test "an empty volume is allowed and the version is recorded" {
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
    [ "$(cat "$MARKER")" = "v1.20.4" ]
}

@test "collections without a recorded version are refused, and nothing is recorded" {
    with_collections
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 1 ]
    [[ "$output" == *"upgrade-qdrant.sh --from"* ]]
    [ ! -f "$MARKER" ]
}

@test "storage four minors behind is refused and keeps its recorded version" {
    with_collections
    echo v1.16.3 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 1 ]
    [[ "$output" == *"more than one minor version ahead"* ]]
    [ "$(cat "$MARKER")" = "v1.16.3" ]
}

@test "storage one minor behind is allowed and the new version is recorded" {
    with_collections
    echo v1.19.2 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
    [ "$(cat "$MARKER")" = "v1.20.4" ]
}

@test "a patch release of the same minor is allowed" {
    with_collections
    echo v1.20.1 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
    [ "$(cat "$MARKER")" = "v1.20.4" ]
}

@test "an older Qdrant than the one that wrote the storage is refused" {
    with_collections
    echo v1.20.4 > "$MARKER"
    QDRANT_VERSION=v1.19.2 run bash "$GUARD" check
    [ "$status" -eq 1 ]
    [[ "$output" == *"is older and cannot read it"* ]]
    [ "$(cat "$MARKER")" = "v1.20.4" ]
}

@test "a pinned version that is not a version tag is wrong use, not a refusal of the storage" {
    QDRANT_VERSION=latest run bash "$GUARD" check
    [ "$status" -eq 2 ]
    [ ! -f "$MARKER" ]
}

@test "a recorded version that cannot be read is refused" {
    echo garbage > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 1 ]
}

@test "adopt records a version once and never replaces one" {
    with_collections
    run bash "$GUARD" adopt v1.16.3
    [ "$status" -eq 0 ]
    [ "$(bash "$GUARD" show)" = "v1.16.3" ]
    run bash "$GUARD" adopt v1.20.4
    [ "$status" -eq 1 ]
    [ "$(bash "$GUARD" show)" = "v1.16.3" ]
}

@test "adopt refuses what is not a version tag" {
    run bash "$GUARD" adopt 1.16
    [ "$status" -eq 2 ]
    [ ! -f "$MARKER" ]
}

@test "show prints nothing for a volume without a record" {
    run bash "$GUARD" show
    [ "$status" -eq 0 ]
    [ -z "$output" ]
}

@test "the reference of an upgrade is kept, never overwritten, and cleared at the end" {
    printf 'documents_alpha 100\n' | bash "$GUARD" baseline-save
    run bash -c "printf 'documents_alpha 0\n' | bash '$GUARD' baseline-save"
    [ "$status" -eq 1 ]
    [ "$(bash "$GUARD" baseline-show)" = "documents_alpha 100" ]
    bash "$GUARD" baseline-clear
    [ -z "$(bash "$GUARD" baseline-show)" ]
}

@test "compose gives the guard the version of the image Qdrant runs" {
    image=$(grep -E '^[[:space:]]+image: qdrant/qdrant:' "$REPO_ROOT/docker-compose.yml" | sed 's/.*qdrant\/qdrant://' | sort -u)
    told=$(grep -E '^[[:space:]]+- QDRANT_VERSION=' "$REPO_ROOT/docker-compose.yml" | sed 's/.*QDRANT_VERSION=//')
    [ -n "$image" ]
    [ "$told" = "$image" ]
}

@test "Qdrant starts only after the guard has allowed it" {
    run python3 - "$REPO_ROOT/docker-compose.yml" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
block = re.search(r"\n  qdrant:\n(.*?)\n  [a-z]", text, re.S).group(1)
assert re.search(r"depends_on:\s+qdrant-storage-guard:\s+condition: service_completed_successfully", block), block
PY
    [ "$status" -eq 0 ]
}

# ---- scripts/upgrade-qdrant.sh ----------------------------------------------

# A docker that answers as a volume recording v1.16.3 and starts anything; a curl that
# reaches nothing.
stubs() {
    STUB_DIR="$(mktemp -d)"
    cat > "$STUB_DIR/docker" <<'STUB'
#!/bin/bash
case "$*" in
    *"qdrant-storage-guard show"*) echo "v1.16.3" ;;
esac
exit 0
STUB
    printf '#!/bin/bash\nexit 7\n' > "$STUB_DIR/curl"
    chmod +x "$STUB_DIR/docker" "$STUB_DIR/curl"
}

@test "the upgrade fails when Qdrant cannot be asked, and reports nothing as unchanged" {
    stubs
    PATH="$STUB_DIR:$PATH" QDRANT_API_KEY=k QDRANT_READY_ATTEMPTS=1 QDRANT_READY_INTERVAL=0 \
        run "$REPO_ROOT/scripts/upgrade-qdrant.sh"
    [ "$status" -eq 1 ]
    [[ "$output" != *"unchanged"* ]]
    [[ "$output" != *"Done."* ]]
}

@test "the check says stepping is needed for a volume four minors behind" {
    stubs
    PATH="$STUB_DIR:$PATH" run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --check
    [ "$status" -eq 3 ]
}

@test "a --from that contradicts the recorded version is refused" {
    stubs
    PATH="$STUB_DIR:$PATH" run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from v1.19.2
    [ "$status" -eq 1 ]
    [[ "$output" == *"contradicts"* ]]
}

@test "--from without a version tag is wrong use" {
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from
    [ "$status" -eq 2 ]
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from latest
    [ "$status" -eq 2 ]
}
