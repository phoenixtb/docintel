#!/bin/sh
# Starts Alertmanager with its webhook destination filled in (docs/adr/0018-alerts-to-ntfy.md).
#
# Alertmanager reads no environment variables: the URLs and the token are written to the files
# alertmanager.yml names (url_file, credentials_file), readable by this user only.
#   ALERT_WEBHOOK_URL unset or empty -> the bundled ntfy server, with NTFY_ALERT_TOKEN.
#   ALERT_WEBHOOK_URL set            -> that URL, with ALERT_WEBHOOK_TOKEN if any: the bundled
#                                       server's token is never sent anywhere else.
# Critical alerts go to the same URL with priority=urgent (ntfy's alertmanager template sets no
# priority). With no token the lines marked "# token" are left out.
# ALERTMANAGER_CONFIG_IN, ALERTMANAGER_WORK_DIR and ALERTMANAGER_BIN exist for tests; the work
# directory is put into a sed expression, so it may not contain "|" or "&".
set -eu
umask 077

in=${ALERTMANAGER_CONFIG_IN:-/etc/alertmanager/alertmanager.yml}
work=${ALERTMANAGER_WORK_DIR:-/tmp}
bundled='http://ntfy/docintel-alerts?template=alertmanager'

if [ -n "${ALERT_WEBHOOK_URL:-}" ]; then
    url=$ALERT_WEBHOOK_URL
    token=${ALERT_WEBHOOK_TOKEN:-}
else
    url=$bundled
    token=${NTFY_ALERT_TOKEN:-}
fi
unset ALERT_WEBHOOK_URL ALERT_WEBHOOK_TOKEN NTFY_ALERT_TOKEN

# The priority goes into the query, before any #fragment; a URL that sets one keeps it.
base=${url%%#*}
fragment=${url#"$base"}
case $base in
    *[?\&]priority=*) urgent=$url ;;
    *\?*) urgent="${base}&priority=urgent${fragment}" ;;
    *) urgent="${base}?priority=urgent${fragment}" ;;
esac
printf '%s' "$url" > "$work/alert_webhook_url"
printf '%s' "$urgent" > "$work/alert_webhook_url_urgent"

if [ -n "$token" ]; then
    printf '%s' "$token" > "$work/alert_webhook_token"
    sed "s|/tmp/|$work/|" "$in" > "$work/alertmanager.yml"
else
    rm -f "$work/alert_webhook_token"
    sed -e '/# token$/d' -e "s|/tmp/|$work/|" "$in" > "$work/alertmanager.yml"
fi

# --cluster.listen-address= : one instance, no gossip port.
exec "${ALERTMANAGER_BIN:-/bin/alertmanager}" --config.file="$work/alertmanager.yml" \
    --storage.path=/alertmanager --cluster.listen-address=
