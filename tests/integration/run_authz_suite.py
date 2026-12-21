#!/usr/bin/env python3
"""
Authorisation suite: who may call what through the gateway, and that a token nobody
at the identity provider signed is refused.

Against the running stack, with the two E2E service accounts start.sh writes keys for:

  admin   config/zitadel/e2e-sa-key.json         tenant_admin of the e2e tenant
  reader  config/zitadel/e2e-reader-sa-key.json  tenant_user  of the e2e tenant

Three parts:

  1. Matrix. Each row is a method and path with the verdict expected for no token,
     the reader and the admin:
       401          no identity
       403          the policy refused
       allowed      the request reached a backend, which answered for itself: anything
                    below 500 but 401, 403 and 404. What the backend makes of an empty
                    body is not this suite's business. 404 counts as allowed only on a row
                    marked as naming a resource that does not exist, because 404 is
                    also what the gateway answers when it has no route, and a mistyped
                    path must not pass as "allowed".
       unreachable  403 or 404: the path has no route, so the policy is never asked.
     Rows cover the permissions the two roles hold or lack, the paths of another
     tenant, and the paths only services call. Not covered: a permission being
     granted where only the platform admin holds it (admin:rw, documents:delete_all,
     analytics:r_all) or where no harmless request exists (ingestion:rw, starting a
     cleanup job, changing a role) — there is no platform-admin test account, and
     those cells are left out. For them the suite proves the refusals only.
  2. Identity headers. The gateway derives X-Tenant-Id, X-User-Roles and the like from
     the token; the same headers sent by a client must not widen what it may do:
     the reader claiming the admin's permissions, the admin claiming another tenant.
  3. Forged tokens. Variations of a real token made without the provider's private
     key, and a real token issued for another audience: all 401. The untouched token
     is the control.

    cd tests/integration && uv run --frozen python run_authz_suite.py

Exit code 0 when every check passed, 1 otherwise.

What a run changes when the policy holds: the e2e tenant's answer cache is cleared.
Nothing else: allowed requests are reads, empty bodies, filters that match nothing and ids
that do not exist; the two query rows take a unit of the daily query quota and get it back
when rag-service refuses the empty body.

What a run would change if the policy were broken: a cell that expects 403 sends a
request that is refused today. Where a harmless form exists it is used (a cleanup
filter that matches nothing, a role change for a user that does not exist). Three have
none: DELETE /api/v1/documents/all, POST /api/v1/admin/cache/clear and
DELETE /api/v1/tenants/<other>. Run the suite against a development stack only.
"""

from __future__ import annotations

import argparse
import sys
import uuid
from dataclasses import dataclass
from pathlib import Path

import httpx
import yaml

import forged_tokens
import run_tests
from run_acl_suite import ADMIN_KEY_FILE, READER_KEY_FILE, Report

SCRIPT_DIR = Path(__file__).parent
# A tenant id that is valid and belongs to nobody: the policy refuses before anything looks it up.
OTHER_TENANT = "authz-suite-other"
ALLOWED = "allowed"
UNREACHABLE = "unreachable"


@dataclass(frozen=True)
class Row:
    method: str
    path: str
    anonymous: str | None
    reader: str | None
    admin: str | None
    body: dict | None = None
    why: str = ""
    missing: bool = False  # the path names a resource that does not exist: an allowed call answers 404


