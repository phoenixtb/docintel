#!/bin/bash
# scripts/lib/setup-common.sh
# ============================
# Engine-agnostic setup steps shared by all setup scripts (setup.sh, setup-lmforge.sh, etc.).
#
# Usage — source this from an engine-specific setup script:
#   source "$SCRIPT_DIR/lib/setup-common.sh"
#
# Then call the functions you need:
#   setup_common_prereqs        — check docker, compose, tofu, jq, openssl, curl
#   setup_common_zitadel_keys   — generate RSA key pair for Zitadel System API
#   setup_common_env            — create .env, generated secrets, Zitadel env-file stubs
#   setup_common_docker_pull    — docker compose pull
#
# Requires: PROJECT_DIR to be set by the caller before sourcing.

# Guard against double-sourcing
[ -n "$_SETUP_COMMON_LOADED" ] && return 0
_SETUP_COMMON_LOADED=1

# shellcheck source=zitadel_env.sh
source "$(dirname "${BASH_SOURCE[0]}")/zitadel_env.sh"

# ── Colours & helpers ──────────────────────────────────────────────────────────

GREEN='\033[0;32m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
BOLD='\033[1m'
NC='\033[0m'

ok()   { echo -e "  ${GREEN}✓${NC} $*"; }
warn() { echo -e "  ${YELLOW}⚠${NC}  $*"; }
fail() { echo -e "  ${RED}✗${NC} $*" >&2; exit 1; }

check_cmd() {
    local cmd="$1" install_hint="$2"
    if command -v "$cmd" &>/dev/null; then
        ok "$cmd"
    else
        echo "  ✗ $cmd — not found"
        [ -n "$install_hint" ] && echo "    Install: $install_hint"
        prereq_ok=false
    fi
}

# ── setup_common_prereqs ───────────────────────────────────────────────────────
# Checks Docker, Docker Compose, tofu, jq, openssl, curl.
# Engine-specific checks (ollama/lmforge) are left to each setup script.

setup_common_prereqs() {
    echo ""
    echo "================================================"
    echo "Checking Prerequisites"
    echo "================================================"

    prereq_ok=true

    if [ "$(uname -s)" = "Linux" ]; then
        check_cmd docker "https://docs.docker.com/engine/install/ubuntu/ (Docker Engine + compose plugin)"
    else
        check_cmd docker "https://www.docker.com/products/docker-desktop/ or OrbStack"
    fi
    check_cmd tofu    "macOS: brew install opentofu | Linux: https://opentofu.org/docs/intro/install/"
    check_cmd jq      "macOS: brew install jq | Linux: apt install jq / yum install jq"
    check_cmd openssl "macOS: brew install openssl | Linux: apt install openssl"
    check_cmd curl    "macOS: brew install curl | Ubuntu: sudo apt install curl"

    if ! docker compose version &>/dev/null; then
        if [ "$(uname -s)" = "Linux" ]; then
            echo "  ✗ docker compose — plugin not available. Install: sudo apt install docker-compose-plugin"
        else
            echo "  ✗ docker compose — plugin not available. Update Docker Desktop."
        fi
        prereq_ok=false
    else
        ok "docker compose"
    fi

    # Select the Docker engine (OrbStack / Docker Desktop / Colima / …) up front.
    if [ -f "$PROJECT_DIR/scripts/lib/docker_context.sh" ]; then
        # shellcheck source=docker_context.sh
        source "$PROJECT_DIR/scripts/lib/docker_context.sh"
        ensure_docker_context
    fi

    if [ "$prereq_ok" = false ]; then
        echo ""
        echo "Install the missing tools above, then re-run setup."
        exit 1
    fi

    echo ""
}

# ── setup_common_zitadel_keys ─────────────────────────────────────────────────
# Generates RSA-4096 key pair for Zitadel System API JWT authentication.
# Idempotent — skips if keys already exist.

setup_common_zitadel_keys() {
    local key_dir="$PROJECT_DIR/config/zitadel"
    local private_key="$key_dir/system-api-private.pem"
    local public_key="$key_dir/system-api-public.pem"

    echo ""
    echo "================================================"
    echo "Zitadel System API Key Pair"
    echo "================================================"

    if [ ! -f "$private_key" ]; then
        echo "Generating RSA-4096 key pair..."
        openssl genrsa -out "$private_key" 4096 2>/dev/null
        openssl rsa -in "$private_key" -pubout -out "$public_key" 2>/dev/null
        chmod 600 "$private_key"
        ok "Private key: config/zitadel/system-api-private.pem (gitignored)"
        ok "Public key:  config/zitadel/system-api-public.pem"
    else
        ok "Key pair already exists — skipping."
    fi
}

