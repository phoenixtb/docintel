#!/usr/bin/env bash
# ==============================================================================
# Brings an existing Qdrant volume up to the version docker-compose.yml pins.
#
#   scripts/upgrade-qdrant.sh           # upgrade, one minor at a time
#   scripts/upgrade-qdrant.sh --check   # exit 0 when no stepping is needed, 3 when it is
#
# Qdrant reads the storage of the previous minor only. A volume written by a
# version several minors older must be started once with each minor in between;
# starting it with the pinned version directly is not supported by Qdrant.
#
# The version the volume was written by is read from the existing qdrant
# container's image. With no container (a fresh install, or one removed with
# `docker compose down`) there is nothing to read and nothing is done: on a
# volume that outlived its container, pass the version: `--from v1.16.3`.
#
# After every step the script waits for Qdrant to be healthy and compares the
# exact point count of every collection with the count before the upgrade.
# Take a backup first (scripts/backup.sh): a step cannot be undone.
# ==============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
# shellcheck source=lib/qdrant.sh
source "$SCRIPT_DIR/lib/qdrant.sh"
cd "$PROJECT_DIR"

QDRANT_URL="${QDRANT_URL:-http://localhost:6333}"
check_only=false
from=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --check) check_only=true ;;
        --from) from="${2:?--from needs a version, e.g. v1.16.3}"; shift ;;
        *) echo "usage: $0 [--check] [--from vX.Y.Z]" >&2; exit 2 ;;
    esac
    shift
done

target=$(grep -E '^\s+image: qdrant/qdrant:' docker-compose.yml | sed 's/.*qdrant\/qdrant://')
if [ -z "$from" ]; then
    image=$(docker compose ps -a --format '{{.Image}}' qdrant 2>/dev/null | head -1)
    from="${image##*:}"
fi
if [ -z "$from" ]; then
    echo "No qdrant container exists, so there is no version to upgrade from."
    exit 0
fi

steps=$(qdrant_upgrade_steps "$from" "$target")
# One step is the ordinary case: `docker compose up` does it.
if [ "$(printf '%s\n' "$steps" | grep -c .)" -le 1 ]; then
    echo "Qdrant $from -> $target needs no stepping."
    exit 0
fi
if $check_only; then
    echo "Qdrant storage is at $from and docker-compose.yml pins $target: run scripts/upgrade-qdrant.sh" >&2
    exit 3
fi

# "<collection> <exact point count>" a line, sorted.
point_counts() {
    local names name count
    names=$(qdrant_curl -sf "$QDRANT_URL/collections" |
        python3 -c 'import sys, json; print("\n".join(sorted(c["name"] for c in json.load(sys.stdin)["result"]["collections"])))')
    for name in $names; do
        count=$(qdrant_curl -sf -X POST "$QDRANT_URL/collections/$name/points/count" \
            -H 'content-type: application/json' -d '{"exact": true}' |
            python3 -c 'import sys, json; print(json.load(sys.stdin)["result"]["count"])')
        echo "$name $count"
    done
}

override=$(mktemp)
trap 'rm -f "$override"' EXIT

# The counts are taken from the version the volume was written by.
printf 'services:\n  qdrant:\n    image: qdrant/qdrant:%s\n' "$from" > "$override"
docker compose -f docker-compose.yml -f "$override" up -d --wait qdrant > /dev/null
before=$(point_counts)
echo "Qdrant $from, $(printf '%s\n' "$before" | grep -c .) collections."

for version in $steps; do
    printf 'services:\n  qdrant:\n    image: qdrant/qdrant:%s\n' "$version" > "$override"
    docker compose -f docker-compose.yml -f "$override" up -d --wait qdrant > /dev/null
    after=$(point_counts)
    if [ "$after" != "$before" ]; then
        echo "Point counts changed at $version. Stopping; restore the backup." >&2
        diff <(printf '%s\n' "$before") <(printf '%s\n' "$after") >&2 || true
        exit 1
    fi
    echo "Qdrant $version: healthy, point counts unchanged."
done
echo "Done. Start the rest with ./scripts/start.sh."