def matrix(tenant: str) -> list[Row]:
    missing = str(uuid.uuid4())
    own, other = f"/api/v1/tenants/{tenant}", f"/api/v1/tenants/{OTHER_TENANT}"
    nothing = {"dataSourceId": missing}  # a cleanup filter no document matches
    return [
        # documents
        Row("GET", "/api/v1/documents?size=1", "401", ALLOWED, ALLOWED),
        Row("GET", "/api/v1/documents/stats", "401", ALLOWED, ALLOWED),
        Row("GET", f"/api/v1/documents/{missing}", "401", ALLOWED, ALLOWED, why="documents:r", missing=True),
        Row("POST", "/api/v1/documents", "401", "403", ALLOWED, {}, "documents:rw"),
        Row("DELETE", f"/api/v1/documents/{missing}", "401", "403", ALLOWED, why="documents:delete", missing=True),
        Row("POST", f"/api/v1/documents/{missing}/reprocess", "401", "403", ALLOWED, why="documents:rw", missing=True),
        Row("DELETE", "/api/v1/documents/all", "401", "403", "403", why="documents:delete_all is the platform admin's"),
        Row("POST", "/api/v1/documents/cleanup/preview", "401", ALLOWED, ALLOWED, nothing),
        Row("POST", "/api/v1/documents/cleanup/jobs", "401", "403", None, nothing, "documents:delete; an allowed call starts a job"),
        Row("DELETE", f"/api/v1/documents/cleanup/jobs/{missing}", "401", "403", ALLOWED, why="documents:delete", missing=True),
        # query, conversations, feedback
        Row("POST", "/api/v1/query", "401", ALLOWED, ALLOWED, {}),
        Row("GET", "/api/v1/conversations", "401", ALLOWED, ALLOWED),
        Row("POST", "/api/v1/feedback", "401", ALLOWED, ALLOWED, {}),
        # analytics, ingestion, datasets, vector statistics, models
        Row("GET", "/api/v1/analytics/usage", "401", "403", ALLOWED, why="analytics:r"),
        Row("GET", "/api/v1/analytics/queries/summary", "401", "403", ALLOWED, why="analytics:r"),
        Row("POST", "/api/v1/ingest", "401", "403", None, {}, "ingestion:rw; no backend serves the path"),
        Row("GET", "/api/v1/datasets", "401", ALLOWED, ALLOWED),
        Row("POST", "/api/v1/datasets/load", "401", "403", None, {}, "ingestion:rw; an allowed call could start a load"),
        Row("GET", "/api/v1/vector-stats", "401", "403", ALLOWED, why="vector_stats:r"),
        Row("GET", "/api/v1/models", "401", ALLOWED, ALLOWED),
        Row("GET", "/api/v1/admin/active-models", "401", ALLOWED, ALLOWED),
        # the caller's own preferences
        Row("GET", "/api/v1/users/me/preferences", "401", ALLOWED, ALLOWED),
        # tenant administration, own tenant: the reader lacks the permission, the admin holds it
        Row("GET", "/api/v1/admin/cache/stats", "401", "403", ALLOWED, why="admin.cache:rw"),
        Row("POST", f"/api/v1/admin/cache/clear/{tenant}", "401", "403", ALLOWED, why="admin.cache:rw"),
        Row("GET", f"{own}/settings", "401", "403", ALLOWED, why="admin.tenants.settings:rw"),
        Row("GET", f"{own}/users", "401", "403", ALLOWED, why="admin.tenants.settings:rw"),
        Row("GET", f"{own}/usage", "401", "403", ALLOWED, why="admin.tenants.settings:rw"),
        Row("GET", f"{own}/model-profiles", "401", "403", ALLOWED, why="admin.tenants.settings:rw"),
        Row("GET", f"{own}/model-profiles/resolve?model=none", "401", "403", ALLOWED, why="admin.tenants.settings:rw"),
        Row("PUT", f"{own}/users/{missing}/role", "401", "403", None, {"role": "tenant_admin"},
            "admin.tenants.settings:rw; the policy does not read the user id"),
        # tenant administration, another tenant: the admin holds the permission, for its own tenant only
        Row("POST", f"/api/v1/admin/cache/clear/{OTHER_TENANT}", "401", "403", "403", why="admin: tenant scope"),
        Row("GET", f"{other}/settings", "401", "403", "403", why="admin: tenant scope"),
        Row("PATCH", f"{other}/settings", "401", "403", "403", {}, "admin: tenant scope"),
        Row("DELETE", f"{other}/settings/invalidate-cache", "401", "403", "403", why="admin: tenant scope"),
        Row("GET", f"{other}/users", "401", "403", "403", why="admin: tenant scope"),
        Row("GET", f"{other}/usage", "401", "403", "403", why="admin: tenant scope"),
        Row("PUT", f"{other}/users/{missing}/role", "401", "403", "403", {"role": "tenant_admin"}, "admin: tenant scope"),
        Row("GET", f"{other}/model-profiles", "401", "403", "403", why="admin: tenant scope"),
        Row("GET", f"{other}/model-profiles/resolve?model=none", "401", "403", "403", why="admin: tenant scope"),
        Row("DELETE", f"{other}/model-profiles-cache", "401", "403", "403", why="admin: tenant scope"),
        Row("DELETE", other, "401", "403", "403", why="admin: admin:rw and tenant scope"),
        # platform administration
        Row("GET", "/api/v1/tenants", "401", "403", "403", why="admin:rw"),
        Row("GET", "/api/v1/admin/tenants", "401", "403", "403", why="admin:rw"),
        Row("POST", "/api/v1/admin/tenants", "401", "403", "403", {}, "admin:rw"),
        Row("POST", "/api/v1/admin/cache/clear", "401", "403", "403", why="admin:rw: every tenant's cache"),
        Row("DELETE", "/api/v1/admin/model-profiles-cache", "401", "403", "403", why="admin:rw"),
        # a service-only path a public route matches (the by-id read): the policy refuses it by name
        Row("GET", "/api/v1/documents/data-sources", "401", "403", "403", why="is_internal_only_path"),
        # a routed path and a method no rule names: the policy's default
        Row("GET", "/api/v1/feedback", "401", "403", "403", why="default deny"),
        # service-only and unknown paths no route matches
        Row("POST", "/api/v1/documents/from-path", "401", UNREACHABLE, UNREACHABLE, {}, "no route"),
        Row("POST", f"/api/v1/documents/{missing}/chunks/bulk", "401", UNREACHABLE, UNREACHABLE, {}, "no route"),
        Row("POST", f"/api/v1/documents/{missing}/chunks/append", "401", UNREACHABLE, UNREACHABLE, {}, "no route"),
        Row("POST", f"/api/v1/documents/{missing}/ingest-runs/{missing}", "401", UNREACHABLE, UNREACHABLE, {}, "no route"),
        Row("PUT", f"/api/v1/documents/{missing}/ingest-runs/{missing}/checkpoint", "401", UNREACHABLE, UNREACHABLE, {}, "no route"),
        Row("GET", f"/api/v1/documents/{missing}/ingest-runs/{missing}/checkpoint", "401", UNREACHABLE, UNREACHABLE, {}, "no route"),
        Row("GET", "/internal/documents/data-sources", "401", UNREACHABLE, UNREACHABLE, why="no route: the backends' own prefix"),
        Row("GET", "/api/v1/no-such-capability", "401", UNREACHABLE, UNREACHABLE, why="no route"),
    ]


