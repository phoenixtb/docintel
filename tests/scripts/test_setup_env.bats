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
    [[ "$output" == *INTERNAL_IDENTITY_PRIVATE_KEY* ]]
    [[ "$output" == *SERVICE_KEY_ADMIN* ]]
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

@test "a fresh setup generates a master key of 32 characters" {
    setup_common_env > /dev/null

    [ "${#PLACEHOLDER_KEY}" -eq 32 ]
    local key; key=$(env_value ZITADEL_MASTERKEY)
    [ "${#key}" -eq 32 ]
    [ "$key" != "$PLACEHOLDER_KEY" ]
}

@test "a fresh setup generates a Qdrant API key and a second run keeps it" {
    setup_common_env > /dev/null
    local key; key=$(env_value QDRANT_API_KEY)
    [[ "$key" =~ ^[0-9a-f]{64}$ ]]

    setup_common_env > /dev/null
    [ "$(env_value QDRANT_API_KEY)" = "$key" ]
    [ "$(grep -c '^QDRANT_API_KEY=' "$PROJECT_DIR/.env")" -eq 1 ]
}

# The public key (base64 SPKI DER) of a base64 PKCS#8 DER private key.
public_key_of() {
    printf '%s' "$1" | base64 -d | openssl pkey -inform DER -pubout -outform DER 2>/dev/null | base64 | tr -d '\n'
}

@test "a fresh setup generates a P-256 identity key pair whose halves match" {
    setup_common_env > /dev/null
    local private public
    private=$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)
    public=$(env_value INTERNAL_IDENTITY_PUBLIC_KEYS)

    [ -n "$private" ]
    [ "$public" = "$(public_key_of "$private")" ]
    printf '%s' "$public" | base64 -d | openssl pkey -pubin -inform DER -noout -text 2>/dev/null \
        | grep -Eq 'prime256v1|P-256'
}

@test "a second setup keeps the identity key pair and writes each name once" {
    setup_common_env > /dev/null
    local private public
    private=$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)
    public=$(env_value INTERNAL_IDENTITY_PUBLIC_KEYS)

    setup_common_env > /dev/null

    [ "$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)" = "$private" ]
    [ "$(env_value INTERNAL_IDENTITY_PUBLIC_KEYS)" = "$public" ]
    [ "$(grep -c '^INTERNAL_IDENTITY_PRIVATE_KEY=' "$PROJECT_DIR/.env")" -eq 1 ]
    [ "$(grep -c '^INTERNAL_IDENTITY_PUBLIC_KEYS=' "$PROJECT_DIR/.env")" -eq 1 ]
}

@test "a rotation keeps the previous public key beside the new one" {
    setup_common_env > /dev/null
    local old_public; old_public=$(env_value INTERNAL_IDENTITY_PUBLIC_KEYS)
    # Rotate: drop the private key, keep the public list.
    grep -v '^INTERNAL_IDENTITY_PRIVATE_KEY=' "$PROJECT_DIR/.env" > "$PROJECT_DIR/.env.new"
    mv "$PROJECT_DIR/.env.new" "$PROJECT_DIR/.env"

    setup_common_env > /dev/null

    local new_public; new_public=$(public_key_of "$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)")
    [ "$new_public" != "$old_public" ]
    [ "$(env_value INTERNAL_IDENTITY_PUBLIC_KEYS)" = "$new_public,$old_public" ]
}

@test "a public key list without the gateway's key gets it added" {
    setup_common_env > /dev/null
    local private; private=$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)
    sed -i.bak 's/^INTERNAL_IDENTITY_PUBLIC_KEYS=.*/INTERNAL_IDENTITY_PUBLIC_KEYS=/' "$PROJECT_DIR/.env"

    setup_common_env > /dev/null

    [ "$(env_value INTERNAL_IDENTITY_PUBLIC_KEYS)" = "$(public_key_of "$private")" ]
}

