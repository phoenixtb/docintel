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
    [[ "$output" == *"upgrade-qdrant.sh --from"* ]] || false
    [ ! -f "$MARKER" ]
}

@test "storage four minors behind is refused and keeps its recorded version" {
    with_collections
    echo v1.16.3 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 1 ]
    [[ "$output" == *"more than one minor version ahead"* ]] || false
    [ "$(cat "$MARKER")" = "v1.16.3" ]
}

@test "storage two minors behind is refused: one minor is the limit" {
    with_collections
    echo v1.18.3 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" check
    [ "$status" -eq 1 ]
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
    [[ "$output" == *"is older and cannot read it"* ]] || false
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
    [[ "$output" == *"cannot be read"* ]] || false
}

# ---- starting Qdrant ---------------------------------------------------------

# A server that answers every GET with 200, as Qdrant's /readyz does once it serves.
serve_ready() {
    serve_ready_on "$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
}

serve_ready_on() {
    export QDRANT_HTTP_PORT="$1"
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

@test "the version is recorded when Qdrant starts to serve only after a while" {
    with_collections
    echo v1.19.2 > "$MARKER"
    export QDRANT_HTTP_PORT=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
    # Qdrant's command returns, nothing listens yet: the version is pending, not recorded.
    QDRANT_GUARD_ATTEMPTS=100 QDRANT_GUARD_INTERVAL=0.1 QDRANT_VERSION=v1.20.4 bash "$GUARD" run true 3>&-
    [ "$(bash "$GUARD" show)" = "v1.19.2" ]
    serve_ready_on "$QDRANT_HTTP_PORT"
    wait_for_record v1.20.4
}

@test "a record that cannot be written leaves the version pending" {
    with_collections
    echo v1.19.2 > "$MARKER"
    mkdir "$MARKER.tmp"
    serve_ready
    QDRANT_GUARD_ATTEMPTS=50 QDRANT_GUARD_INTERVAL=0.1 QDRANT_VERSION=v1.20.4 \
        bash "$GUARD" run true 3>&- 2> "$QDRANT_STORAGE_DIR/guard.log"
    for _ in $(seq 1 50); do
        if grep -q "it stays pending" "$QDRANT_STORAGE_DIR/guard.log"; then break; fi
        sleep 0.1
    done
    grep -q "it stays pending" "$QDRANT_STORAGE_DIR/guard.log"
    [ "$(bash "$GUARD" show)" = "v1.19.2" ]
    [ "$(bash "$GUARD" show-pending)" = "v1.20.4" ]
    QDRANT_VERSION=v1.19.2 run bash "$GUARD" check
    [ "$status" -eq 1 ]
}

@test "a first start of a new minor that was cut short leaves only that minor startable" {
    with_collections
    echo v1.19.2 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" run true
    [ "$status" -eq 0 ]
    [ "$(bash "$GUARD" show)" = "v1.19.2" ]
    [ "$(bash "$GUARD" show-pending)" = "v1.20.4" ]

    # Back to the recorded minor: refused, the storage may be partly converted.
    QDRANT_VERSION=v1.19.2 run bash "$GUARD" check
    [ "$status" -eq 1 ]
    [[ "$output" == *"did not finish"* ]] || false
    # The same minor again: allowed, and serving ends the pending state.
    serve_ready
    QDRANT_GUARD_ATTEMPTS=50 QDRANT_GUARD_INTERVAL=0.1 QDRANT_VERSION=v1.20.4 bash "$GUARD" run true 3>&-
    wait_for_record v1.20.4
    [ -z "$(bash "$GUARD" show-pending)" ]
}

@test "a patch release of the recorded minor starts without a pending state" {
    with_collections
    echo v1.20.1 > "$MARKER"
    QDRANT_VERSION=v1.20.4 run bash "$GUARD" run true
    [ -z "$(bash "$GUARD" show-pending)" ]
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

# A docker and a curl that play one Qdrant volume with a collection `probe`. The volume is
# the directory $STUB_DIR/storage, and every guard command, and the decision at each start,
# is the real storage-guard.sh on it. Other state in $STUB_DIR: `count` (points now), `ups`
# (versions started, in order), `state` (running or exited), `fail` (a URL fragment the
# curl refuses), `lose-at-<version>` (a point is lost at that start), `crash-at-<version>`
# (Qdrant dies while loading at that start).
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
    export STUB_DIR GUARD
    export STUB_PINNED=$(grep -E '^[[:space:]]+image: qdrant/qdrant:' "$REPO_ROOT/docker-compose.yml" | sed 's/.*qdrant\/qdrant://')
    mkdir -p "$STUB_DIR/storage/collections/probe"
    echo "${1:-v1.16.3}" > "$STUB_DIR/storage/.docintel-qdrant-version"
    echo 500 > "$STUB_DIR/count"
    cat > "$STUB_DIR/docker" <<'STUB'
#!/bin/bash
export QDRANT_STORAGE_DIR="$STUB_DIR/storage"
args="$*"
case "$args" in
    *"storage-guard.sh "*)
        # The pinned version, as the service's environment gives it to a `compose run`.
        QDRANT_VERSION="$STUB_PINNED" exec bash "$GUARD" ${args##*storage-guard.sh }
        ;;
    *" ps "*) cat "$STUB_DIR/state" 2>/dev/null ;;
    *" up "*)
        while [ "$#" -gt 0 ]; do
            if [ "$1" = "-f" ]; then last="$2"; fi
            shift
        done
        version=$(grep -o 'QDRANT_VERSION=.*' "$last" | cut -d= -f2)
        echo "$version" >> "$STUB_DIR/ups"
        # What the container does: decide, mark a new minor as pending, load, then record.
        if ! QDRANT_VERSION="$version" bash "$GUARD" check 2>> "$STUB_DIR/refusals"; then
            echo exited > "$STUB_DIR/state"
            exit 0
        fi
        recorded=$(bash "$GUARD" show)
        if [ "${recorded%.*}" != "${version%.*}" ]; then
            echo "$version" > "$QDRANT_STORAGE_DIR/.docintel-qdrant-version.pending"
        fi
        if [ -f "$STUB_DIR/crash-at-$version" ]; then
            echo exited > "$STUB_DIR/state"
            exit 0
        fi
        if ! grep -q 'QDRANT_UPGRADE_STEP=1' "$last"; then bash "$GUARD" baseline-clear; fi
        echo "$version" > "$QDRANT_STORAGE_DIR/.docintel-qdrant-version"
        rm -f "$QDRANT_STORAGE_DIR/.docintel-qdrant-version.pending"
        echo running > "$STUB_DIR/state"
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
if [ "$(cat "$STUB_DIR/state" 2>/dev/null)" != "running" ]; then exit 7; fi
version=$(cat "$STUB_DIR/storage/.docintel-qdrant-version")
case "$url" in
    */points/count) echo "{\"result\": {\"count\": $(cat "$STUB_DIR/count")}}" ;;
    */snapshots\?wait=true) echo "{\"result\": {\"name\": \"probe-1.snapshot\", \"checksum\": \"$(printf 'snapshot\n' | shasum -a 256 | cut -d' ' -f1)\"}}" ;;
    */snapshots/*) echo "${STUB_SNAPSHOT_BODY:-snapshot}" > "$out" ;;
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
    [[ "$output" == *"Qdrant v1.20.4: serving, point counts unchanged."* ]] || false
    [[ "$output" == *"Done."* ]] || false
    [ -z "$(QDRANT_STORAGE_DIR="$STUB_DIR/storage" bash "$GUARD" baseline-show)" ]
    [ ! -s "$STUB_DIR/refusals" ]
    ls "$PROJECT"/backups/qdrant-upgrade-*/probe.snapshot
}

