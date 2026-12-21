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
# The configurations config/alertmanager/start.sh writes: with a token (the bundled ntfy server,
# or another destination with ALERT_WEBHOOK_TOKEN) and without one.
for env in "-e NTFY_ALERT_TOKEN=tk_check" "-e ALERT_WEBHOOK_URL=https://hooks.example/alerts"; do
    # shellcheck disable=SC2086 # $env is two words on purpose
    docker run --rm --entrypoint /bin/sh $env -e ALERTMANAGER_WORK_DIR=/tmp/w -e ALERTMANAGER_BIN=/bin/true \
        -v "$ROOT/config/alertmanager:/etc/alertmanager:ro" "$ALERTMANAGER_IMAGE" \
        -c "mkdir -p /tmp/w && sh /etc/alertmanager/start.sh && /bin/amtool check-config /tmp/w/alertmanager.yml"
done

# Where each severity is delivered: critical to the urgent receiver, anything else to the default.
docker run --rm --entrypoint /bin/sh -e NTFY_ALERT_TOKEN=tk_check -e ALERTMANAGER_WORK_DIR=/tmp/w -e ALERTMANAGER_BIN=/bin/true \
    -v "$ROOT/config/alertmanager:/etc/alertmanager:ro" "$ALERTMANAGER_IMAGE" -c '
        mkdir -p /tmp/w && sh /etc/alertmanager/start.sh
        amtool config routes test --config.file=/tmp/w/alertmanager.yml --verify.receivers=operators-urgent severity=critical alertname=X job=y
        amtool config routes test --config.file=/tmp/w/alertmanager.yml --verify.receivers=operators severity=warning alertname=X job=y'

# The ntfy server as configured: it starts, refuses anonymous publishing, and takes Alertmanager's
# webhook JSON from the token's user.
NTFY_IMAGE="$(image_of binwiederhier/ntfy)"
token="tk_$(openssl rand -hex 15 | cut -c1-29)"
# The cache and auth folders are volumes in docker-compose.yml; here they are throwaway.
ntfy=$(docker run -d -p 127.0.0.1::80 --tmpfs /var/cache/ntfy --tmpfs /var/lib/ntfy \
    -e "NTFY_AUTH_TOKENS=alertmanager:${token}:check" \
    -v "$ROOT/config/ntfy/server.yml:/etc/ntfy/server.yml:ro" "$NTFY_IMAGE" serve)
trap 'docker rm -f "$ntfy" >/dev/null 2>&1 || true' EXIT
port=$(docker port "$ntfy" 80/tcp | head -1 | sed 's/.*://')
healthy=no
for _ in $(seq 1 30); do
    if curl -fs "http://127.0.0.1:${port}/v1/health" 2>/dev/null | grep -q '"healthy":true'; then healthy=yes; break; fi
    sleep 1
done
if [[ "$healthy" != yes ]]; then
    echo "error: ntfy did not start with config/ntfy/server.yml:" >&2
    docker logs "$ntfy" 2>&1 | tail -20 >&2
    exit 1
fi
payload='{"status":"firing","receiver":"operators","alerts":[{"status":"firing","labels":{"alertname":"Check","severity":"critical"},"annotations":{},"startsAt":"2026-01-01T00:00:00Z","endsAt":"0001-01-01T00:00:00Z","generatorURL":""}]}'
topic="http://127.0.0.1:${port}/docintel-alerts?template=alertmanager"
anonymous=$(curl -s -o /dev/null -w '%{http_code}' -X POST -d "$payload" "$topic")
published=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer ${token}" -d "$payload" "$topic&priority=urgent")
title=$(curl -fs "http://127.0.0.1:${port}/docintel-alerts/json?poll=1" | grep -o '"title":"[^"]*"' | head -1)
echo "ntfy: anonymous publish ${anonymous}, alertmanager publish ${published}, ${title}"
if [[ "$anonymous" != 403 || "$published" != 200 || "$title" != *"Alert: Check"* ]]; then
    echo "error: the ntfy server does not take alerts as configured" >&2
    exit 1
fi