@test "a private key that is not a key stops the setup instead of being replaced" {
    printf 'INTERNAL_IDENTITY_PRIVATE_KEY=bm90LWEta2V5\n' > "$PROJECT_DIR/.env"

    run ensure_identity_key_pair "$PROJECT_DIR/.env"

    [ "$status" -ne 0 ]
    [[ "$output" == *"not a PKCS#8 DER key"* ]]
    [ "$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)" = "bm90LWEta2V5" ]
}

public_of() {
    printf '%s' "$1" | base64 -d | openssl pkey -inform DER -pubout -outform DER 2>/dev/null | base64 | tr -d '\n'
}

@test "a fresh setup generates a key pair for every caller of a backend, each its own" {
    setup_common_env > /dev/null

    local name private seen=""
    for name in ADMIN DOCUMENT INGESTION DATA_LOADER OPERATOR; do
        private=$(env_value "SERVICE_KEY_$name")
        [ -n "$private" ]
        [ "$(env_value "SERVICE_PUBKEYS_$name")" = "$(public_of "$private")" ]
        [[ "$seen" != *"$private"* ]]
        seen="$seen $private"
    done
    [[ "$seen" != *"$(env_value INTERNAL_IDENTITY_PRIVATE_KEY)"* ]]
}

@test "a second setup keeps every service key pair and writes each name once" {
    setup_common_env > /dev/null
    local before; before=$(grep -E '^SERVICE_(KEY|PUBKEYS)_' "$PROJECT_DIR/.env" | sort)

    setup_common_env > /dev/null

    [ "$(grep -E '^SERVICE_(KEY|PUBKEYS)_' "$PROJECT_DIR/.env" | sort)" = "$before" ]
    [ "$(grep -cE '^SERVICE_KEY_' "$PROJECT_DIR/.env")" -eq 5 ]
    [ "$(grep -cE '^SERVICE_PUBKEYS_' "$PROJECT_DIR/.env")" -eq 5 ]
}

@test "rotating one service's key keeps its previous public key and touches no other pair" {
    setup_common_env > /dev/null
    local old_public; old_public=$(env_value SERVICE_PUBKEYS_ADMIN)
    local document_before; document_before=$(env_value SERVICE_KEY_DOCUMENT)
    grep -v '^SERVICE_KEY_ADMIN=' "$PROJECT_DIR/.env" > "$PROJECT_DIR/.env.next" && mv "$PROJECT_DIR/.env.next" "$PROJECT_DIR/.env"

    ensure_service_key_pairs "$PROJECT_DIR/.env" > /dev/null

    local new_public; new_public=$(public_of "$(env_value SERVICE_KEY_ADMIN)")
    [ "$new_public" != "$old_public" ]
    [ "$(env_value SERVICE_PUBKEYS_ADMIN)" = "$new_public,$old_public" ]
    [ "$(env_value SERVICE_KEY_DOCUMENT)" = "$document_before" ]
}

@test "a service private key that is not a key stops the setup and names the variable" {
    printf 'SERVICE_KEY_INGESTION=bm90LWEta2V5\n' > "$PROJECT_DIR/.env"

    run ensure_service_key_pairs "$PROJECT_DIR/.env"

    [ "$status" -ne 0 ]
    [[ "$output" == *"SERVICE_KEY_INGESTION"*"not a PKCS#8 DER key"* ]]
    [[ "$output" != *"bm90LWEta2V5"* ]]
}

@test "the retired shared secret is no longer generated" {
    setup_common_env > /dev/null

    ! grep -q '^INTERNAL_GATEWAY_SECRET=' "$PROJECT_DIR/.env"
}

@test "the identity private key does not leave .env readable by others" {
    setup_common_env > /dev/null
    local mode; mode=$(stat -c '%a' "$PROJECT_DIR/.env" 2>/dev/null || stat -f '%Lp' "$PROJECT_DIR/.env")
    [ "$mode" = "600" ]
}

