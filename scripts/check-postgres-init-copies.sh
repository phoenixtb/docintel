#!/usr/bin/env bash
# Fails when a module's copy of the Postgres init scripts differs from config/postgres.
# Tests must not read files outside their module, so admin-service keeps copies under
# src/test/resources/postgres-init and initialises its migration-test database from them
# (AdminSchemaMigrationTest); this keeps the copies honest. Compose mounts the whole of
# config/postgres as /docker-entrypoint-initdb.d, and initdb runs every top-level *.sh and
# *.sql there, so every such file is compared, and a copy directory may hold nothing else.
# Run from anywhere; used by CI.
set -euo pipefail

cd "$(dirname "$0")/.."

source_dir="config/postgres"
copies=("services/admin-service/src/test/resources/postgres-init")

list_init_files() {
    find "$1" -maxdepth 1 -type f \( -name '*.sh' -o -name '*.sql' \) -exec basename {} \; | LC_ALL=C sort
}

expected=$(list_init_files "$source_dir")
if [ -z "$expected" ]; then
    echo "no *.sh or *.sql files in $source_dir" >&2
    exit 1
fi

status=0
for dir in "${copies[@]}"; do
    actual=$(list_init_files "$dir")
    if [ "$actual" != "$expected" ]; then
        echo "$dir must hold exactly the init files of $source_dir:" >&2
        diff <(printf '%s\n' "$expected") <(printf '%s\n' "$actual") >&2 || true
        status=1
    fi
    while IFS= read -r file; do
        [ -f "${dir}/${file}" ] || continue
        if ! diff -u "${source_dir}/${file}" "${dir}/${file}"; then
            echo "${dir}/${file} differs from ${source_dir}/${file}; copy it over" >&2
            status=1
        fi
    done <<< "$expected"
done
if [ "$status" -eq 0 ]; then
    echo "postgres init copies match $source_dir: $(echo "$expected" | tr '\n' ' ')"
fi
exit "$status"
