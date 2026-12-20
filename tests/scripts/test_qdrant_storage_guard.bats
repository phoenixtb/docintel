#!/usr/bin/env bats
# ==============================================================================
# test_qdrant_storage_guard.bats — config/qdrant/storage-guard.sh, which the
# qdrant container starts through, on a temporary directory in place of the
# volume; and scripts/upgrade-qdrant.sh against stub docker and curl that play
# a Qdrant volume. No Docker.
# ==============================================================================

REPO_ROOT="$(cd "$(dirname "$BATS_TEST_FILENAME")/../.." && pwd)"
GUARD="$REPO_ROOT/config/qdrant/storage-guard.sh"

setup() {
    export QDRANT_STORAGE_DIR="$(mktemp -d)"
    MARKER="$QDRANT_STORAGE_DIR/.docintel-qdrant-version"
    # Nothing listens here: a test that does not start a server must never find one.
    export QDRANT_HTTP_PORT=1 QDRANT_GUARD_ATTEMPTS=1 QDRANT_GUARD_INTERVAL=0
}

teardown() {
    if [ -n "${SERVER_PID:-}" ]; then kill "$SERVER_PID" 2>/dev/null || true; fi
    rm -rf "$QDRANT_STORAGE_DIR" "${STUB_DIR:-/nonexistent}" "${PROJECT:-/nonexistent}"
}

with_collections() {
    mkdir -p "$QDRANT_STORAGE_DIR/collections/documents_alpha"
}

# ---- the decision ------------------------------------------------------------

@test "an empty volume is allowed, and nothing is recorded by the decision alone" {
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
    [ ! -f "$MARKER" ]
}

@test "collections without a recorded version are refused" {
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

@test "storage one minor behind is allowed" {
    with_collections
    echo v1.19.2 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
}

@test "a patch release of the same minor is allowed, in either direction" {
    with_collections
    echo v1.20.1 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
    echo v1.20.4 > "$MARKER"
    QDRANT_VERSION=v1.20.1 run bash "$GUARD" check
    [ "$status" -eq 0 ]
}

@test "an older Qdrant than the one that wrote the storage is refused" {
    with_collections
    echo v1.20.4 > "$MARKER"
    QDRANT_VERSION=v1.19.2 run bash "$GUARD" check
    [ "$status" -eq 1 ]
    [[ "$output" == *"is older and cannot read it"* ]]
}

@test "a pinned version that is not a version tag is wrong use, not a refusal of the storage" {
    QDRANT_VERSION=latest run bash "$GUARD" check
    [ "$status" -eq 2 ]
}

@test "a recorded version that cannot be read is refused" {
    echo garbage > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 1 ]
}

@test "a record written with a carriage return is still read" {
    with_collections
    printf 'v1.19.2\r\n' > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 0 ]
}

@test "a collections directory that cannot be read is refused, not taken for empty" {
    if [ "$(id -u)" -eq 0 ]; then skip "root reads every directory"; fi
    with_collections
    chmod 000 "$QDRANT_STORAGE_DIR/collections"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    chmod 755 "$QDRANT_STORAGE_DIR/collections"
    [ "$status" -eq 1 ]
    [[ "$output" == *"cannot be read"* ]]
}

# ---- starting Qdrant ---------------------------------------------------------

# A server that answers every GET with 200, as Qdrant's /readyz does once it serves.
serve_ready() {
    export QDRANT_HTTP_PORT=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
    python3 -c '
import http.server, sys
class Ready(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200); self.end_headers(); self.wfile.write(b"all shards are ready")
    def log_message(self, *args): pass
http.server.HTTPServer(("127.0.0.1", int(sys.argv[1])), Ready).serve_forever()' "$QDRANT_HTTP_PORT" 3>&- &
    SERVER_PID=$!
    for _ in $(seq 1 50); do
        if (exec 4<> "/dev/tcp/127.0.0.1/$QDRANT_HTTP_PORT") 2>/dev/null; then return 0; fi
        sleep 0.1
    done
    return 1
}

wait_for_record() {
    for _ in $(seq 1 50); do
        if [ "$(bash "$GUARD" show)" = "$1" ]; then return 0; fi
        sleep 0.1
    done
    return 1
}

@test "a refused start does not run Qdrant's command" {
    with_collections
    echo v1.16.3 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" run touch "$QDRANT_STORAGE_DIR/started"
    [ "$status" -eq 1 ]
    [ ! -f "$QDRANT_STORAGE_DIR/started" ]
}

