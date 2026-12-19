#!/bin/sh
# Inject runtime environment variables into the SPA config at container startup.
# The app needs one: where the gateway is. Sign-in is the gateway's, so no IdP setting.
set -eu

ENV_FILE="/usr/share/nginx/html/env-config.js"
HEADERS_FILE="/etc/nginx/security-headers.conf"

API_URL="${PUBLIC_API_URL:-http://localhost:8080}"

sed -i "s|__PUBLIC_API_URL__|${API_URL}|g" "$ENV_FILE"

# connect-src of the Content-Security-Policy: the one origin the app calls, scheme://host[:port]
# without a path. Anything else (no host, credentials in the URL, another scheme) would give a
# header the browser ignores or one that is not ours to write, so it stops the container.
origin() {
    printf '%s' "$1" | sed -n 's|^\(https\{0,1\}://[A-Za-z0-9.-]\{1,\}\(:[0-9]\{1,5\}\)\{0,1\}\)\([/?#].*\)\{0,1\}$|\1|p'
}
API_ORIGIN="$(origin "$API_URL")"
if [ -z "$API_ORIGIN" ]; then
    echo "PUBLIC_API_URL must be an http(s) URL of the form scheme://host[:port][/path]" >&2
    exit 1
fi
sed -i "s|__CSP_CONNECT_SRC__|${API_ORIGIN}|g" "$HEADERS_FILE"

exec "$@"
