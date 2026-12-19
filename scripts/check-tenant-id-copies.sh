#!/usr/bin/env bash
# Fails when the services that check a tenant id's shape disagree on the rule or on its tests.
# docs/contracts/tenant-id.md fixes the rule; each service that checks it keeps its own
# TenantId.kt and TenantIdTest.kt (there is no shared Kotlin module). The copies must be equal
# apart from the package line. Run from anywhere; used by CI.
set -euo pipefail

cd "$(dirname "$0")/.."

check() {
    local source_file="$1"
    shift
    local status=0
    for copy in "$@"; do
        if [ ! -f "$copy" ]; then
            echo "$copy is missing; copy $source_file over and set its package" >&2
            status=1
        elif ! diff -u <(grep -v '^package ' "$source_file") <(grep -v '^package ' "$copy"); then
            echo "$copy differs from $source_file beyond the package line" >&2
            status=1
        fi
    done
    return "$status"
}

status=0
check "services/api-gateway/src/main/kotlin/com/docintel/gateway/filter/TenantId.kt" \
    "services/admin-service/src/main/kotlin/com/docintel/admin/domain/TenantId.kt" \
    "services/document-service/src/main/kotlin/com/docintel/document/domain/TenantId.kt" || status=1
check "services/api-gateway/src/test/kotlin/com/docintel/gateway/filter/TenantIdTest.kt" \
    "services/admin-service/src/test/kotlin/com/docintel/admin/domain/TenantIdTest.kt" \
    "services/document-service/src/test/kotlin/com/docintel/document/domain/TenantIdTest.kt" || status=1
if [ "$status" -eq 0 ]; then
    echo "TenantId and TenantIdTest copies match (3 services)"
fi
exit "$status"