@test "an allowed start runs the command and records the version once Qdrant serves" {
    with_collections
    echo v1.19.2 > "$MARKER"
    serve_ready
    QDRANT_GUARD_ATTEMPTS=50 QDRANT_GUARD_INTERVAL=0.1 QDRANT_VERSION=v1.20.4 \
        bash "$GUARD" run touch "$QDRANT_STORAGE_DIR/started" 3>&-
    [ -f "$QDRANT_STORAGE_DIR/started" ]
    wait_for_record v1.20.4
}

@test "a start after which Qdrant never serves leaves the recorded version as it was" {
    with_collections
    echo v1.19.2 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" run sleep 1
    [ "$status" -eq 0 ]
    [ "$(cat "$MARKER")" = "v1.19.2" ]
}

@test "an ordinary start ends an upgrade's reference; a step of the upgrade keeps it" {
    echo v1.19.2 > "$MARKER"
    printf 'documents_alpha 100\n' | bash "$GUARD" baseline-save
    serve_ready
    QDRANT_UPGRADE_STEP=1 QDRANT_GUARD_ATTEMPTS=50 QDRANT_GUARD_INTERVAL=0.1 QDRANT_VERSION=v1.20.4 \
        bash "$GUARD" run true 3>&-
    wait_for_record v1.20.4
    [ "$(bash "$GUARD" baseline-show)" = "documents_alpha 100" ]
    echo v1.20.1 > "$MARKER"
    QDRANT_GUARD_ATTEMPTS=50 QDRANT_GUARD_INTERVAL=0.1 QDRANT_VERSION=v1.20.4 bash "$GUARD" run true 3>&-
    wait_for_record v1.20.4
    [ -z "$(bash "$GUARD" baseline-show)" ]
}

# ---- the other commands ------------------------------------------------------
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

# ---- scripts/upgrade-qdrant.sh ----------------------------------------------

# A docker and a curl that play one Qdrant volume with a collection `probe`. State in
# $STUB_DIR: `marker` (recorded version), `baseline`, `count` (points now), `ups` (versions
# started, in order), `fail` (a URL fragment the curl refuses). Starting a version records
# it, as the real container does.
#
# The script runs from a copy of what it reads, with an .env of its own: it never sees the
# developer's .env, and what it writes (snapshots, Zitadel env stubs) stays in the copy.
stubs() {
    PROJECT="$(mktemp -d)"
    cp -R "$REPO_ROOT/scripts" "$PROJECT/scripts"
    mkdir -p "$PROJECT/config"
    cp "$REPO_ROOT/config/defaults.env" "$PROJECT/config/"
    cp "$REPO_ROOT"/docker-compose*.yml "$PROJECT/"
    printf 'QDRANT_API_KEY=k\n' > "$PROJECT/.env"
    unset DOCINTEL_DATA_DIR QDRANT_URL
    STUB_DIR="$(mktemp -d)"
    export STUB_DIR
    echo "${1:-v1.16.3}" > "$STUB_DIR/marker"
    echo 500 > "$STUB_DIR/count"
    cat > "$STUB_DIR/docker" <<'STUB'
#!/bin/bash
args="$*"
case "$args" in
    *"storage-guard.sh show"*) cat "$STUB_DIR/marker" 2>/dev/null ;;
    *"storage-guard.sh check"*) [ -f "$STUB_DIR/marker" ] || exit "${STUB_CHECK_EXIT:-1}" ;;
    *"storage-guard.sh adopt "*) echo "${args##* }" > "$STUB_DIR/marker" ;;
    *"storage-guard.sh baseline-show"*) cat "$STUB_DIR/baseline" 2>/dev/null ;;
    *"storage-guard.sh baseline-save"*) cat > "$STUB_DIR/baseline" ;;
    *"storage-guard.sh baseline-clear"*) rm -f "$STUB_DIR/baseline" ;;
    *" up "*)
        while [ "$#" -gt 0 ]; do
            if [ "$1" = "-f" ]; then last="$2"; fi
            shift
        done
        version=$(grep -o 'QDRANT_VERSION=.*' "$last" | cut -d= -f2)
        echo "$version" >> "$STUB_DIR/ups"
        echo "$version" > "$STUB_DIR/marker"
        if [ -f "$STUB_DIR/lose-at-$version" ]; then echo 499 > "$STUB_DIR/count"; fi
        ;;
esac
exit 0
STUB
    cat > "$STUB_DIR/curl" <<'STUB'
#!/bin/bash
cat > /dev/null
out=""
url=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        -o) out="$2"; shift ;;
        http*) url="$1" ;;
    esac
    shift
