#!/usr/bin/env bats
# ==============================================================================
# test_setup_env.bats — setup_common_env (scripts/lib/setup-common.sh) against
# the compose files' required variables. docker compose refuses to load the
# project when a `${NAME:?…}` variable is missing or empty, so a fresh setup
# must leave every such name set, and an existing installation must keep the
# Zitadel master key its data was encrypted with. No Docker needed.
# ==============================================================================

REPO_ROOT="$(cd "$(dirname "$BATS_TEST_FILENAME")/../.." && pwd)"
PLACEHOLDER_KEY="MasterkeyNeedsToHave32Characters"

setup() {
    export PROJECT_DIR="$(mktemp -d)"
    mkdir -p "$PROJECT_DIR/scripts/lib" "$PROJECT_DIR/config/zitadel" "$PROJECT_DIR/terraform/stacks/identity"
    cp "$REPO_ROOT/.env.example" "$PROJECT_DIR/.env.example"
    unset _ZITADEL_ENV_LOADED
    # shellcheck source=../../scripts/lib/zitadel_env.sh
    source "$REPO_ROOT/scripts/lib/zitadel_env.sh"
    # shellcheck source=../../scripts/lib/setup-common.sh
    source "$REPO_ROOT/scripts/lib/setup-common.sh"
}

teardown() {
    rm -rf "$PROJECT_DIR"
}

# Names the compose files require: ${NAME:?…}, not the container-side $${NAME}.
required_names() {
    cat "$REPO_ROOT"/docker-compose*.yml \
        | grep -o '[^$][$]{[A-Z0-9_]*:?' \
        | sed 's/^.[$]{//; s/:?$//' \
        | sort -u
}

env_value() {
    grep -E "^$1=" "$PROJECT_DIR/.env" | head -1 | cut -d= -f2-
}

@test "the compose files require at least the secrets known today" {
    run required_names
    [ "$status" -eq 0 ]
    [[ "$output" == *POSTGRES_PASSWORD* ]]
    [[ "$output" == *INTERNAL_GATEWAY_SECRET* ]]
    [[ "$output" == *ZITADEL_MASTERKEY* ]]
    [ "$(echo "$output" | wc -l)" -ge 20 ]
}

@test "a fresh setup leaves every variable the compose files require set" {
    setup_common_env > /dev/null

    local missing="" name
    for name in $(required_names); do
        [ -n "$(env_value "$name")" ] || missing="$missing $name"
    done
    [ -z "$missing" ] || { echo "empty or missing after setup:$missing"; false; }
}

@test "a fresh setup generates the gateway secret and a master key of 32 characters" {
    setup_common_env > /dev/null

    [ "${#PLACEHOLDER_KEY}" -eq 32 ]
    local key; key=$(env_value ZITADEL_MASTERKEY)
    [ "${#key}" -eq 32 ]
    [ "$key" != "$PLACEHOLDER_KEY" ]
    [ "$(env_value INTERNAL_GATEWAY_SECRET | wc -c)" -ge 64 ]
}

@test "a fresh setup generates a Qdrant API key and a second run keeps it" {
    setup_common_env > /dev/null
    local key; key=$(env_value QDRANT_API_KEY)
    [[ "$key" =~ ^[0-9a-f]{64}$ ]]
    [ "$key" != "$(env_value INTERNAL_GATEWAY_SECRET)" ]

    setup_common_env > /dev/null
    [ "$(env_value QDRANT_API_KEY)" = "$key" ]
    [ "$(grep -c '^QDRANT_API_KEY=' "$PROJECT_DIR/.env")" -eq 1 ]
}

@test "a fresh setup gives Langfuse's Redis a password of its own" {
    setup_common_env > /dev/null
    local password; password=$(env_value LANGFUSE_REDIS_PASSWORD)
    [[ "$password" =~ ^[0-9a-f]{64}$ ]]
    [ "$password" != "$(env_value REDIS_PASSWORD)" ]
}

@test "an .env from before a key existed is backfilled and keeps its own values" {
    printf 'POSTGRES_PASSWORD=mine\nZITADEL_MASTERKEY=0123456789abcdef0123456789abcdef\n' > "$PROJECT_DIR/.env"

    setup_common_env > /dev/null

    [ "$(env_value POSTGRES_PASSWORD)" = "mine" ]
    [ "$(env_value ZITADEL_MASTERKEY)" = "0123456789abcdef0123456789abcdef" ]
    [ -n "$(env_value GRAFANA_PASSWORD)" ]
    [ -n "$(env_value ZITADEL_DB_PASSWORD)" ]
    [[ "$(env_value QDRANT_API_KEY)" =~ ^[0-9a-f]{64}$ ]]
}

@test "an installation whose Zitadel was initialised without a key keeps the placeholder key" {
    # No ZITADEL_MASTERKEY line: older compose files fell back to the placeholder, and
    # the identity state shows Zitadel holds data encrypted with it.
    printf 'POSTGRES_PASSWORD=mine\n' > "$PROJECT_DIR/.env"
    echo '{}' > "$PROJECT_DIR/terraform/stacks/identity/terraform.tfstate"

    run setup_common_env
    [ "$status" -eq 0 ]
    [[ "$output" == *"keeping it"* ]]
    [ "$(env_value ZITADEL_MASTERKEY)" = "$PLACEHOLDER_KEY" ]
}

@test "a placeholder key is replaced when Zitadel was never initialised" {
    printf 'ZITADEL_MASTERKEY=%s\n' "$PLACEHOLDER_KEY" > "$PROJECT_DIR/.env"

    setup_common_env > /dev/null

    [ "$(env_value ZITADEL_MASTERKEY)" != "$PLACEHOLDER_KEY" ]
}
