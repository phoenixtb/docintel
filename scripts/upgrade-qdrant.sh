#!/usr/bin/env bash
# ==============================================================================
# Brings an existing Qdrant volume up to the version docker-compose.yml pins.
#
#   scripts/upgrade-qdrant.sh                   # upgrade, one minor at a time
#   scripts/upgrade-qdrant.sh --from v1.16.3    # for a volume with no recorded version
#   scripts/upgrade-qdrant.sh --forget-reference   # after a stopped run: accept the volume as it is
#   scripts/upgrade-qdrant.sh --start-as v1.16.3   # only start Qdrant as that version (restore)
#
# Qdrant reads the storage of the previous minor only. A volume written by a
# version several minors older is started once with the last release of each
# minor in between (QDRANT_RELEASES in scripts/lib/qdrant.sh). The qdrant
# container refuses to start on such a volume (config/qdrant/storage-guard.sh),
# which is what sends an operator here.
#
# The version a volume was written by is the one recorded in it. A volume from
# before that record existed has none, and the version has to be given with
# --from: the release whose docker-compose.yml the installation last ran
# (v1.16.3 before this script existed).
#
# What a run does:
#   1. stops the services that write to Qdrant;
#   2. starts Qdrant as the version the volume was written by, takes a snapshot
#      of every collection into backups/qdrant-upgrade-<time>/ and keeps every
#      collection's exact point count in the volume;
#   3. for each step: starts Qdrant as that version, waits until it reports the
#      version, has recorded it and every collection is green or grey, and
#      compares the counts with the ones kept. A difference ends the run; a second run
#      compares with the same numbers.
#
# A run that was interrupted is run again: it starts the version whose first
# start did not finish, and goes on from there.
#
# A step cannot be undone, and a snapshot restores only into the minor that
# wrote it or the next one: the snapshots of step 2 are the way back (runbook).
# ==============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
# shellcheck source=lib/qdrant.sh
source "$SCRIPT_DIR/lib/qdrant.sh"
cd "$PROJECT_DIR"

QDRANT_URL="${QDRANT_URL:-http://localhost:6333}"
# The services that read and write collections; they are started again by start.sh.
QDRANT_CLIENTS="rag-service ingestion-service document-service admin-service"

die() {
    echo "upgrade-qdrant: $*" >&2
    exit 1
}

from=""
only_start=""
forget_reference=false
usage() {
    echo "usage: $0 [--from vX.Y.Z | --forget-reference | --start-as vX.Y.Z]" >&2
    exit 2
}
while [ "$#" -gt 0 ]; do
    case "$1" in
        --from)
            [ "$#" -ge 2 ] || usage
            from="$2"
            shift
            ;;
        --start-as)
            [ "$#" -ge 2 ] || usage
            only_start="$2"
            shift
            ;;
        --forget-reference) forget_reference=true ;;
        *) usage ;;
    esac
    shift
done
modes=0
if [ -n "$from" ]; then modes=$((modes + 1)); fi
if [ -n "$only_start" ]; then modes=$((modes + 1)); fi
if $forget_reference; then modes=$((modes + 1)); fi
if [ "$modes" -gt 1 ]; then usage; fi
for given in "$from" "$only_start"; do
    if [ -n "$given" ] && ! qdrant_minor "$given" > /dev/null; then
        echo "a version tag such as v1.16.3 is needed, got: $given" >&2
        exit 2
    fi
done

if [ ! -f "$PROJECT_DIR/.env" ]; then
    die ".env is missing: run ./scripts/setup.sh (or setup-lmforge.sh) first"
fi
# compose refuses to load a project whose env_file is missing.
# shellcheck source=lib/zitadel_env.sh
source "$SCRIPT_DIR/lib/zitadel_env.sh"
ensure_zitadel_env_files

# The compose file chain start.sh uses (GPU and DOCINTEL_DATA_DIR overlays): with the base
# file alone, a volume that the storage overlay binds to a host directory would be replaced
# by an empty named one.
set -a
# shellcheck source=../config/defaults.env
source "$PROJECT_DIR/config/defaults.env"
# shellcheck disable=SC1091
source "$PROJECT_DIR/.env"
set +a
# shellcheck source=lib/profile_config.sh
source "$SCRIPT_DIR/lib/profile_config.sh"
read_profile > /dev/null
torch_vars_for_profile "$PROFILE"
compose_file_chain "$PROJECT_DIR"

compose() {
    # shellcheck disable=SC2086
    docker compose $COMPOSE_FILES "$@"
}

# storage-guard.sh on the volume, in a container of its own beside whatever runs.
guard() {
    compose run --rm --no-deps -T --entrypoint bash qdrant /guard/storage-guard.sh "$@"
}

