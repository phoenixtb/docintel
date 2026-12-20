#!/bin/bash
# ==============================================================================
# Keeps Qdrant from running on storage it cannot read.
#
# Qdrant reads the storage of the previous minor version only, does not check
# this itself and keeps no release version in its storage directory. So the
# version that last served a volume is recorded here, in a marker file inside
# it, and compared with the version about to start.
#
# The qdrant container starts through `run`: no way of starting the container
# goes around it (compose with or without dependencies, `docker start`, a
# restart). scripts/upgrade-qdrant.sh uses the other commands.
#
#   run <command…>     refuse, or start <command…> and record QDRANT_VERSION once it serves
#   check              the decision of `run` alone: exit 0 allowed, 1 refused; records nothing
#   show               print the recorded version, nothing when there is none
#   show-pending       print the version whose first start has not finished, if any
#   adopt <version>    record <version> for storage that has no record yet
#   baseline-save      keep stdin as an upgrade's reference (point counts); never overwrites
#   baseline-show      print the reference, nothing when there is none
#   baseline-clear     remove the reference
#
# Exit codes: 0 allowed/done, 1 refused, 2 wrong use.
# ==============================================================================
set -u

STORAGE="${QDRANT_STORAGE_DIR:-/qdrant/storage}"
MARKER="$STORAGE/.docintel-qdrant-version"
# The version being started for the first time on this storage. Qdrant converts storage
# while it loads, so between the start of a new minor and its first answer the storage is
# neither the recorded version's nor yet the new one's: only the new one may be started.
PENDING="$STORAGE/.docintel-qdrant-version.pending"
BASELINE="$STORAGE/.docintel-qdrant-upgrade-baseline"

say() {
    echo "qdrant-storage-guard: $*" >&2
}

# Echoes the minor of a vX.Y.Z tag of the 1.x line; returns 1 for anything else.
minor_of() {
    if [[ "$1" =~ ^v1\.([0-9]+)\.[0-9]+$ ]]; then
        printf '%s' "${BASH_REMATCH[1]}"
    else
        return 1
    fi
}

# 0: the volume holds a collection. 1: it holds none. 2: it could not be read.
has_collections() {
    local found
    [ -d "$STORAGE/collections" ] || return 1
    found=$(find "$STORAGE/collections" -mindepth 1 -maxdepth 1 -print -quit 2>/dev/null) || return 2
    [ -n "$found" ]
}

recorded() {
    if [ -f "$MARKER" ]; then head -1 "$MARKER" | tr -d '[:space:]'; fi
}

pending() {
    if [ -f "$PENDING" ]; then head -1 "$PENDING" | tr -d '[:space:]'; fi
}

# Whole or not at all: a half-written record would be refused by every command.
write_whole() {
    printf '%s\n' "$2" > "$1.tmp" && mv "$1.tmp" "$1"
}

record() {
    write_whole "$MARKER" "$1"
}

check() {
    local pinned="${QDRANT_VERSION:-}" pinned_minor stored stored_minor state
    if ! pinned_minor=$(minor_of "$pinned"); then
        say "QDRANT_VERSION is not a version tag: '${pinned}'"
        return 2
    fi

    stored=$(pending)
    if [ -n "$stored" ]; then
        if [ "$(minor_of "$stored")" = "$pinned_minor" ]; then
            return 0
        fi
        say "a first start of Qdrant ${stored} on this storage did not finish, so the storage may be partly converted."
        say "Qdrant ${pinned} is not started on it. Run: ./scripts/upgrade-qdrant.sh (it starts ${stored} again and goes on from there)"
        return 1
    fi

    if [ ! -f "$MARKER" ]; then
        has_collections
        state=$?
        if [ "$state" -eq 1 ]; then
            return 0
        fi
        if [ "$state" -eq 2 ]; then
            say "the storage directory cannot be read: ${STORAGE}/collections"
            return 1
        fi
        say "this volume holds collections and no record of the Qdrant version that wrote them."
        say "Qdrant ${pinned} is not started on it. Run: ./scripts/upgrade-qdrant.sh --from <the version it last ran with>"
        return 1
    fi

    stored=$(recorded)
    if ! stored_minor=$(minor_of "$stored"); then
        say "the recorded version is not a version tag: '${stored}' (${MARKER})"
        return 1
    fi
    if [ "$stored_minor" -gt "$pinned_minor" ]; then
        say "this storage was written by Qdrant ${stored}; ${pinned} is older and cannot read it."
        return 1
    fi
    if [ $((pinned_minor - stored_minor)) -gt 1 ]; then
        say "this storage was written by Qdrant ${stored}; ${pinned} is more than one minor version ahead."
        say "Qdrant ${pinned} is not started on it. Run: ./scripts/upgrade-qdrant.sh"
        return 1
    fi
}

