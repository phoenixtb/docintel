#!/bin/sh
# ZITADEL_ACTIONS_SIGNING_KEY, ZITADEL_SERVICE_ACCOUNT_PAT and ZITADEL_PROJECT_ID
# arrive via docker-compose env_file (config/zitadel/actions.env) — no shared volume.
set -e
exec "$@"
