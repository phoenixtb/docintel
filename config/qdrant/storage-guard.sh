#!/bin/bash
# ==============================================================================
# Keeps Qdrant from being started on storage it cannot read.
#
# Qdrant reads the storage of the previous minor version only, does not check
# this itself and keeps no version in its storage directory. So the version
# that last ran on a volume is recorded here, in a marker file inside it, and
# compared with the version about to start. Compose runs `check` before every
# start of Qdrant (service qdrant-storage-guard); scripts/upgrade-qdrant.sh
# uses the other commands.
#
#   check              allow or refuse QDRANT_VERSION on this storage; record it when allowed
#   show               print the recorded version, nothing when there is none
#   adopt <version>    record <version> for storage that has no marker yet
#   baseline-save      keep stdin as the upgrade's reference (point counts); never overwrites
#   baseline-show      print the reference, nothing when there is none
#   baseline-clear     remove the reference
#
# Exit codes: 0 allowed/done, 1 refused, 2 wrong use.
# ==============================================================================
set -u

STORAGE="${QDRANT_STORAGE_DIR:-/qdrant/storage}"
MARKER="$STORAGE/.docintel-qdrant-version"
BASELINE="$STORAGE/.docintel-qdrant-upgrade-baseline"

# Echoes the minor of a vX.Y.Z tag of the 1.x line; returns 1 for anything else.
minor_of() {
    if [[ "$1" =~ ^v1\.([0-9]+)\.[0-9]+$ ]]; then
        printf '%s' "${BASH_REMATCH[1]}"
    else
        return 1
    fi
}

has_collections() {
    [ -d "$STORAGE/collections" ] && [ -n "$(ls -A "$STORAGE/collections" 2>/dev/null)" ]
}

record() {
    printf '%s\n' "$1" > "$MARKER"
}

check() {
    local pinned="${QDRANT_VERSION:-}" pinned_minor stored stored_minor
    if ! pinned_minor=$(minor_of "$pinned"); then
        echo "qdrant-storage-guard: QDRANT_VERSION is not a version tag: '${pinned}'" >&2
        return 2
    fi

    if [ ! -f "$MARKER" ]; then
        if has_collections; then
            echo "qdrant-storage-guard: this volume holds collections and no record of the Qdrant version that wrote them." >&2
            echo "Qdrant ${pinned} is not started on it. Run: ./scripts/upgrade-qdrant.sh --from <the version it last ran with>" >&2
            return 1
        fi
        record "$pinned"
        return 0
    fi

    stored=$(head -1 "$MARKER")
    if ! stored_minor=$(minor_of "$stored"); then
        echo "qdrant-storage-guard: the recorded version is not a version tag: '${stored}' (${MARKER})" >&2
        return 1
    fi
    if [ "$stored_minor" -gt "$pinned_minor" ]; then
        echo "qdrant-storage-guard: this storage was written by Qdrant ${stored}; ${pinned} is older and cannot read it." >&2
        return 1
    fi
    if [ $((pinned_minor - stored_minor)) -gt 1 ]; then
        echo "qdrant-storage-guard: this storage was written by Qdrant ${stored}; ${pinned} is more than one minor version ahead." >&2
        echo "Qdrant ${pinned} is not started on it. Back up, then run: ./scripts/upgrade-qdrant.sh" >&2
        return 1
    fi
    record "$pinned"
}

case "${1:-check}" in
    check)
        check
        ;;
    show)
        if [ -f "$MARKER" ]; then head -1 "$MARKER"; fi
        ;;
    adopt)
        if ! minor_of "${2:-}" > /dev/null; then
            echo "qdrant-storage-guard: adopt needs a version tag such as v1.16.3" >&2
            exit 2
        fi
        if [ -f "$MARKER" ]; then
            echo "qdrant-storage-guard: a version is already recorded: $(head -1 "$MARKER")" >&2
            exit 1
        fi
        record "$2"
        ;;
    baseline-save)
        if [ -f "$BASELINE" ]; then
            echo "qdrant-storage-guard: a reference from an earlier upgrade run exists and is kept" >&2
            exit 1
        fi
        cat > "$BASELINE"
        ;;
    baseline-show)
        if [ -f "$BASELINE" ]; then cat "$BASELINE"; fi
        ;;
    baseline-clear)
        rm -f "$BASELINE"
        ;;
    *)
        echo "usage: storage-guard.sh check | show | adopt <version> | baseline-save | baseline-show | baseline-clear" >&2
        exit 2
        ;;
esac