@test "the upgrade refuses to run without an .env, which compose needs" {
    stubs v1.16.3
    rm "$PROJECT/.env"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *".env is missing"* ]] || false
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a count that cannot be asked ends the upgrade before any step" {
    stubs v1.16.3
    echo "/points/count" > "$STUB_DIR/fail"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"could not count the points"* ]] || false
    [[ "$output" != *"unchanged"* ]] || false
    [ "$(cat "$STUB_DIR/ups")" = "v1.16.3" ]
}

@test "a snapshot that fails ends the upgrade before any step" {
    stubs v1.16.3
    echo "/snapshots" > "$STUB_DIR/fail"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"a snapshot failed; nothing has been upgraded"* ]] || false
    [ "$(cat "$STUB_DIR/ups")" = "v1.16.3" ]
}

@test "a Qdrant that does not answer ends the upgrade" {
    stubs v1.16.3
    echo "http" > "$STUB_DIR/fail"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" != *"unchanged"* ]] || false
    [[ "$output" != *"Done."* ]] || false
}

@test "a point lost at one step stops there and keeps the reference for the next run" {
    stubs v1.16.3
    touch "$STUB_DIR/lose-at-v1.18.3"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"point counts differ at v1.18.3"* ]] || false
    [ "$(tail -1 "$STUB_DIR/ups")" = "v1.18.3" ]
    [ "$(QDRANT_STORAGE_DIR="$STUB_DIR/storage" bash "$GUARD" baseline-show)" = "probe 500" ]

    # The second run starts from the damaged state, still compares with 500, and goes no further.
    rm "$STUB_DIR/lose-at-v1.18.3"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"comparing with the counts it kept"* ]] || false
    [[ "$output" == *"point counts differ at v1.18.3"* ]] || false
    [ "$(tail -1 "$STUB_DIR/ups")" = "v1.18.3" ]
}

@test "the stopped run's counts are given up on request, and the next run counts anew" {
    stubs v1.16.3
    touch "$STUB_DIR/lose-at-v1.18.3"
    upgrade
    [ "$status" -eq 1 ]
    rm "$STUB_DIR/lose-at-v1.18.3"
    upgrade --forget-reference
    [ "$status" -eq 0 ]
    upgrade
    [ "$status" -eq 0 ]
    [[ "$output" == *"Qdrant v1.20.4: serving, point counts unchanged."* ]] || false
}