@test "a fresh setup gives Langfuse's Redis a password of its own" {
    setup_common_env > /dev/null
    local password; password=$(env_value LANGFUSE_REDIS_PASSWORD)
    [[ "$password" =~ ^[0-9a-f]{64}$ ]]
    [ "$password" != "$(env_value REDIS_PASSWORD)" ]
}

@test "a fresh setup gives the gateway's session Redis a password of its own" {
    setup_common_env > /dev/null
    local password; password=$(env_value SESSION_REDIS_PASSWORD)
    [[ "$password" =~ ^[0-9a-f]{64}$ ]]
    [ "$password" != "$(env_value REDIS_PASSWORD)" ]
    [ "$password" != "$(env_value LANGFUSE_REDIS_PASSWORD)" ]
}

@test "a fresh setup generates an ntfy alert token of the form ntfy accepts" {
    setup_common_env > /dev/null

    [[ "$(env_value NTFY_ALERT_TOKEN)" =~ ^tk_[0-9a-f]{29}$ ]]
}

@test "a second setup keeps the ntfy alert token" {
    setup_common_env > /dev/null
    local first; first=$(env_value NTFY_ALERT_TOKEN)

    setup_common_env > /dev/null

    [ "$(env_value NTFY_ALERT_TOKEN)" = "$first" ]
}

@test "a fresh setup gives Grafana's ClickHouse user a password of its own" {
    setup_common_env > /dev/null
    local password; password=$(env_value CLICKHOUSE_GRAFANA_PASSWORD)
    [[ "$password" =~ ^[0-9a-f]{64}$ ]]
    [ "$password" != "$(env_value CLICKHOUSE_PASSWORD)" ]
}

@test "a fresh setup generates Langfuse project keys of the form Langfuse 4 accepts" {
    setup_common_env > /dev/null

    [[ "$(env_value LANGFUSE_PUBLIC_KEY)" =~ ^pk-lf-[0-9a-f]{32}$ ]]
    [[ "$(env_value LANGFUSE_SECRET_KEY)" =~ ^sk-lf-[0-9a-f]{64}$ ]]
}

@test "setup replaces Langfuse keys of the old form as a pair, in every place they stand" {
    printf 'LANGFUSE_PUBLIC_KEY=lf_pk_1\nLANGFUSE_SECRET_KEY=lf_sk_1\nLANGFUSE_PUBLIC_KEY=lf_pk_2\nLANGFUSE_SECRET_KEY=sk-lf-kept-alone\n' \
        > "$PROJECT_DIR/.env"

    run setup_common_env

    [ "$status" -eq 0 ]
    [[ "$output" == *"Replaced the old Langfuse keys"* ]]
    [ "$(grep -c '^LANGFUSE_PUBLIC_KEY=' "$PROJECT_DIR/.env")" -eq 1 ]
    [ "$(grep -c '^LANGFUSE_SECRET_KEY=' "$PROJECT_DIR/.env")" -eq 1 ]
    [[ "$(env_value LANGFUSE_PUBLIC_KEY)" == pk-lf-* ]]
    [[ "$(env_value LANGFUSE_SECRET_KEY)" == sk-lf-* ]]
    [ "$(env_value LANGFUSE_SECRET_KEY)" != "sk-lf-kept-alone" ]
}

@test "setup keeps a valid pair of Langfuse keys, quoted or not" {
    printf 'LANGFUSE_PUBLIC_KEY="pk-lf-cloud"\nLANGFUSE_SECRET_KEY=sk-lf-cloud\n' > "$PROJECT_DIR/.env"

    setup_common_env > /dev/null

    [ "$(env_value LANGFUSE_PUBLIC_KEY)" = '"pk-lf-cloud"' ]
    [ "$(env_value LANGFUSE_SECRET_KEY)" = "sk-lf-cloud" ]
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
