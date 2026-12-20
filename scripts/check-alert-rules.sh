#!/usr/bin/env bash
# Checks the alerting configuration with the tools of the pinned images: the Prometheus rules
# parse and pass their unit tests (config/prometheus/tests/), and the Alertmanager
# configuration is valid. Run from anywhere; needs Docker.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
image_of() { grep -E "^\s+image: $1:" "$ROOT/docker-compose.yml" | head -1 | awk '{print $2}'; }
PROMETHEUS_IMAGE="$(image_of prom/prometheus)"
ALERTMANAGER_IMAGE="$(image_of prom/alertmanager)"
if [[ -z "$PROMETHEUS_IMAGE" || -z "$ALERTMANAGER_IMAGE" ]]; then
    echo "error: prom/prometheus or prom/alertmanager image not found in docker-compose.yml" >&2
    exit 1
fi

docker run --rm --entrypoint /bin/promtool -v "$ROOT/config/prometheus:/etc/prometheus:ro" \
    "$PROMETHEUS_IMAGE" check rules /etc/prometheus/rules/docintel.yml
docker run --rm --entrypoint /bin/promtool -v "$ROOT/config/prometheus:/etc/prometheus:ro" \
    "$PROMETHEUS_IMAGE" test rules /etc/prometheus/tests/docintel_test.yml
docker run --rm --entrypoint /bin/amtool -v "$ROOT/config/alertmanager:/etc/alertmanager:ro" \
    "$ALERTMANAGER_IMAGE" check-config /etc/alertmanager/alertmanager.yml
# The configuration as started with no webhook URL (docker-compose.yml cuts it the same way).
docker run --rm --entrypoint /bin/sh -v "$ROOT/config/alertmanager:/etc/alertmanager:ro" \
    "$ALERTMANAGER_IMAGE" -c "sed '/^ *webhook_configs:/,\$d' /etc/alertmanager/alertmanager.yml > /tmp/a.yml && /bin/amtool check-config /tmp/a.yml"
