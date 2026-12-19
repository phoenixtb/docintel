#!/usr/bin/env bats
# ==============================================================================
# test_zitadel_env_files.bats — the per-container Zitadel env files
# (scripts/lib/zitadel_env.sh) and the Phase 5 output helpers in
# scripts/lib/start_helpers.sh. Each secret must land only in the file of the
# one container that reads it; generated.env, loaded by api-gateway and admin-service,
# must hold none. Fake values only; no Zitadel, OpenTofu or Docker needed.
# ==============================================================================

REPO_ROOT="$(cd "$(dirname "$BATS_TEST_FILENAME")/../.." && pwd)"

setup() {
    export PROJECT_DIR="$(mktemp -d)"
    ZDIR="$PROJECT_DIR/config/zitadel"
    unset _ZITADEL_ENV_LOADED _START_HELPERS_LOADED
    # shellcheck source=../../scripts/lib/start_helpers.sh
    source "$REPO_ROOT/scripts/lib/start_helpers.sh"

    CLIENT_ID="client-123"
    PROJECT_ID="project-456"
    ACTIONS_VIEWER_PAT="viewer-pat-AAA"
    ADMIN_WRITER_PAT="writer-pat-BBB"
    ACTIONS_SIGNING_KEY="signingKeyCCC"
    SESSION_CLIENT_ID="session-client-789"
    SESSION_CLIENT_SECRET="sessionSecretDDD"
}

teardown() {
    rm -rf "$PROJECT_DIR"
}

# A plain `! grep` never trips errexit, so a negative assertion mid-test would pass
# silently; this fails the test when the pattern matches any of the files.
refute_match() {
    local pattern="$1"; shift
    if grep -qE "$pattern" "$@"; then
        echo "unexpected match for '$pattern' in: $*" >&2
        return 1
    fi
}

mode_of() {
    # GNU stat (CI) first, then BSD stat (macOS)
    stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1"
}

@test "write_zitadel_env_files puts each secret only in its own file" {
    write_zitadel_env_files

    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=viewer-pat-AAA" "$ZDIR/actions.env"
    grep -qx "ZITADEL_ACTIONS_SIGNING_KEY=signingKeyCCC" "$ZDIR/actions.env"
    grep -qx "ZITADEL_PROJECT_ID=project-456" "$ZDIR/actions.env"
    refute_match "writer-pat-BBB" "$ZDIR/actions.env"

    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=writer-pat-BBB" "$ZDIR/admin-service.env"
    refute_match "viewer-pat-AAA" "$ZDIR/admin-service.env"
    refute_match "signingKeyCCC" "$ZDIR/admin-service.env"
}

@test "generated.env holds the ids and no PAT or signing key" {
    write_zitadel_env_files

    grep -qx "ZITADEL_CLIENT_ID=client-123" "$ZDIR/generated.env"
    grep -qx "ZITADEL_PROJECT_ID=project-456" "$ZDIR/generated.env"
    refute_match "ZITADEL_SERVICE_ACCOUNT_PAT" "$ZDIR/generated.env"
    refute_match "ZITADEL_ACTIONS_SIGNING_KEY" "$ZDIR/generated.env"
    refute_match "viewer-pat-AAA|writer-pat-BBB|signingKeyCCC" "$ZDIR/generated.env"
}

@test "every written file is mode 600 and no temp file is left behind" {
    write_zitadel_env_files

    for f in generated.env actions.env admin-service.env gateway.env; do
        [ "$(mode_of "$ZDIR/$f")" = "600" ]
    done
    [ -z "$(find "$ZDIR" -name '*.tmp.*')" ]
}

@test "ensure_zitadel_env_files creates empty stubs on a fresh checkout" {
    ensure_zitadel_env_files

    grep -qx "ZITADEL_PROJECT_ID=" "$ZDIR/generated.env"
    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=" "$ZDIR/actions.env"
    grep -qx "ZITADEL_ACTIONS_SIGNING_KEY=" "$ZDIR/actions.env"
    grep -qx "ZITADEL_PROJECT_ID=" "$ZDIR/actions.env"
    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=" "$ZDIR/admin-service.env"
    [ "$(mode_of "$ZDIR/actions.env")" = "600" ]
}