done
if [ -f "$STUB_DIR/fail" ] && [[ "$url" == *"$(cat "$STUB_DIR/fail")"* ]]; then exit 7; fi
version=$(cat "$STUB_DIR/marker")
case "$url" in
    */points/count) echo "{\"result\": {\"count\": $(cat "$STUB_DIR/count")}}" ;;
    */snapshots\?wait=true) echo '{"result": {"name": "probe-1.snapshot"}}' ;;
    */snapshots/*) echo snapshot > "$out" ;;
    */collections/probe) echo '{"result": {"status": "grey"}}' ;;
    */collections) echo '{"result": {"collections": [{"name": "probe"}]}}' ;;
    */) echo "{\"version\": \"${version#v}\"}" ;;
esac
STUB
    chmod +x "$STUB_DIR/docker" "$STUB_DIR/curl"
    export QDRANT_READY_ATTEMPTS=1 QDRANT_READY_INTERVAL=0
    unset QDRANT_API_KEY
    PATH="$STUB_DIR:$PATH"
}

upgrade() {
    run "$PROJECT/scripts/upgrade-qdrant.sh" "$@"
}

@test "the upgrade starts the old version, then one release of every minor, and ends the reference" {
    stubs v1.16.3
    upgrade
    [ "$status" -eq 0 ]
    [ "$(tr '\n' ' ' < "$STUB_DIR/ups")" = "v1.16.3 v1.17.1 v1.18.3 v1.19.2 v1.20.4 " ]
    [[ "$output" == *"Qdrant v1.20.4: serving, point counts unchanged."* ]]
    [[ "$output" == *"Done."* ]]
    [ ! -f "$STUB_DIR/baseline" ]
    ls "$PROJECT"/backups/qdrant-upgrade-*/probe.snapshot
}

@test "the upgrade refuses to run without an .env, which compose needs" {
    stubs v1.16.3
    rm "$PROJECT/.env"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *".env is missing"* ]]
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a count that cannot be asked ends the upgrade before any step" {
    stubs v1.16.3
    echo "/points/count" > "$STUB_DIR/fail"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"could not count the points"* ]]
    [[ "$output" != *"unchanged"* ]]
    [ "$(cat "$STUB_DIR/ups")" = "v1.16.3" ]
}

@test "a snapshot that fails ends the upgrade before any step" {
    stubs v1.16.3
    echo "/snapshots" > "$STUB_DIR/fail"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"a snapshot failed; nothing has been upgraded"* ]]
    [ "$(cat "$STUB_DIR/ups")" = "v1.16.3" ]
}

@test "a Qdrant that does not answer ends the upgrade" {
    stubs v1.16.3
    echo "http" > "$STUB_DIR/fail"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" != *"unchanged"* ]]
    [[ "$output" != *"Done."* ]]
}

@test "a point lost at one step stops there and keeps the reference for the next run" {
    stubs v1.16.3
    touch "$STUB_DIR/lose-at-v1.18.3"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"point counts differ at v1.18.3"* ]]
    [ "$(tail -1 "$STUB_DIR/ups")" = "v1.18.3" ]
    [ "$(cat "$STUB_DIR/baseline")" = "probe 500" ]

    # The second run starts from the damaged state and still compares with 500.
    rm "$STUB_DIR/lose-at-v1.18.3"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"comparing with the counts it kept"* ]]
    [[ "$output" == *"point counts differ at v1.19.2"* ]]
}

@test "a volume without a record is upgraded from the version given, which is recorded first" {
    stubs v1.16.3
    rm "$STUB_DIR/marker"
    upgrade --from v1.19.2
    [ "$status" -eq 0 ]
    [[ "$output" == *"Recorded v1.19.2 as the version of this volume."* ]]
    [ "$(tr '\n' ' ' < "$STUB_DIR/ups")" = "v1.19.2 v1.20.4 " ]
}

@test "a volume with collections and no record needs --from" {
    stubs v1.16.3
    rm "$STUB_DIR/marker"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"--from vX.Y.Z"* ]]
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a --from that contradicts the recorded version is refused" {
    stubs v1.16.3
    upgrade --from v1.19.2
    [ "$status" -eq 1 ]
    [[ "$output" == *"contradicts"* ]]
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a volume on the pinned minor has nothing to upgrade and starts nothing" {
    stubs v1.20.1
    upgrade
    [ "$status" -eq 0 ]
    [[ "$output" == *"nothing to upgrade"* ]]
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a volume newer than the pin is an error, not nothing to do" {
    stubs v1.21.0
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"cannot go back"* ]]
}

@test "--from without a version tag is wrong use" {
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from
    [ "$status" -eq 2 ]
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from latest
    [ "$status" -eq 2 ]
}
