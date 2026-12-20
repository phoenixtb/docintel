#!/usr/bin/env bash
# ==============================================================================
# Brings an existing Qdrant volume up to the version docker-compose.yml pins.
#
#   scripts/upgrade-qdrant.sh                   # upgrade, one minor at a time
#   scripts/upgrade-qdrant.sh --from v1.16.3    # for a volume with no recorded version
#   scripts/upgrade-qdrant.sh --check           # exit 0: nothing to step through, 3: stepping needed
#
# Qdrant reads the storage of the previous minor only. A volume written by a
# version several minors older is started once with the last release of each
# minor in between (QDRANT_RELEASES in scripts/lib/qdrant.sh). Compose refuses
# to start Qdrant on such a volume (service qdrant-storage-guard), which is what
# sends an operator here.
#
# The version a volume was written by is the one recorded in it
# (config/qdrant/storage-guard.sh). A volume from before that record existed has
# none, and the version has to be given with --from: the release whose
# docker-compose.yml the installation last ran (v1.16.3 before this script existed).
#
# Before the first step the script stops the services that write to Qdrant and
# keeps every collection's exact point count in the volume. After each step it
# waits until Qdrant reports the expected version and every collection is green,
# and compares the counts with that reference. A run that found a difference
# leaves the reference in place, so a second run compares with the same numbers.
#
# A step cannot be undone, and a snapshot restores only into the minor that
# wrote it or the next one: take a backup first (scripts/backup.sh).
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

check_only=false
from=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --check) check_only=true ;;
        --from)
            [ "$#" -ge 2 ] || { echo "usage: $0 [--check] [--from vX.Y.Z]" >&2; exit 2; }
            from="$2"
            shift
            ;;
        *) echo "usage: $0 [--check] [--from vX.Y.Z]" >&2; exit 2 ;;
    esac
    shift
done
if [ -n "$from" ] && ! qdrant_minor "$from" > /dev/null; then
    echo "--from needs a version tag such as v1.16.3, got: $from" >&2
    exit 2
fi

# The compose file chain start.sh uses (GPU and DOCINTEL_DATA_DIR overlays): with the base
# file alone, a volume that the storage overlay binds to a host directory would be replaced
# by an empty named one.
set -a
# shellcheck source=../config/defaults.env
source "$PROJECT_DIR/config/defaults.env"
# shellcheck disable=SC1091
[ -f "$PROJECT_DIR/.env" ] && source "$PROJECT_DIR/.env"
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

# storage-guard.sh on the volume, without starting anything else.
guard() {
    compose run --rm --no-deps -T qdrant-storage-guard "$@"
}

target=$(grep -E '^[[:space:]]+image: qdrant/qdrant:' docker-compose.yml | sed 's/.*qdrant\/qdrant://' | sort -u)
qdrant_minor "$target" > /dev/null || die "docker-compose.yml does not pin one Qdrant version tag: '$target'"

recorded=$(guard show) || die "could not read the version recorded in the volume"
if [ -n "$recorded" ]; then
    if [ -n "$from" ] && [ "$from" != "$recorded" ]; then
        die "the volume records $recorded; --from $from contradicts it"
    fi
    from="$recorded"
fi

if [ -z "$from" ]; then
    # Nothing recorded: fine on an empty volume, where the guard records the pinned version
    # itself, and otherwise a question only the operator can answer. The qdrant container's
    # image is no answer: a refused start has already recreated it with the pinned image.
    if guard check; then
        echo "The volume holds no collections: nothing to upgrade."
        exit 0
    fi
    die "pass the version this volume last ran with: $0 --from vX.Y.Z"
fi

steps=$(qdrant_upgrade_steps "$from" "$target") || exit 1
step_count=$(printf '%s' "$steps" | grep -c . || true)
if $check_only; then
    if [ "$step_count" -le 1 ]; then
        echo "Qdrant $from -> $target: nothing to step through."
        exit 0
    fi
    echo "Qdrant storage is at $from and docker-compose.yml pins $target: run scripts/upgrade-qdrant.sh" >&2
    exit 3
fi
if [ -z "$recorded" ]; then
    guard adopt "$from" || die "could not record $from in the volume"
    echo "Recorded $from as the version of this volume."
