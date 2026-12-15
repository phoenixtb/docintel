# Contract — admin authorisation (tenant scope and role assignment)

Who may act on which tenant, and who may give a user which role. Up to three checks apply to a
request, and not every route has all three; the [route table](#which-route-has-which-check) says
which. The role-assignment rule lives in admin-service only (`domain/RoleAssignmentPolicy.kt`),
because OPA does not see request bodies or the target user's current role.

| Check | Where | Decides |
|---|---|---|
| Route permission | OPA, `route_requires_role` in `config/opa/policies/docintel.rego` | which permission the method and path need |
| Tenant scope (gateway) | OPA, `tenant_scope_satisfied` | whether the tenant named in the path is the caller's |
| Tenant scope (service) | admin-service, `tenant/TenantScopeInterceptor.kt` | the same, for every handler with a `{tenantId}` path variable |

## Roles

| Coarse role (`X-User-Role`, Zitadel role key) | Holds permission | Meaning here |
|---|---|---|
| `platform_admin` | `admin:rw` | acts on every tenant |
| `tenant_admin` | `admin.tenants.settings:rw`, `admin.cache:rw` | acts on its own tenant |
| `tenant_user` | neither | no admin routes (OPA) |

Permission lists per role: `GROUP_ROLES` in `config/zitadel/actions-v2/main.py`.

## Tenant scope

A request whose path names a tenant may proceed only if that tenant is the caller's own
(`tenant_id` claim / `X-Tenant-Id`), or the caller is a platform admin.

| Layer | Paths that name a tenant | Tenant read from | Platform admin recognised by |
|---|---|---|---|
| OPA | `/api/v1/tenants/{tenant}/...`, `/api/v1/admin/cache/clear/{tenant}` (`tenant_path_prefixes`) | the segment right after the prefix | `admin:rw` in `input.user.roles` |
| admin-service | any handler with a `tenantId` path variable | the path variable | `X-User-Role: platform_admin` |

Tenant ids are compared exactly (case-sensitive). OPA does not normalise paths: the gateway's
Spring Security firewall answers 400 to any path with `//`, `/./`, `/../`, `;`, or an encoded `/`
or `.` before OPA is asked. The gateway's OPA decision cache keeps the tenant segment of every
tenant path verbatim (`TENANT_PATH_PREFIXES` in `OpaAuthorizationFilter.kt`, kept in step with
`tenant_path_prefixes`).

## Which route has which check

"Service scope" means `TenantScopeInterceptor` runs. No backend repeats the route-permission
check, so where the service scope is "—" or the route is platform-only, OPA is the only layer
that refuses a caller with the wrong role.

| Gateway route | Backend | OPA permission | OPA tenant scope | Service scope |
|---|---|---|---|---|
| `GET,PATCH /api/v1/tenants/{t}/settings` | admin-service | `admin.tenants.settings:rw` | yes | yes |
| `GET /api/v1/tenants/{t}/users`, `GET .../usage` | admin-service | `admin.tenants.settings:rw` | yes | yes |
| `PUT /api/v1/tenants/{t}/users/{u}/role` | admin-service | `admin.tenants.settings:rw` | yes | yes, plus `RoleAssignmentPolicy` |
| `GET,POST /api/v1/tenants/{t}/model-profiles[/seed]`, `PUT,DELETE .../model-profiles/{id}` | admin-service | `admin.tenants.settings:rw` | yes | yes |
| `POST /api/v1/admin/cache/clear/{t}` | admin-service | `admin.cache:rw` | yes | yes |
| `DELETE /api/v1/tenants/{t}/settings/invalidate-cache` | rag-service | `admin.tenants.settings:rw` | yes | — |
| `DELETE /api/v1/tenants/{t}/model-profiles-cache` | rag-service | `admin.tenants.settings:rw` | yes | — |
| `GET /api/v1/tenants/{t}/model-profiles/resolve` | rag-service | `admin.tenants.settings:rw` | yes | — |
| `PUT,DELETE /api/v1/tenants/{t}` | admin-service | `admin:rw` | yes | yes (a tenant admin's own tenant passes it) |
| `GET,POST /api/v1/tenants` | admin-service | `admin:rw` | — | — |
| `POST /api/v1/admin/cache/clear` (every tenant) | admin-service | `admin:rw` | — | — |
| `GET,PUT /api/v1/admin/platform/settings` | admin-service | `admin:rw` | — | — |
| `GET,POST /api/v1/admin/model-profiles`, `PUT,DELETE /api/v1/admin/model-profiles/{id}` | admin-service | `admin:rw` | — | — |
| `GET /api/v1/admin/cache/stats` (every tenant) | admin-service | `admin.cache:rw` | — | — |

`/api/v1/admin/**` maps to admin-service `/internal/**`, so `/api/v1/admin/tenants/{t}/...`
reaches the same handlers as `/api/v1/tenants/{t}/...` but needs `admin:rw` at OPA.

## Role assignment — `PUT /api/v1/tenants/{tenant}/users/{userId}/role`

Body `{"role": "platform_admin" | "tenant_admin" | "tenant_user"}`.

| Caller | Target tenant | Target currently `platform_admin` | `platform_admin` | `tenant_admin` | `tenant_user` |
|---|---|---|---|---|---|
| `platform_admin` | any | either | allowed | allowed | allowed |
| `tenant_admin` | own | no | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | allowed | allowed |
| `tenant_admin` | own | yes | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | 403 `ROLE_ASSIGNMENT_FORBIDDEN` |
| `tenant_admin` | other | either | 403 `TENANT_SCOPE_VIOLATION` | 403 `TENANT_SCOPE_VIOLATION` | 403 `TENANT_SCOPE_VIOLATION` |
| `tenant_user` | own | either | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | 403 `ROLE_ASSIGNMENT_FORBIDDEN` |

Through the gateway, the cross-tenant and `tenant_user` rows are already denied by OPA with
403 `FORBIDDEN`; the codes above are what admin-service returns when it is reached.

Order in admin-service, so that a refusal never writes to Zitadel:
1. Rules that need no lookup (`RoleAssignmentPolicy.decideBeforeLookup`).
2. Look up in Zitadel: the tenant's organisation (name equal to the tenant id ignoring case), the
   user in that organisation, the user's grant on the DocIntel project.
3. The full rule with the user's current role (`RoleAssignmentPolicy.decide`).
4. Replace the existing grant's role keys, or create a grant (through the organisation's project
   grant when the organisation is not the project owner).

Any failed, timed-out or unconfigured Zitadel call in steps 2 or 4 is 502
`IDENTITY_PROVIDER_ERROR`; it is never reported as success. A user of another organisation and a
user that does not exist both answer 404 `TENANT_USER_NOT_FOUND` with the same message.

Step 4 needs a Zitadel credential that may write user grants. The account the bundled Terraform
provisions is read-only, so on a stock install a permitted change ends in 502
`IDENTITY_PROVIDER_ERROR`; refusals (steps 1 and 3) and lookups (step 2) are unaffected.

## Error codes

Envelope: `{"error": {"code", "message", "request_id"}}`.

| Status | `error.code` | Emitted by | Cause |
|---|---|---|---|
| 400 | (Spring Security default) | api-gateway | the path is rejected by the firewall (see Tenant scope) |
| 403 | `FORBIDDEN` | api-gateway | OPA denied the request (any rule, including tenant scope) |
| 403 | `TENANT_SCOPE_VIOLATION` | admin-service | path tenant ≠ caller tenant and caller is not a platform admin |
| 403 | `ROLE_ASSIGNMENT_FORBIDDEN` | admin-service | role assignment refused by the table above |
| 400 | `UNKNOWN_ROLE` | admin-service | `role` is not one of the three coarse roles (exact, lowercase) |
| 400 | `MALFORMED_REQUEST` | admin-service | body missing, not JSON, or without a required field such as `role` (any admin-service endpoint) |
| 404 | `TENANT_ORG_NOT_FOUND` | admin-service | role assignment: no Zitadel organisation is named after the tenant |
| 404 | `TENANT_USER_NOT_FOUND` | admin-service | role assignment: the user is not in the tenant's organisation (or does not exist) |
| 502 | `IDENTITY_PROVIDER_ERROR` | admin-service | a Zitadel call failed, timed out or answered unexpectedly, the PAT or project id is not configured, or more than one organisation matches the tenant |