# ── ensure_generated_secret ───────────────────────────────────────────────────
# ensure_generated_secret <env-file> <NAME>: keeps a non-empty NAME= as it is, otherwise
# writes a fresh 32-byte hex value (replacing an empty NAME= line or appending one).

ensure_generated_secret() {
    local env_file="$1" name="$2" secret
    if grep -q "^${name}=.\+" "$env_file" 2>/dev/null; then
        ok "$name already set — skipping."
        return 0
    fi
    secret=$(openssl rand -hex 32)
    if grep -q "^${name}=" "$env_file" 2>/dev/null; then
        sed -i.bak "s/^${name}=.*/${name}=${secret}/" "$env_file" && rm -f "$env_file.bak"
    else
        echo "${name}=${secret}" >> "$env_file"
    fi
    ok "Generated $name (32-byte hex) → .env"
}

# The token Alertmanager publishes to the bundled ntfy server with (config/ntfy/server.yml):
# ntfy takes only "tk_" and 29 more characters.
ensure_ntfy_alert_token() {
    local env_file="$1" token
    if grep -q "^NTFY_ALERT_TOKEN=.\+" "$env_file" 2>/dev/null; then
        ok "NTFY_ALERT_TOKEN already set — skipping."
        return 0
    fi
    token="tk_$(openssl rand -hex 15 | cut -c1-29)"
    if grep -q "^NTFY_ALERT_TOKEN=" "$env_file" 2>/dev/null; then
        sed -i.bak "s/^NTFY_ALERT_TOKEN=.*/NTFY_ALERT_TOKEN=${token}/" "$env_file" && rm -f "$env_file.bak"
    else
        echo "NTFY_ALERT_TOKEN=${token}" >> "$env_file"
    fi
    ok "Generated NTFY_ALERT_TOKEN → .env"
}

# ── Internal key pairs ────────────────────────────────────────────────────────
# EC P-256 pairs of the internal tokens (docs/contracts/internal-auth.md): a private key as
# base64 PKCS#8 DER, its public keys as comma-separated base64 SPKI DER.
#
#   ensure_identity_key_pair <env-file>   the gateway's pair. INTERNAL_IDENTITY_PRIVATE_KEY goes
#                                         to the gateway only, INTERNAL_IDENTITY_PUBLIC_KEYS to
#                                         the backends.
#   ensure_service_key_pairs <env-file>   one pair per caller of a backend: SERVICE_KEY_<NAME>
#                                         goes to that caller only, SERVICE_PUBKEYS_<NAME> to the
#                                         backends it calls (docker-compose.yml says which).
#
# An existing private key is kept. Its public key is added to the list if it is not there, so
# a list that also holds a previous key during a rotation is left as it is. A private key
# never appears in a command line: it travels through pipes and the env file.

# The callers that sign service tokens. OPERATOR is the person running seed-data.sh or the
# integration harness; its private key is given to no container.
SERVICE_KEY_NAMES="ADMIN DOCUMENT INGESTION DATA_LOADER OPERATOR"

_set_env_line() {
    local env_file="$1" name="$2" value="$3" tmp
    tmp=$(mktemp "${env_file}.XXXXXX")
    grep -v "^${name}=" "$env_file" > "$tmp" 2>/dev/null || true
    printf '%s=%s\n' "$name" "$value" >> "$tmp"
    chmod 600 "$tmp"
    mv "$tmp" "$env_file"
}

# _ensure_key_pair <env-file> <private-var> <public-list-var>
_ensure_key_pair() {
    local env_file="$1" private_var="$2" public_var="$3" private public listed
    private=$(grep -E "^${private_var}=.+" "$env_file" 2>/dev/null | head -1 | cut -d= -f2-)
    if [ -z "$private" ]; then
        private=$(openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null \
            | openssl pkcs8 -topk8 -nocrypt -outform DER 2>/dev/null | base64 | tr -d '\n')
        [ -n "$private" ] || { echo "could not generate $private_var (openssl)" >&2; return 1; }
        _set_env_line "$env_file" "$private_var" "$private"
        ok "Generated $private_var (EC P-256) → .env"
    else
        ok "$private_var already set — skipping."
    fi

    public=$(printf '%s' "$private" | base64 -d 2>/dev/null \
        | openssl pkey -inform DER -pubout -outform DER 2>/dev/null | base64 | tr -d '\n')
    [ -n "$public" ] || { echo "$private_var in $env_file is not a PKCS#8 DER key" >&2; return 1; }

    listed=$(grep -E "^${public_var}=" "$env_file" 2>/dev/null | head -1 | cut -d= -f2-)
    case ",$listed," in
        *",$public,"*) ok "$public_var already holds the key — skipping." ;;
        *)
            _set_env_line "$env_file" "$public_var" "${public}${listed:+,$listed}"
            ok "Wrote the public key to $public_var → .env"
            ;;
    esac
}