# "<collection> <exact point count>" a line, sorted. Fails when Qdrant cannot be asked:
# an empty answer must never compare equal to another empty answer.
point_counts() {
    local listing names name answer count
    listing=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections") || return 1
    names=$(printf '%s' "$listing" |
        python3 -c 'import sys, json; print("\n".join(sorted(c["name"] for c in json.load(sys.stdin)["result"]["collections"])))') || return 1
    for name in $names; do
        answer=$(qdrant_curl -sf --max-time 300 -X POST "$QDRANT_URL/collections/$name/points/count" \
            -H 'content-type: application/json' -d '{"exact": true}') || return 1
        count=$(printf '%s' "$answer" | python3 -c 'import sys, json; print(json.load(sys.stdin)["result"]["count"])') || return 1
        echo "$name $count"
    done
}

# Returns 0 once Qdrant answers as <version>, has recorded it in the volume, and every
# collection is green or grey. Grey is an optimisation waiting for the next write, usual
# after a restart, and no write comes while the clients are stopped; yellow is an
# optimisation running, which is waited for before the storage is handed to the next minor.
ready_as() {
    local want="${1#v}" answer names name
    answer=$(qdrant_curl -sf --max-time 10 "$QDRANT_URL/") || return 1
    printf '%s' "$answer" | python3 -c 'import sys, json; sys.exit(0 if json.load(sys.stdin)["version"] == sys.argv[1] else 1)' "$want" || return 1
    answer=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections") || return 1
    names=$(printf '%s' "$answer" |
        python3 -c 'import sys, json; print("\n".join(c["name"] for c in json.load(sys.stdin)["result"]["collections"]))') || return 1
    for name in $names; do
        answer=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections/$name") || return 1
        printf '%s' "$answer" | python3 -c 'import sys, json; sys.exit(0 if json.load(sys.stdin)["result"]["status"] in ("green", "grey") else 1)' || return 1
    done
    [ "$(guard show 2>/dev/null)" = "$1" ]
}

override=$(mktemp)
trap 'rm -f "$override"' EXIT

# Starts Qdrant as <version> on the volume and waits until it serves every collection.
start_as() {
    local version="$1" attempt state
    cat > "$override" <<YAML
services:
  qdrant:
    image: qdrant/qdrant:${version}
    environment:
      - QDRANT_VERSION=${version}
      # Keeps the reference counts in the volume from one step to the next.
      - QDRANT_UPGRADE_STEP=1
YAML
    # No --wait: its patience is the healthcheck's, a minute, and loading a large
    # collection on a new minor takes longer. Being stopped while it loads is what must not
    # happen to Qdrant here.
    compose -f "$override" up -d qdrant >&2 || die "Qdrant $version could not be started: docker compose logs qdrant"
    for attempt in $(seq 1 "${QDRANT_READY_ATTEMPTS:-720}"); do
        if ready_as "$version"; then
            return 0
        fi
        state=$(compose ps -a --format '{{.State}}' qdrant | head -1)
        case "$state" in
            exited | dead | "")
                die "Qdrant $version stopped while starting (${state:-no container}): docker compose logs qdrant. Run this script again once the cause is fixed"
                ;;
        esac
        sleep "${QDRANT_READY_INTERVAL:-5}"
    done
    echo "upgrade-qdrant: the qdrant container is still running and may still be loading: leave it running, and run this script again later." >&2
    die "Qdrant $version runs, but at $QDRANT_URL it does not answer as $version with every collection readable (docker compose logs qdrant; is QDRANT_API_KEY the container's, is the port bound to localhost?)"
}

target=$(grep -E '^[[:space:]]+image: qdrant/qdrant:' docker-compose.yml | sed 's/.*qdrant\/qdrant://' | sort -u)
qdrant_minor "$target" > /dev/null || die "docker-compose.yml does not pin one Qdrant version tag: '$target'"

if [ -n "$only_start" ]; then
    start_as "$only_start"
    echo "Qdrant $only_start is serving at $QDRANT_URL."
    exit 0
fi
if $forget_reference; then
    guard baseline-clear || die "could not remove the reference kept in the volume"
    echo "The counts kept by the stopped run are gone: the next run counts the volume as it is now."
    exit 0
fi

recorded=$(guard show) || die "could not read the version recorded in the volume"
unfinished=$(guard show-pending) || die "could not read the volume"
if [ -n "$unfinished" ]; then
    # A first start of this version was cut short: the storage may be partly converted, and
    # only this version may be started on it. It takes the place of the recorded one.
    qdrant_minor "$unfinished" > /dev/null ||
        die "the volume's pending marker is not a version tag ('$unfinished'): it was edited by hand; put the version that was being started into .docintel-qdrant-version.pending"
    echo "A first start of Qdrant $unfinished did not finish; starting it again."
    [ -z "$from" ] || [ "$from" = "$recorded" ] || [ "$from" = "$unfinished" ] ||
        die "the volume records ${recorded:-nothing} and a start of $unfinished; --from $from contradicts it"
    from="$unfinished"