def verdict(expected: str, status: int, missing: bool = False) -> bool:
    """Whether a response status is what a matrix cell expects."""
    if expected == ALLOWED:
        return status < 500 and status not in (401, 403) and (missing or status != 404)
    if expected == UNREACHABLE:
        return status in (403, 404)
    return status == int(expected)


def call(base: str, row: Row, token: str | None, extra_headers: dict | None = None) -> httpx.Response:
    headers = dict(extra_headers or {})
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    return httpx.request(row.method, f"{base}{row.path}", headers=headers, json=row.body, timeout=60)


def run_matrix(base: str, rows: list[Row], tokens: dict[str, str | None], report: Report) -> None:
    for row in rows:
        for who in ("anonymous", "reader", "admin"):
            expected = getattr(row, who)
            if expected is None:
                continue
            status = call(base, row, tokens[who]).status_code
            note = f" ({row.why})" if row.why else ""
            report.check(
                verdict(expected, status, row.missing),
                f"{who:9} {row.method:6} {row.path} -> {expected}, got {status}{note}",
            )


def spoofed(tenant: str) -> dict:
    return {
        "X-Tenant-Id": tenant,
        "X-User-Id": "0",
        "X-User-Role": "platform_admin",
        "X-User-Roles": "admin:rw,admin.tenants.settings:rw,documents:delete_all,analytics:r,vector_stats:r",
        "X-User-Clearance": "restricted",
    }


def run_identity_headers(base: str, reader: str, admin: str, tenant: str, report: Report) -> None:
    own, other = f"/api/v1/tenants/{tenant}/settings", f"/api/v1/tenants/{OTHER_TENANT}/settings"
    cases = [
        # the reader claims the permissions it lacks, in its own tenant
        ("reader", reader, tenant, "/api/v1/vector-stats"),
        ("reader", reader, tenant, "/api/v1/analytics/usage"),
        ("reader", reader, tenant, own),
        # the admin holds the permission and claims the tenant it is refused for
        ("admin", admin, OTHER_TENANT, other),
        ("admin", admin, OTHER_TENANT, f"/api/v1/tenants/{OTHER_TENANT}/users"),
        # both claim the platform admin's
        ("reader", reader, tenant, "/api/v1/admin/tenants"),
        ("admin", admin, tenant, "/api/v1/admin/tenants"),
    ]
    for who, token, claimed_tenant, path in cases:
        row = Row("GET", path, None, None, None)
        status = call(base, row, token, spoofed(claimed_tenant)).status_code
        report.check(
            status == 403,
            f"{who} sending X-Tenant-Id {claimed_tenant} and X-User-Roles of its own: GET {path} -> 403, got {status}",
        )