@test "a snapshot that is not the file Qdrant made ends the upgrade before any step" {
    stubs v1.16.3
    export STUB_SNAPSHOT_BODY=truncated
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"a snapshot failed; nothing has been upgraded"* ]] || false
    [ "$(cat "$STUB_DIR/ups")" = "v1.16.3" ]
}

@test "a Qdrant that dies while loading a new minor ends the run, and the next run starts that minor again" {
    stubs v1.16.3
    touch "$STUB_DIR/crash-at-v1.18.3"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"Qdrant v1.18.3 stopped while starting"* ]] || false

    rm "$STUB_DIR/crash-at-v1.18.3"
    upgrade
    [ "$status" -eq 0 ]
    [[ "$output" == *"A first start of Qdrant v1.18.3 did not finish; starting it again."* ]] || false
    # Never back to v1.17.1, which the record still named.
    [ "$(tr '\n' ' ' < "$STUB_DIR/ups")" = "v1.16.3 v1.17.1 v1.18.3 v1.18.3 v1.19.2 v1.20.4 " ]
    [ ! -s "$STUB_DIR/refusals" ]
}

@test "a point lost while the last minor's interrupted start is finished is found, and the reference kept" {
    stubs v1.16.3
    touch "$STUB_DIR/crash-at-v1.20.4"
    upgrade
    [ "$status" -eq 1 ]
    rm "$STUB_DIR/crash-at-v1.20.4"
    touch "$STUB_DIR/lose-at-v1.20.4"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"point counts differ at v1.20.4"* ]] || false
    [[ "$output" != *"Done."* ]] || false
    [ "$(QDRANT_STORAGE_DIR="$STUB_DIR/storage" bash "$GUARD" baseline-show)" = "probe 500" ]
}

@test "a volume whose very first start was cut short is resumed without being asked for a version" {
    stubs v1.16.3
    rm "$STUB_DIR/storage/.docintel-qdrant-version"
    echo v1.20.4 > "$STUB_DIR/storage/.docintel-qdrant-version.pending"
    upgrade
    [ "$status" -eq 0 ]
    [[ "$output" == *"A first start of Qdrant v1.20.4 did not finish; starting it again."* ]] || false
    [ "$(cat "$STUB_DIR/ups")" = "v1.20.4" ]
    [ "$(QDRANT_STORAGE_DIR="$STUB_DIR/storage" bash "$GUARD" show)" = "v1.20.4" ]
}

@test "a container that is gone ends the wait at once" {
    stubs v1.16.3
    touch "$STUB_DIR/crash-at-v1.17.1"
    export QDRANT_READY_ATTEMPTS=3
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"stopped while starting"* ]] || false
}

@test "the modes of the script do not combine" {
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from v1.16.3 --forget-reference
    [ "$status" -eq 2 ]
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --start-as v1.16.3 --from v1.16.3
    [ "$status" -eq 2 ]
}

@test "--start-as only starts Qdrant as the version given" {
    stubs v1.16.3
    upgrade --start-as v1.16.3
    [ "$status" -eq 0 ]
    [ "$(cat "$STUB_DIR/ups")" = "v1.16.3" ]
    [[ "$output" == *"Qdrant v1.16.3 is serving"* ]] || false
}

@test "a volume without a record is upgraded from the version given, which is recorded first" {
    stubs v1.16.3
    rm "$STUB_DIR/storage/.docintel-qdrant-version"
    upgrade --from v1.19.2
    [ "$status" -eq 0 ]
    [[ "$output" == *"Recorded v1.19.2 as the version of this volume."* ]] || false
    [ "$(tr '\n' ' ' < "$STUB_DIR/ups")" = "v1.19.2 v1.20.4 " ]
}

@test "a volume with collections and no record needs --from" {
    stubs v1.16.3
    rm "$STUB_DIR/storage/.docintel-qdrant-version"
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"--from vX.Y.Z"* ]] || false
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a --from that contradicts the recorded version is refused" {
    stubs v1.16.3
    upgrade --from v1.19.2
    [ "$status" -eq 1 ]
    [[ "$output" == *"contradicts"* ]] || false
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a volume on the pinned minor has nothing to upgrade and starts nothing" {
    stubs v1.20.1
    upgrade
    [ "$status" -eq 0 ]
    [[ "$output" == *"nothing to upgrade"* ]] || false
    [ ! -f "$STUB_DIR/ups" ]
}

@test "a volume newer than the pin is an error, not nothing to do" {
    stubs v1.21.0
    upgrade
    [ "$status" -eq 1 ]
    [[ "$output" == *"cannot go back"* ]] || false
}

@test "--from without a version tag is wrong use" {
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from
    [ "$status" -eq 2 ]
    run "$REPO_ROOT/scripts/upgrade-qdrant.sh" --from latest
    [ "$status" -eq 2 ]
}
