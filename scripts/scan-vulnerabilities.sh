#!/usr/bin/env bash
# Vulnerability scan with Trivy, the same way locally and in CI.
#
#   scripts/scan-vulnerabilities.sh locks            # every uv.lock and package-lock.json shipped in an image
#   scripts/scan-vulnerabilities.sh image <ref>      # a built image: OS packages, JARs, Python packages
#
# Fails on a HIGH or CRITICAL finding that has a fix and is not listed, with an
# expiry date and a reason, in .trivyignore.yaml. Findings without a fix do not
# fail: nothing in this repository can be changed to remove them.
#
# Trivy runs from its image, pinned by version and digest, so nothing is
# installed on the machine and the scanner is the same everywhere. Its
# vulnerability database is downloaded from the public registries on each run
# unless TRIVY_CACHE_DIR points at a directory that already holds it.
set -euo pipefail

TRIVY_IMAGE="aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36"

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cache_dir="${TRIVY_CACHE_DIR:-${HOME}/.cache/trivy}"
mkdir -p "$cache_dir"

common=(--scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1
        --ignorefile /repo/.trivyignore.yaml --no-progress)

usage() {
    sed -n '2,6p' "$0" | sed 's/^# \{0,1\}//' >&2
    exit 2
}

case "${1:-}" in
    locks)
        [ "$#" -eq 1 ] || usage
        # tests/ holds the integration harness's lock: it runs against the stack,
        # it is not part of any image. Development dependencies are included: the
        # web UI's framework and bundler are declared as such, and they produce
        # (and partly are) the code the browser runs.
        docker run --rm \
            -v "$cache_dir":/root/.cache/trivy \
            -v "$repo_root":/repo:ro \
            "$TRIVY_IMAGE" fs "${common[@]}" \
            --include-dev-deps \
            --skip-dirs /repo/tests \
            --skip-dirs '**/node_modules' --skip-dirs '**/.venv' --skip-dirs '**/build' \
            /repo
        ;;
    image)
        [ "$#" -eq 2 ] || usage
        # --image-src docker: only an image in the local Docker is scanned. Without it
        # a tag that was never built is pulled from a registry and scanned instead.
        docker run --rm \
            -v "$cache_dir":/root/.cache/trivy \
            -v "$repo_root":/repo:ro \
            -v /var/run/docker.sock:/var/run/docker.sock:ro \
            "$TRIVY_IMAGE" image "${common[@]}" --image-src docker "$2"
        ;;
    *)
        usage
        ;;
esac
