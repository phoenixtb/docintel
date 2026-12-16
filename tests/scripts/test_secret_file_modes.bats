#!/usr/bin/env bats
# ==============================================================================
# test_secret_file_modes.bats — OpenTofu state and Zitadel's bootstrap admin.pat
# are mode 600 (scripts/lib/start_helpers.sh: _tofu, restrict_secret_files).
# The state holds the Zitadel PATs; admin.pat is the IAM_OWNER token. A fake
# tofu stands in for OpenTofu; no Zitadel or Docker needed.
# ==============================================================================

REPO_ROOT="$(cd "$(dirname "$BATS_TEST_FILENAME")/../.." && pwd)"

setup() {
    export PROJECT_DIR="$(mktemp -d)"
    unset _ZITADEL_ENV_LOADED _START_HELPERS_LOADED
    # Like OpenTofu: creates state with the process umask, rewrites an existing file in place.
    export TOFU_BIN="$PROJECT_DIR/fake-tofu"
    cat > "$TOFU_BIN" <<'SCRIPT'
#!/bin/bash
dir="${1#-chdir=}"
echo '{"outputs": {"admin_writer_pat": "fake"}}' > "$dir/terraform.tfstate"
echo '{}' > "$dir/terraform.tfstate.backup"
SCRIPT
    chmod +x "$TOFU_BIN"
    # shellcheck source=../../scripts/lib/start_helpers.sh
    source "$REPO_ROOT/scripts/lib/start_helpers.sh"
    STACK="$PROJECT_DIR/terraform/stacks/identity"
    BOOTSTRAP="$PROJECT_DIR/config/zitadel/bootstrap"
    mkdir -p "$STACK" "$PROJECT_DIR/terraform/stacks/infra" "$BOOTSTRAP"
    umask 022
}

teardown() {
    rm -rf "$PROJECT_DIR"
}

mode_of() {
    # GNU stat (CI) first, then BSD stat (macOS)
    stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1"
}

@test "state that tofu creates is mode 600 even under a permissive umask" {
    _tofu -chdir="$STACK" apply

    [ "$(mode_of "$STACK/terraform.tfstate")" = "600" ]
    [ "$(mode_of "$STACK/terraform.tfstate.backup")" = "600" ]
    # The caller's umask is untouched.
    [ "$(umask)" = "0022" ]
}

@test "run_tofu creates state mode 600" {
    run_tofu identity

    [ "$(mode_of "$STACK/terraform.tfstate")" = "600" ]
}

@test "restrict_secret_files narrows existing state, its backups and admin.pat to 600" {
    for f in "$STACK/terraform.tfstate" "$STACK/terraform.tfstate.backup" \
             "$STACK/terraform.tfstate.1765000000.backup" \
             "$PROJECT_DIR/terraform/stacks/infra/terraform.tfstate" "$BOOTSTRAP/admin.pat"; do
        echo secret > "$f"
        chmod 644 "$f"
    done

    restrict_secret_files

    for f in "$STACK/terraform.tfstate" "$STACK/terraform.tfstate.backup" \
             "$STACK/terraform.tfstate.1765000000.backup" \
             "$PROJECT_DIR/terraform/stacks/infra/terraform.tfstate" "$BOOTSTRAP/admin.pat"; do
        [ "$(mode_of "$f")" = "600" ] || { echo "$f is $(mode_of "$f")" >&2; return 1; }
    done
}

@test "restrict_secret_files leaves login-client.pat readable for zitadel-login" {
    echo secret > "$BOOTSTRAP/login-client.pat"
    chmod 644 "$BOOTSTRAP/login-client.pat"

    restrict_secret_files

    [ "$(mode_of "$BOOTSTRAP/login-client.pat")" = "644" ]
}

@test "restrict_secret_files succeeds when no secret file exists yet" {
    run restrict_secret_files

    [ "$status" -eq 0 ]
    [ -z "$output" ]
}