@test "write_private_file removes its temp file and fails when the final move fails" {
    mkdir -p "$ZDIR"
    mv() { return 1; }

    run write_private_file "$ZDIR/actions.env" <<< "ZITADEL_SERVICE_ACCOUNT_PAT=viewer-pat-AAA"

    unset -f mv
    [ "$status" -ne 0 ]
    [ -z "$(find "$ZDIR" -name '*.tmp.*')" ]
    [ ! -f "$ZDIR/actions.env" ]
}

@test "ensure_zitadel_env_files strips the secrets of a generated.env written before the split and keeps its ids" {
    mkdir -p "$ZDIR"
    printf '%s\n' "ZITADEL_CLIENT_ID=old-client" "ZITADEL_PROJECT_ID=old-project" \
        "ZITADEL_SERVICE_ACCOUNT_PAT=old-pat" "ZITADEL_ACTIONS_SIGNING_KEY=old-key" \
        "E2E_TENANT_ID=e2e" > "$ZDIR/generated.env"
    chmod 644 "$ZDIR/generated.env"

    ensure_zitadel_env_files

    grep -qx "ZITADEL_CLIENT_ID=old-client" "$ZDIR/generated.env"
    grep -qx "ZITADEL_PROJECT_ID=old-project" "$ZDIR/generated.env"
    grep -qx "E2E_TENANT_ID=e2e" "$ZDIR/generated.env"
    refute_match "old-pat|old-key" "$ZDIR/generated.env"
    [ "$(mode_of "$ZDIR/generated.env")" = "600" ]
    [ -f "$ZDIR/actions.env" ]
    [ -f "$ZDIR/admin-service.env" ]
}

@test "ensure_zitadel_env_files leaves files that already hold values untouched" {
    write_zitadel_env_files

    ensure_zitadel_env_files

    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=viewer-pat-AAA" "$ZDIR/actions.env"
    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=writer-pat-BBB" "$ZDIR/admin-service.env"
    grep -qx "ZITADEL_PROJECT_ID=project-456" "$ZDIR/generated.env"
}

@test "reset_zitadel_env_files empties all four files" {
    write_zitadel_env_files

    reset_zitadel_env_files

    refute_match "client-123|project-456|viewer-pat-AAA|writer-pat-BBB|signingKeyCCC|session-client-789|sessionSecretDDD" \
        "$ZDIR/generated.env" "$ZDIR/actions.env" "$ZDIR/admin-service.env" "$ZDIR/gateway.env"
    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=" "$ZDIR/admin-service.env"
    grep -qx "SESSION_CLIENT_SECRET=" "$ZDIR/gateway.env"
}

@test "the browser-session secret is in gateway.env and in no other file" {
    write_zitadel_env_files

    grep -qx "SESSION_CLIENT_ID=session-client-789" "$ZDIR/gateway.env"
    grep -qx "SESSION_CLIENT_SECRET=sessionSecretDDD" "$ZDIR/gateway.env"
    refute_match "sessionSecretDDD|session-client-789" \
        "$ZDIR/generated.env" "$ZDIR/actions.env" "$ZDIR/admin-service.env"
    refute_match "viewer-pat-AAA|writer-pat-BBB|signingKeyCCC" "$ZDIR/gateway.env"
}

@test "ensure_zitadel_env_files gives a checkout from before gateway.env an empty one" {
    write_zitadel_env_files
    rm "$ZDIR/gateway.env"

    ensure_zitadel_env_files

    grep -qx "SESSION_CLIENT_SECRET=" "$ZDIR/gateway.env"
    [ "$(mode_of "$ZDIR/gateway.env")" = "600" ]
    grep -qx "ZITADEL_SERVICE_ACCOUNT_PAT=writer-pat-BBB" "$ZDIR/admin-service.env"
}