ensure_identity_key_pair() {
    _ensure_key_pair "$1" INTERNAL_IDENTITY_PRIVATE_KEY INTERNAL_IDENTITY_PUBLIC_KEYS
}

ensure_service_key_pairs() {
    local env_file="$1" name
    for name in $SERVICE_KEY_NAMES; do
        _ensure_key_pair "$env_file" "SERVICE_KEY_${name}" "SERVICE_PUBKEYS_${name}" || return 1
    done
}

# ── ensure_langfuse_project_keys ──────────────────────────────────────────────
# ensure_langfuse_project_keys <env-file>: the key pair rag-service sends traces with and
# langfuse-web creates in its project at start. Langfuse 4 answers every request with 500 unless
# they begin with pk-lf- and sk-lf-, which the ones .env.example used to hold do not. A pair of
# that form is kept (a Langfuse Cloud key has it too); anything else is replaced as a pair.

ensure_langfuse_project_keys() {
    local env_file="$1" public secret
    public=$(grep -E "^LANGFUSE_PUBLIC_KEY=" "$env_file" 2>/dev/null | tail -1 | cut -d= -f2- | tr -d "\"'")
    secret=$(grep -E "^LANGFUSE_SECRET_KEY=" "$env_file" 2>/dev/null | tail -1 | cut -d= -f2- | tr -d "\"'")
    if [[ "$public" == pk-lf-?* && "$secret" == sk-lf-?* ]]; then
        ok "LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY already set — skipping."
        return 0
    fi
    _set_env_line "$env_file" LANGFUSE_PUBLIC_KEY "pk-lf-$(openssl rand -hex 16)"
    _set_env_line "$env_file" LANGFUSE_SECRET_KEY "sk-lf-$(openssl rand -hex 32)"
    ok "Generated LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY → .env"
    if [ -n "$public" ]; then
        warn "Replaced the old Langfuse keys, which Langfuse 4 refuses. Give the new pair to anything else that uses them."
        warn "If Langfuse 3 has data here, the next start upgrades it for good: first follow 'Upgrade Langfuse from server 3 to 4' in docs/dev/mental-model/gotchas-and-runbook.md."
    fi
}

# ── setup_common_env ──────────────────────────────────────────────────────────
# 1. Creates .env from .env.example if missing; if .env already exists,
#    backfills any KEY= present in .env.example but missing from .env
#    (never overwrites existing values).
# 2. Generates QDRANT_API_KEY, LANGFUSE_REDIS_PASSWORD, SESSION_REDIS_PASSWORD,
#    CLICKHOUSE_GRAFANA_PASSWORD, NTFY_ALERT_TOKEN, the Langfuse project
#    keys, the service key pairs and the internal identity key pair if not set.
# 3. Creates stub Zitadel env files (generated.env, actions.env, admin-service.env, gateway.env)
#    so `docker compose` can load the full project config before start.sh writes
#    the real Terraform values on first boot.