# 0 when Qdrant answers /readyz with 200. It listens only after it has loaded, and so
# converted, every collection; the answer itself adds nothing on a single node. The port is
# Qdrant's default, which compose does not change.
serving() {
    local status=""
    exec 3<> "/dev/tcp/127.0.0.1/${QDRANT_HTTP_PORT:-6333}" || return 1
    printf 'GET /readyz HTTP/1.0\r\n\r\n' >&3
    read -r -t 5 status <&3
    exec 3<&- 3>&-
    [[ "$status" == *" 200"* ]]
}

# The version is recorded only once Qdrant serves the storage: a start that fails half
# way must not make the record say more than the storage holds.
record_when_serving() {
    local attempt
    # A peer that closes while the request is written must not end the wait.
    trap '' PIPE
    for attempt in $(seq 1 "${QDRANT_GUARD_ATTEMPTS:-720}"); do
        if serving 2>/dev/null; then
            # A reference left by an upgrade is over once Qdrant is started the ordinary way.
            # Before the record, so that whoever sees the record sees this done too.
            if [ -z "${QDRANT_UPGRADE_STEP:-}" ]; then rm -f "$BASELINE"; fi
            # The pending state ends only with the record written: without it the record
            # would name the older minor for storage this one has converted.
            if record "$QDRANT_VERSION"; then
                rm -f "$PENDING"
            else
                say "could not record ${QDRANT_VERSION} in ${STORAGE} (is the volume full?); it stays pending"
            fi
            return 0
        fi
        sleep "${QDRANT_GUARD_INTERVAL:-5}"
    done
    say "Qdrant did not answer /readyz; the recorded version stays $(recorded)"
}

case "${1:-}" in
    run)
        shift
        [ "$#" -ge 1 ] || { say "run needs the command that starts Qdrant"; exit 2; }
        check || exit $?
        if [ "$(minor_of "$(recorded)")" != "$(minor_of "$QDRANT_VERSION")" ]; then
            write_whole "$PENDING" "$QDRANT_VERSION" || { say "the storage directory cannot be written"; exit 1; }
        fi
        # Runs beside Qdrant, as a second child of the image's entrypoint, and ends on its own.
        record_when_serving &
        exec "$@"
        ;;
    check)
        check
        ;;
    show)
        if [ -f "$MARKER" ]; then echo "$(recorded)"; fi
        ;;
    show-pending)
        if [ -f "$PENDING" ]; then echo "$(pending)"; fi
        ;;
    adopt)
        if ! minor_of "${2:-}" > /dev/null; then
            say "adopt needs a version tag such as v1.16.3"
            exit 2
        fi
        if [ -f "$MARKER" ]; then
            say "a version is already recorded: $(recorded)"
            exit 1
        fi
        record "$2"
        ;;
    baseline-save)
        if [ -f "$BASELINE" ]; then
            say "a reference from an earlier upgrade run exists and is kept"
            exit 1
        fi
        cat > "$BASELINE.tmp" && mv "$BASELINE.tmp" "$BASELINE"
        ;;
    baseline-show)
        if [ -f "$BASELINE" ]; then cat "$BASELINE"; fi
        ;;
    baseline-clear)
        rm -f "$BASELINE"
        ;;
    *)
        echo "usage: storage-guard.sh run <command…> | check | show | show-pending | adopt <version> | baseline-save | baseline-show | baseline-clear" >&2
        exit 2
        ;;
esac