@test "validate_identity_outputs fails when the browser-session client is missing" {
    _zitadel_shaped_values
    SESSION_CLIENT_SECRET="null"

    run validate_identity_outputs

    [ "$status" -ne 0 ]
    [[ "$output" == *"session_client_secret"* ]]
}

@test "validate_identity_outputs refuses a session secret docker compose would misread, without printing it" {
    _zitadel_shaped_values
    SESSION_CLIENT_SECRET='ab$cd ef'

    run validate_identity_outputs

    [ "$status" -ne 0 ]
    [[ "$output" == *"session_client_secret"* ]]
    [[ "$output" != *'ab$cd ef'* ]]
}

@test "extract_identity_outputs reads both PATs from their own Terraform outputs" {
    TF_OUTPUTS='{"client_id":{"value":"c"},"project_id":{"value":"p"},
                 "actions_viewer_pat":{"value":"v"},"admin_writer_pat":{"value":"w"},
                 "e2e_sa_key_json":{"value":"{}"}}'

    extract_identity_outputs

    [ "$ACTIONS_VIEWER_PAT" = "v" ]
    [ "$ADMIN_WRITER_PAT" = "w" ]
    [ "$PROJECT_ID" = "p" ]
}

@test "validate_identity_outputs fails when the writer PAT output is missing" {
    CLIENT_ID="c"; PROJECT_ID="p"; ACTIONS_VIEWER_PAT="v"; ADMIN_WRITER_PAT="null"
    SESSION_CLIENT_ID="s"; SESSION_CLIENT_SECRET="x"

    run validate_identity_outputs

    [ "$status" -ne 0 ]
    [[ "$output" == *"admin_writer_pat"* ]]
}

@test "validate_identity_outputs fails when the viewer PAT output is missing" {
    CLIENT_ID="c"; PROJECT_ID="p"; ACTIONS_VIEWER_PAT=""; ADMIN_WRITER_PAT="w"
    SESSION_CLIENT_ID="s"; SESSION_CLIENT_SECRET="x"

    run validate_identity_outputs

    [ "$status" -ne 0 ]
    [[ "$output" == *"actions_viewer_pat"* ]]
}

# Shapes Zitadel v4 emits: numeric ids, base64url PATs, alphanumeric signing key.
_zitadel_shaped_values() {
    CLIENT_ID="404111725308363017"; PROJECT_ID="404111725291585801"
    ACTIONS_VIEWER_PAT="aB3_x-Yz09"; ADMIN_WRITER_PAT="Qw-e_rT5"
    ACTIONS_SIGNING_KEY="Zx9Yw8Vu7Ts6"
    SESSION_CLIENT_ID="404111725308363099"; SESSION_CLIENT_SECRET="Ab3dEf6hIj9kLmN0pQrStUvWxYz1"
}

@test "validate_identity_outputs accepts values shaped like Zitadel's" {
    _zitadel_shaped_values

    run validate_identity_outputs

    [ "$status" -eq 0 ]
}

@test "validate_identity_outputs refuses a PAT docker compose would interpolate, without printing it" {
    _zitadel_shaped_values
    ADMIN_WRITER_PAT='abc$USERdef'

    run validate_identity_outputs

    [ "$status" -ne 0 ]
    [[ "$output" == *"admin_writer_pat"* ]]
    [[ "$output" != *'abc$USERdef'* ]]
}

@test "validate_identity_outputs refuses an id or signing key with a space, quote or comment sign" {
    for bad in 'two words' 'quote"d' 'hash#tail'; do
        _zitadel_shaped_values
        PROJECT_ID="$bad"
        run validate_identity_outputs
        [ "$status" -ne 0 ]
        [[ "$output" == *"project_id"* ]]

        _zitadel_shaped_values
        ACTIONS_SIGNING_KEY="$bad"
        run validate_identity_outputs
        [ "$status" -ne 0 ]
        [[ "$output" == *"actions_signing_key"* ]]
    done
}
