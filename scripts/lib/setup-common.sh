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

# ── setup_common_env ──────────────────────────────────────────────────────────
# 1. Creates .env from .env.example if missing; if .env already exists,
#    backfills any KEY= present in .env.example but missing from .env
#    (never overwrites existing values).
# 2. Generates INTERNAL_GATEWAY_SECRET, QDRANT_API_KEY and LANGFUSE_REDIS_PASSWORD if not set.
# 3. Creates stub Zitadel env files (generated.env, actions.env, admin-service.env)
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
    # installation is safe: the next start hands the same value to both sides.
    echo ""
    echo "================================================"
    echo "Generated Secrets"
    echo "================================================"

    ensure_generated_secret "$env_file" INTERNAL_GATEWAY_SECRET
    ensure_generated_secret "$env_file" QDRANT_API_KEY
    ensure_generated_secret "$env_file" LANGFUSE_REDIS_PASSWORD

    # ZITADEL_MASTERKEY (must be EXACTLY 32 chars) -------------------------------
    # Auto-generated like INTERNAL_GATEWAY_SECRET so a fresh .env boots Zitadel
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