fi
if [ "$step_count" -eq 0 ]; then
    echo "Qdrant $from -> $target: nothing to upgrade."
    exit 0
fi

# "<collection> <exact point count>" a line, sorted. Fails when Qdrant cannot be asked:
# an empty answer must never compare equal to another empty answer.
point_counts() {
    local listing names name answer count
    listing=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections") || return 1
    names=$(printf '%s' "$listing" |
        python3 -c 'import sys, json; print("\n".join(sorted(c["name"] for c in json.load(sys.stdin)["result"]["collections"])))') || return 1
    for name in $names; do
        answer=$(qdrant_curl -sf --max-time 120 -X POST "$QDRANT_URL/collections/$name/points/count" \
            -H 'content-type: application/json' -d '{"exact": true}') || return 1
        count=$(printf '%s' "$answer" | python3 -c 'import sys, json; print(json.load(sys.stdin)["result"]["count"])') || return 1
        echo "$name $count"
    done
}

# Returns 0 once Qdrant answers as <version> and every collection is green.
ready_as() {
    local want="${1#v}" answer names name
    answer=$(qdrant_curl -sf --max-time 10 "$QDRANT_URL/") || return 1
    printf '%s' "$answer" | python3 -c 'import sys, json; sys.exit(0 if json.load(sys.stdin)["version"] == sys.argv[1] else 1)' "$want" || return 1
    answer=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections") || return 1
    names=$(printf '%s' "$answer" |
        python3 -c 'import sys, json; print("\n".join(c["name"] for c in json.load(sys.stdin)["result"]["collections"]))') || return 1
    for name in $names; do
        answer=$(qdrant_curl -sf --max-time 30 "$QDRANT_URL/collections/$name") || return 1
        printf '%s' "$answer" | python3 -c 'import sys, json; sys.exit(0 if json.load(sys.stdin)["result"]["status"] == "green" else 1)' || return 1
    done
}

override=$(mktemp)
trap 'rm -f "$override"' EXIT

# Starts Qdrant as <version> on the volume and waits until it serves every collection.
start_as() {
    local version="$1" attempt
    cat > "$override" <<YAML
services:
  qdrant-storage-guard:
    image: qdrant/qdrant:${version}
    environment:
      - QDRANT_VERSION=${version}
  qdrant:
    image: qdrant/qdrant:${version}
YAML
    compose -f "$override" up -d --wait qdrant >&2 || die "Qdrant $version did not start: docker compose logs qdrant qdrant-storage-guard"
    for attempt in $(seq 1 "${QDRANT_READY_ATTEMPTS:-60}"); do
        if ready_as "$version"; then
            return 0
        fi
        sleep "${QDRANT_READY_INTERVAL:-5}"
    done
    die "Qdrant $version is up but does not report every collection green at $QDRANT_URL (is the API key right, is the port bound to localhost?)"
}

echo "Stopping the services that use Qdrant: $QDRANT_CLIENTS"
# shellcheck disable=SC2086
compose stop $QDRANT_CLIENTS >&2 || true

start_as "$from"
reference=$(guard baseline-show) || die "could not read the reference kept in the volume"
if [ -n "$reference" ]; then
    echo "Comparing with the reference an earlier run kept."
else
    reference=$(point_counts) || die "could not count the points at $QDRANT_URL"
    printf '%s\n' "$reference" | compose run --rm --no-deps -T -i qdrant-storage-guard baseline-save ||
        die "could not keep the reference in the volume"
fi
echo "Qdrant $from: $(printf '%s' "$reference" | grep -c . || true) collections."

for version in $steps; do
    start_as "$version"
    now=$(point_counts) || die "could not count the points at $QDRANT_URL after the step to $version"
    if [ "$now" != "$reference" ]; then
        echo "upgrade-qdrant: point counts differ at $version (reference first):" >&2
        diff <(printf '%s\n' "$reference") <(printf '%s\n' "$now") >&2 || true
        die "stopped. Qdrant is left running as $version; restore the backup into a new volume (runbook)."
    fi
    echo "Qdrant $version: every collection green, point counts unchanged."
done
guard baseline-clear || true
echo "Done. Start everything on the new version with: ./scripts/start.sh --build"
