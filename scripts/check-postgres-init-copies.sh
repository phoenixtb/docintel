#!/usr/bin/env bash
# Fails when a module's copy of the Postgres init scripts differs from config/postgres.
# Tests must not read files outside their module, so admin-service keeps copies under
# src/test/resources/postgres-init and initialises its migration-test database from them
# (AdminSchemaMigrationTest); this keeps the copies honest. Run from anywhere; used by CI.
set -euo pipefail

cd "$(dirname "$0")/.."

copies=("services/admin-service/src/test/resources/postgres-init")
files=("00-roles.sh" "init.sql")

status=0
for dir in "${copies[@]}"; do
    for file in "${files[@]}"; do
        if ! diff -u "config/postgres/${file}" "${dir}/${file}"; then
            echo "${dir}/${file} differs from config/postgres/${file}; copy it over" >&2
            status=1
        fi
    done
done
[ "$status" -eq 0 ] && echo "postgres init copies match config/postgres"
exit "$status"