elif [ -n "$recorded" ]; then
    if [ -n "$from" ] && [ "$from" != "$recorded" ]; then
        die "the volume records $recorded; --from $from contradicts it"
    fi
    from="$recorded"
fi

if [ -z "$from" ]; then
    # Nothing recorded: fine on an empty volume, and otherwise a question only the operator
    # can answer. The qdrant container's image is no answer: after a refused start the
    # container already carries the pinned image.
    verdict=0
    guard check || verdict=$?
    case "$verdict" in
        0) echo "The volume holds no collections: nothing to upgrade."; exit 0 ;;
        1) die "pass the version this volume last ran with: $0 --from vX.Y.Z" ;;
        *) die "the storage check could not run (exit $verdict): docker compose logs qdrant" ;;
    esac
fi

if [ "$(qdrant_minor "$from")" -gt "$(qdrant_minor "$target")" ]; then
    die "the volume was written by $from, newer than the $target docker-compose.yml pins: Qdrant cannot go back"
fi
steps=$(qdrant_upgrade_steps "$from" "$target") || exit 1
if [ -z "$recorded" ] && [ -z "$unfinished" ]; then
    guard adopt "$from" || die "could not record $from in the volume"
    echo "Recorded $from as the version of this volume."
fi
if [ -z "$steps" ] && [ -z "$unfinished" ]; then
    echo "Qdrant $from -> $target: nothing to upgrade."
    exit 0
fi

echo "Stopping the services that use Qdrant: $QDRANT_CLIENTS"
# shellcheck disable=SC2086
compose stop $QDRANT_CLIENTS >&2 || true

# One snapshot of every collection, downloaded. Fails rather than leave one out.
snapshot_all() {
    local directory="$1" listing names name answer snapshot
    listing=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections") || return 1
    names=$(printf '%s' "$listing" |
        python3 -c 'import sys, json; print("\n".join(sorted(c["name"] for c in json.load(sys.stdin)["result"]["collections"])))') || return 1
    mkdir -p "$directory"
    for name in $names; do
        answer=$(qdrant_curl -sf --max-time 1800 -X POST "$QDRANT_URL/collections/$name/snapshots?wait=true") || return 1
        snapshot=$(printf '%s' "$answer" | python3 -c 'import sys, json; print(json.load(sys.stdin)["result"]["name"])') || return 1
        qdrant_curl -sf --max-time 1800 "$QDRANT_URL/collections/$name/snapshots/$snapshot" -o "$directory/$name.snapshot" || return 1
        # The file is what Qdrant made: its SHA-256 where Qdrant gives one, and never empty.
        printf '%s' "$answer" | python3 -c '
import hashlib, json, sys
expected = json.load(sys.stdin)["result"].get("checksum")
digest = hashlib.sha256()
size = 0
with open(sys.argv[1], "rb") as file:
    for block in iter(lambda: file.read(1 << 20), b""):
        digest.update(block)
        size += len(block)
sys.exit(0 if size > 0 and expected in (None, digest.hexdigest()) else 1)' "$directory/$name.snapshot" || return 1
        echo "  $directory/$name.snapshot"
    done
}

# Ends the run when the counts are not the reference's.
compare_at() {
    local version="$1" now
    now=$(point_counts) || die "could not count the points at $QDRANT_URL as $version"
    if [ "$now" != "$reference" ]; then
        echo "upgrade-qdrant: point counts differ at $version (reference first):" >&2
        diff <(printf '%s\n' "$reference") <(printf '%s\n' "$now") >&2 || true
        die "stopped. Qdrant is left running as $version; see the runbook row on a failed Qdrant upgrade before starting anything."
    fi
    echo "Qdrant $version: serving, point counts unchanged."
}

start_as "$from"
reference=$(guard baseline-show) || die "could not read the reference kept in the volume"
if [ -n "$reference" ]; then
    echo "An earlier run stopped part way: comparing with the counts it kept, and taking no new snapshots."
    compare_at "$from"
else
    reference=$(point_counts) || die "could not count the points at $QDRANT_URL"
    if [ -n "$reference" ]; then
        snapshots="$PROJECT_DIR/backups/qdrant-upgrade-$(date -u +%Y%m%dT%H%M%SZ)"
        echo "Snapshots of Qdrant $from (they restore into ${from%.*}.x or the next minor only):"
        snapshot_all "$snapshots" || die "a snapshot failed; nothing has been upgraded"
    fi
    printf '%s\n' "$reference" | guard baseline-save || die "could not keep the reference in the volume"
fi
echo "Qdrant $from: $(printf '%s' "$reference" | grep -c . || true) collections."

for version in $steps; do
    start_as "$version"
    compare_at "$version"
done
guard baseline-clear || true
echo "Done. Start everything on the new version with: ./scripts/start.sh --build"
