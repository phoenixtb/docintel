#!/usr/bin/env bash
# Fails when a module's copy of the internal-auth test vectors differs from the contract's.
# docs/contracts/internal-auth.vectors.json holds tokens every signer and verifier of the
# internal identity token must agree on (docs/contracts/internal-auth.md). Tests must not read
# files outside their module, so each module that signs or verifies keeps a copy; this keeps
# the copies honest. Run from anywhere; used by CI.
set -euo pipefail

cd "$(dirname "$0")/.."

source_file="docs/contracts/internal-auth.vectors.json"
copies=(
    "lib/docintel-common/tests/fixtures/internal-auth.vectors.json"
    "services/api-gateway/src/test/resources/internal-auth.vectors.json"
    "services/document-service/src/test/resources/internal-auth.vectors.json"
    "services/admin-service/src/test/resources/internal-auth.vectors.json"
)

status=0
for copy in "${copies[@]}"; do
    if [ ! -f "$copy" ]; then
        echo "$copy is missing; copy $source_file over" >&2
        status=1
    elif ! diff -u "$source_file" "$copy"; then
        echo "$copy differs from $source_file; copy it over" >&2
        status=1
    fi
done
if [ "$status" -eq 0 ]; then
    echo "internal-auth vector copies match $source_file (${#copies[@]} copies)"
fi
exit "$status"
