#!/bin/bash
# DocIntel Stop Script
# ====================
# Stops all containers but keeps them (fast restart with start.sh)
#
# Usage:
#   ./scripts/stop.sh

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
cd "$PROJECT_DIR"

# compose refuses to load a project whose env_file is missing (a checkout that has
# not run start.sh since the Zitadel env files were split).
# shellcheck source=lib/zitadel_env.sh
source "$SCRIPT_DIR/lib/zitadel_env.sh"
ensure_zitadel_env_files

echo "================================================"
echo "Stopping DocIntel"
echo "================================================"
echo ""
echo "Stopping all containers (keeping them for fast restart)..."

docker compose stop

echo ""
echo "Done! All containers stopped."
echo ""
echo "Commands:"
echo "  ./scripts/start.sh      # Start again (fast - containers already exist)"
echo "  ./scripts/cleanup.sh    # Remove containers (next start will be slower)"
echo ""