setup_common_env() {
    local env_file="$PROJECT_DIR/.env"

    # .env -----------------------------------------------------------------------
    if [ ! -f "$env_file" ]; then
        echo ""
        echo "================================================"
        echo "Creating .env"
        echo "================================================"
        cp "$PROJECT_DIR/.env.example" "$env_file"
        echo ""
        echo "  IMPORTANT: Edit .env and set:"
        echo "    ZITADEL_MASTERKEY=<exactly 32 chars>   (generate: openssl rand -hex 16)"
        echo ""
        echo "  Zitadel ids, service-account PATs and the actions signing key are"
        echo "  generated by start.sh via Terraform and written to"
        echo "  config/zitadel/{generated,actions,admin-service}.env."
        echo ""
    else
        echo ""
        local example_file="$PROJECT_DIR/.env.example"
        local backfilled=0
        local backfilled_keys=""
        local line key
        if [ -f "$example_file" ]; then
            # Process substitution (not a pipe) so increments survive; bash 3.2 OK.
            while IFS= read -r line || [ -n "$line" ]; do
                key="${line%%=*}"
                if ! grep -q "^${key}=" "$env_file" 2>/dev/null; then
                    echo "$line" >> "$env_file"
                    backfilled=$((backfilled + 1))
                    if [ -n "$backfilled_keys" ]; then
                        backfilled_keys="${backfilled_keys}, ${key}"
                    else
                        backfilled_keys="$key"
                    fi
                fi
            done < <(grep -E '^[A-Za-z_][A-Za-z0-9_]*=' "$example_file" || true)
        fi
        if [ "$backfilled" -gt 0 ]; then
            ok "Backfilled $backfilled missing key(s) from .env.example into .env"
            warn "Backfilled: $backfilled_keys"
        else
            ok ".env already exists — skipping."
        fi
    fi

    # Generated secrets ----------------------------------------------------------
    # None of these is stored inside a data volume (each server takes it from its
    # environment or command line at start), so generating one for an existing
    # installation is safe: the next start hands the same value to both sides. Langfuse
    # stores its project keys, and langfuse-web adds the pair it is given to the project.
    echo ""
    echo "================================================"
    echo "Generated Secrets"
    echo "================================================"

    ensure_generated_secret "$env_file" QDRANT_API_KEY
    ensure_generated_secret "$env_file" LANGFUSE_REDIS_PASSWORD
    ensure_generated_secret "$env_file" SESSION_REDIS_PASSWORD
    ensure_generated_secret "$env_file" CLICKHOUSE_GRAFANA_PASSWORD
    ensure_ntfy_alert_token "$env_file"
    ensure_langfuse_project_keys "$env_file"
    ensure_identity_key_pair "$env_file"
    ensure_service_key_pairs "$env_file"

    # ZITADEL_MASTERKEY (must be EXACTLY 32 chars) -------------------------------
    # Auto-generated like QDRANT_API_KEY so a fresh .env boots Zitadel
    # without a manual edit. Regenerated only when absent, empty, or still the
    # placeholder. Safe to generate on fresh data; only fixed AFTER first init.
    echo ""
    echo "================================================"
    echo "Zitadel Masterkey"
    echo "================================================"

    local _mk
    _mk=$(grep -E "^ZITADEL_MASTERKEY=" "$env_file" 2>/dev/null | head -1 | cut -d= -f2-)
    if [ -n "$_mk" ] && [ "$_mk" != "MasterkeyNeedsToHave32Characters" ] && [ "${#_mk}" -eq 32 ]; then
        ok "ZITADEL_MASTERKEY already set — skipping."
    elif [ -f "$PROJECT_DIR/terraform/stacks/identity/terraform.tfstate" ]; then
        # The identity stack has been applied, so Zitadel is initialised here, and with
        # the placeholder key: older compose files fell back to it when .env had none.
        # A new key could not decrypt that data, so the placeholder is kept and written
        # down. cleanup.sh --data removes the state file together with Zitadel's data.
        if grep -q "^ZITADEL_MASTERKEY=" "$env_file" 2>/dev/null; then
            sed -i.bak "s/^ZITADEL_MASTERKEY=.*/ZITADEL_MASTERKEY=MasterkeyNeedsToHave32Characters/" "$env_file" \
                && rm -f "$env_file.bak"
        else
            echo "ZITADEL_MASTERKEY=MasterkeyNeedsToHave32Characters" >> "$env_file"
        fi
        warn "Zitadel is already initialised with the placeholder master key; keeping it. For a real key, wipe Zitadel's data (./scripts/cleanup.sh --data) and run setup again."
    else
        local _newmk
        _newmk=$(openssl rand -hex 16)   # 32 hex chars
        if grep -q "^ZITADEL_MASTERKEY=" "$env_file" 2>/dev/null; then
            sed -i.bak "s/^ZITADEL_MASTERKEY=.*/ZITADEL_MASTERKEY=$_newmk/" "$env_file" \
                && rm -f "$env_file.bak"
        else
            echo "ZITADEL_MASTERKEY=$_newmk" >> "$env_file"
        fi
        ok "Generated ZITADEL_MASTERKEY (32 chars) → .env"
    fi

    # Zitadel env-file stubs -----------------------------------------------------
    # Existing files keep their values; only missing ones become stubs.
    ensure_zitadel_env_files
    ok "Zitadel env files present → config/zitadel/{generated,actions,admin-service}.env"
}

# ── setup_common_docker_pull ──────────────────────────────────────────────────
# Pulls all Docker images declared in docker-compose.yml without starting containers.

setup_common_docker_pull() {
    echo ""
    echo "================================================"
    echo "Pulling Docker Images"
    echo "================================================"

    docker compose pull

    ok "Docker images pulled."
}