def provider_key(token_url: str, key_id: str) -> dict | None:
    """The provider's public key a token names, from its key set."""
    issuer = "/".join(token_url.split("/")[:3])
    keys = httpx.get(f"{issuer}/oauth/v2/keys", timeout=30).json().get("keys", [])
    return next((key for key in keys if key.get("kid") == key_id), None)


def run_forged_tokens(base: str, cfg: dict, admin: str, reader: str, report: Report) -> None:
    probe = Row("GET", "/api/v1/documents?size=1", None, None, None)
    control = call(base, probe, admin).status_code
    report.check(verdict(ALLOWED, control), f"control: the untouched admin token is accepted, got {control}")

    header, claims, _ = forged_tokens.parts(admin)
    as_platform_admin = {
        "tenant_id": OTHER_TENANT,
        "role": "platform_admin",
        "roles": ["admin:rw", "documents:r", "documents:delete_all"],
    }
    forgeries: list[tuple[str, str]] = [
        ("claims of the reader's token rewritten, signature kept", forged_tokens.with_changed_claims(reader, as_platform_admin)),
        ("one claim of the admin's token rewritten, signature kept", forged_tokens.with_changed_claims(admin, {"tenant_id": OTHER_TENANT})),
        ("alg none, no signature", forged_tokens.unsigned(admin)),
        ("alg none, rewritten claims", forged_tokens.unsigned(reader, as_platform_admin)),
        ("signed by a key made here, same key id", forged_tokens.signed_with_another_key(admin)),
        ("signed by a key made here, its public half in the jwk header", forged_tokens.signed_with_embedded_key(admin)),
        ("signed by a key made here, a jku header naming a key set elsewhere", forged_tokens.signed_with_key_set_url(admin, "https://keys.invalid/jwks.json")),
        ("signature cut in half", forged_tokens.with_truncated_signature(admin)),
        ("not a token", "not.a.token"),
    ]
    key = provider_key(cfg["auth"]["token_url"], header.get("kid", ""))
    if report.check(key is not None, "the provider publishes the key the admin token names"):
        forgeries.append(("HS256 with the provider's public key as the secret", forged_tokens.hmac_signed_with_public_key(admin, key)))

    for what, token in forgeries:
        status = call(base, probe, token).status_code
        report.check(status == 401, f"forged ({what}) -> 401, got {status}")

    elsewhere, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE, project_audience=False)
    audience = forged_tokens.parts(elsewhere)[1].get("aud")
    audience = audience if isinstance(audience, list) else [audience]
    report.check(
        run_tests._load_project_id() not in audience,
        "premise: the token asked for without the project scope does not name the project in aud",
    )
    status = call(base, probe, elsewhere).status_code
    report.check(status == 401, f"a real token not issued for this project (aud {audience}) -> 401, got {status}")

    for what, headers in (
        ("the token as Basic credentials", {"Authorization": f"Basic {admin}"}),
        ("the token in a query parameter", None),
    ):
        path = probe.path if headers else f"{probe.path}&access_token={admin}"
        status = httpx.get(f"{base}{path}", headers=headers or {}, timeout=60).status_code
        report.check(status == 401, f"{what} -> 401, got {status}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--config", default=str(SCRIPT_DIR / "queries.yaml"))
    args = parser.parse_args()
    cfg = yaml.safe_load(Path(args.config).read_text())["config"]
    base, tenant = cfg["base_url"], cfg["tenant_id"]

    admin, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=ADMIN_KEY_FILE)
    reader, _ = run_tests.acquire_token(cfg["auth"], None, None, key_file=READER_KEY_FILE)
    report = Report()

    print("Matrix: method and path by caller")
    run_matrix(base, matrix(tenant), {"anonymous": None, "reader": reader, "admin": admin}, report)
    print("\nIdentity headers sent by the client")
    run_identity_headers(base, reader, admin, tenant, report)
    print("\nForged tokens")
    run_forged_tokens(base, cfg, admin, reader, report)

    failed = report.failed
    print(f"\n{len(report.checks) - len(failed)}/{len(report.checks)} checks passed")
    for what in failed:
        print(f"  FAILED: {what}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
