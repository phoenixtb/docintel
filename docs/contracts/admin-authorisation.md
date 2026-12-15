# Contract — admin authorisation (tenant scope and role assignment)

Who may act on which tenant through `/api/v1/tenants/{tenant}/...`, and who may give a user which
role. Two layers enforce the tenant rule: OPA at the gateway (`config/opa/policies/docintel.rego`,
`tenant_scope_satisfied`) and admin-service (`TenantScopeInterceptor`). The role rule lives in
admin-service only (`domain/RoleAssignmentPolicy.kt`), because OPA does not see request bodies.

## Roles

| Coarse role (`X-User-Role`, Zitadel role key) | Holds permission | Meaning here |
|---|---|---|
| `platform_admin` | `admin:rw` | acts on every tenant |
| `tenant_admin` | `admin.tenants.settings:rw` | acts on its own tenant |
| `tenant_user` | neither | no admin routes (OPA) |

Permission lists per role: `GROUP_ROLES` in `config/zitadel/actions-v2/main.py`.

## Tenant scope

A request whose path names a tenant may proceed only if that tenant is the caller's own
(`tenant_id` claim / `X-Tenant-Id`), or the caller is a platform admin.

| Layer | Tenant read from | Platform admin recognised by |
|---|---|---|
| OPA | segment 4 of `input.request.path` (`/api/v1/tenants/{tenant}/...`) | `admin:rw` in `input.user.roles` |
| admin-service | path variable `tenantId` of any handler (`/internal/tenants/{tenantId}/...`, `/internal/cache/clear/{tenantId}`) | `X-User-Role: platform_admin` |

Tenant ids are compared exactly (case-sensitive). At OPA, a non-platform caller's tenant path
with an empty (`//`), `.` or `..` segment is denied.

## Role assignment — `PUT /api/v1/tenants/{tenant}/users/{userId}/role`

Body `{"role": "platform_admin" | "tenant_admin" | "tenant_user"}`.

| Caller | Target tenant | `platform_admin` | `tenant_admin` | `tenant_user` |
|---|---|---|---|---|
| `platform_admin` | any | allowed | allowed | allowed |
| `tenant_admin` | own | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | allowed | allowed |
| `tenant_admin` | other | 403 `TENANT_SCOPE_VIOLATION` | 403 `TENANT_SCOPE_VIOLATION` | 403 `TENANT_SCOPE_VIOLATION` |
| `tenant_user` | own | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | 403 `ROLE_ASSIGNMENT_FORBIDDEN` | 403 `ROLE_ASSIGNMENT_FORBIDDEN` |

Through the gateway, the cross-tenant and `tenant_user` rows are already denied by OPA with
403 `FORBIDDEN`; the codes above are what admin-service returns when it is reached.

Not covered: the target user's **current** role is not checked, so a tenant admin may change the
role of a user of their own tenant who is currently a platform admin.

## Error codes

Envelope: `{"error": {"code", "message", "request_id"}}`.

| Status | `error.code` | Emitted by | Cause |
|---|---|---|---|
| 403 | `FORBIDDEN` | api-gateway | OPA denied the request (any rule, including tenant scope) |
| 403 | `TENANT_SCOPE_VIOLATION` | admin-service | path tenant ≠ caller tenant and caller is not a platform admin |
| 403 | `ROLE_ASSIGNMENT_FORBIDDEN` | admin-service | role assignment refused by the table above |
| 400 | `UNKNOWN_ROLE` | admin-service | `role` is not one of the three coarse roles (exact, lowercase) |
| 400 | `MALFORMED_REQUEST` | admin-service | body missing, not JSON, or without a required field such as `role` (any admin-service endpoint) |
| 502 | `IDENTITY_PROVIDER_ERROR` | admin-service | the authorised change failed in Zitadel |
