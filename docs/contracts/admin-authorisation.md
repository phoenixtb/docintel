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

| Coarse role (identity claim `role`, Zitadel role key) | Holds permission | Meaning here |
|---|---|---|
| `platform_admin` | `admin:rw` | acts on every tenant |
| `tenant_admin` | `admin.tenants.settings:rw`, `admin.cache:rw` | acts on its own tenant |
| `tenant_user` | neither | no admin routes (OPA) |

Permission lists per role: `GROUP_ROLES` in `config/zitadel/actions-v2/main.py`.

## Tenant scope

A request whose path names a tenant may proceed only if that tenant is the caller's own
(the `tenant_id` claim of the access token, carried to backends as the identity claim `tenant`),
or the caller is a platform admin.

| Layer | Paths that name a tenant | Tenant read from | Platform admin recognised by |
|---|---|---|---|
| OPA | `/api/v1/tenants/{tenant}/...`, `/api/v1/admin/cache/clear/{tenant}` (`tenant_path_prefixes`) | the segment right after the prefix | `admin:rw` in `input.user.roles` |
| admin-service | any handler with a `tenantId` path variable | the path variable | signed identity claim `role` = `platform_admin` |

Tenant ids are compared exactly (case-sensitive). OPA does not normalise paths: the gateway's
Spring Security firewall answers 400 to any path with `//`, `/./`, `/../`, `;`, or an encoded `/`
or `.` before OPA is asked. The gateway's OPA decision cache keeps the tenant segment of every
tenant path verbatim (`TENANT_PATH_PREFIXES` in `OpaAuthorizationFilter.kt`, kept in step with
`tenant_path_prefixes`).

## Which route has which check

OPA decides which role may call a route. Behind it, the backend repeats two checks so that a
missing or wrong gateway route or policy does not open the route:

- **tenant**: the path tenant must be the caller's own unless the caller is a platform admin
  (`TenantScopeInterceptor` in admin-service, `require_path_tenant_scope` in rag-service) → 403
  `TENANT_SCOPE_VIOLATION`;
- **platform**: the caller must be a platform admin (`@PlatformOnly` + `PlatformAccessPolicy` in
  admin-service, `require_platform_scope` in rag-service) → 403 `PLATFORM_ADMIN_REQUIRED`.

Both read the role from the identity the gateway signed (`internal-auth.md`): a role header on
the request changes nothing, whoever sends it. The finer permission (for example
`admin.tenants.settings:rw` against `tenant_user`) is checked by OPA only.

A backend also knows how the request was authenticated (`internal-auth.md`, GATEWAY or SERVICE
caller). admin-service has no SERVICE callers: it lists no service whose token it accepts, so a
service token is refused with 403 `FORBIDDEN` before any route is reached. rag-service accepts
service tokens from admin-service only and lets that caller through both checks, because
admin-service has already authorised the operation and signs for the tenant it acts on.

| Gateway route | Backend | OPA permission | OPA tenant scope | Backend check |
|---|---|---|---|---|
| `GET,PATCH /api/v1/tenants/{t}/settings` | admin-service | `admin.tenants.settings:rw` | yes | tenant |
| `GET /api/v1/tenants/{t}/users`, `GET .../usage` | admin-service | `admin.tenants.settings:rw` | yes | tenant |
| `PUT /api/v1/tenants/{t}/users/{u}/role` | admin-service | `admin.tenants.settings:rw` | yes | tenant, plus `RoleAssignmentPolicy` |
| `GET,POST /api/v1/tenants/{t}/model-profiles[/seed]`, `PUT,DELETE .../model-profiles/{id}` | admin-service | `admin.tenants.settings:rw` | yes | tenant |
| `POST /api/v1/admin/cache/clear/{t}` | admin-service | `admin.cache:rw` | yes | tenant |
| `DELETE /api/v1/tenants/{t}/settings/invalidate-cache` | rag-service | `admin.tenants.settings:rw` | yes | tenant |
| `DELETE /api/v1/tenants/{t}/model-profiles-cache` | rag-service | `admin.tenants.settings:rw` | yes | tenant |
| `GET /api/v1/tenants/{t}/model-profiles/resolve` | rag-service | `admin.tenants.settings:rw` | yes | tenant |
| `PUT,DELETE /api/v1/tenants/{t}` | admin-service | `admin:rw` | yes | platform, then tenant |
| `GET,POST /api/v1/tenants` | admin-service | `admin:rw` | — | platform |
| `POST /api/v1/admin/cache/clear` (every tenant) | admin-service | `admin:rw` | — | platform |
| `GET /api/v1/admin/stats` | admin-service | `admin:rw` | — | platform |
| `GET,PUT /api/v1/admin/platform/settings` | admin-service | `admin:rw` | — | platform |
| `GET,POST /api/v1/admin/model-profiles`, `PUT,DELETE /api/v1/admin/model-profiles/{id}` | admin-service | `admin:rw` | — | platform; `{id}` of a tenant profile is 404 |
| `DELETE /api/v1/admin/model-profiles-cache` (every tenant) | rag-service | `admin:rw` | — | platform |
| `GET /api/v1/admin/cache/stats` | admin-service | `admin.cache:rw` | — | none needed: the answer is scoped (below) |

`/api/v1/admin/**` maps to admin-service `/internal/**`, so `/api/v1/admin/tenants/{t}/...`
reaches the same handlers as `/api/v1/tenants/{t}/...` but needs `admin:rw` at OPA.

`GET /api/v1/admin/cache/stats` answers `{totalEntries, avgLatencySavedMs, oldestEntry,
newestEntry}`. `totalEntries` counts the whole response cache for a platform admin and the
caller's own tenant's entries for everyone else (`CacheStatsScope`); the `cacheStats` object in
`GET /api/v1/admin/stats` follows the same rule. `hitRate` is no longer returned: it was a
constant, not a measurement.

Every admin-service and document-service route refuses a verified request without a tenant
with 403 `TENANT_IDENTITY_MISSING`; no request is placed in a fallback tenant.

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
3. The full rule with the user's current role (`RoleAssignmentPolicy.decide`), read from the
   grant's role keys whatever its state.
4. Refuse a grant that is not active (`state` other than `USER_GRANT_STATE_ACTIVE`) with 409
   `ROLE_GRANT_INACTIVE`. Deactivating a grant is how an operator revokes a user's access in
   Zitadel; rewriting its roles would answer 200 while the user still had no access, and
   reactivating it would undo the revoke. The grant is reactivated in Zitadel, then the role
   changed.
5. Replace the existing grant's role keys, or create a grant (through the organisation's project
   grant when the organisation is not the project owner).

Any failed, timed-out or unconfigured Zitadel call in steps 2 or 5 is 502
`IDENTITY_PROVIDER_ERROR`; it is never reported as success. A user of another organisation and a
user that does not exist both answer 404 `TENANT_USER_NOT_FOUND` with the same message.

## Identity-provider accounts

admin-service and the claims webhook call Zitadel with separate machine accounts, each PAT in
an env file that only its container loads (`terraform/modules/zitadel/users/main.tf`,
`scripts/lib/zitadel_env.sh`).

| Account | Instance role | Used by | Env file | Calls |
|---|---|---|---|---|
| `docintel-admin-writer` | `IAM_ORG_MANAGER` | admin-service | `config/zitadel/admin-service.env` | org search, create, deactivate; project grant to a tenant org; user search and get; user-grant search, create, update; granted-project search |
| `docintel-admin-sa` | `IAM_OWNER_VIEWER` | docintel-actions | `config/zitadel/actions.env` | user-grant search |

`IAM_ORG_MANAGER` is the narrowest built-in Zitadel role with `org.write`, which Zitadel v4
checks both to create and to deactivate an organisation; the other calls need `org.read`,
`user.read`, `user.grant.read`, `user.grant.write`, `project.read` and `project.grant.write`,
all in the same role. api-gateway and web-ui load neither PAT nor the actions signing key.

**Reach of the writer PAT.** `IAM_ORG_MANAGER` is an instance role, and it carries far more than
admin-service uses: `user.write`, `user.credential.write`, `user.delete`, `user.grant.write`,
`org.member.write`, `org.delete`, `org.idp.write`, `policy.write`, `project.write`,
`project.app.write` and `session.read`/`session.delete`, on every organisation of the instance
(Zitadel v4.12.1 `cmd/defaults.yaml`, `InternalAuthZ.RolePermissionMappings`). Whoever holds the
writer PAT can reset any user's credentials, grant any role in any org, add org owners, delete
orgs and change login policies. The PAT lives only in `admin-service.env` and admin-service's
environment. A custom role limited to admin-service's calls is an open decision
(`docs/dev/MENTAL-MODEL.md` §8).

`docintel-admin-sa` holds no role on the DocIntel project; its PAT is opaque, and the gateway
accepts only JWTs.

## Tenant lifecycle and user list

A tenant's organisation is the one admin-service created for it: admin-service reserves a random
org id per tenant (`admin.tenant_zitadel_orgs`), committed before any remote call, and creates
the org with that id. An org whose name equals the tenant id but whose id differs was created by
someone else and is never used or granted the project. Public org registration and user
self-registration are off for the instance (`terraform/modules/zitadel/project/main.tf`).

| Request | Steps | Refusals | On a Zitadel failure |
|---|---|---|---|
| `POST /api/v1/tenants` | refuse an existing tenant id; reserve the org id, refusing a retired id; find the org by name, or create it with the reserved id; grant it the DocIntel project unless it holds the grant; then insert the tenant row | 409 `TENANT_ALREADY_EXISTS`: the tenant exists. 409 `TENANT_ID_RETIRED`: the id belonged to a deleted tenant. Both before any remote call. 409 `TENANT_ORG_CONFLICT`: an org of the tenant's name has another id, or is not active (a deleted tenant's org keeps its name); nothing is granted or written. | 502 `IDENTITY_PROVIDER_ERROR`; no tenant row. An org created before a failed project grant stays, and a retry, which reuses the reserved id, finds it and adds only the grant. |
| `DELETE /api/v1/tenants/{t}` | refuse `default` and an unknown tenant; in one transaction mark the tenant `DELETING` and record its deletion; answer 202 with the deletion (`status`, `step`, `attempts`, `detail`, `nextAttemptAt`, `requestedAt`, `completedAt`). The removal runs in the background ([ADR-0009](../adr/0009-tenant-deletion-task.md)): the organisation is deactivated, then after 16 minutes documents, conversations, analytics, cache entries, the collection and the bucket are removed, and last the tenant row with the id's retirement. Asking again changes nothing, except that a `BLOCKED` deletion is made due again | 409 `TENANT_PROTECTED`: `default`, the fallback tenant of several services. 404 `TENANT_NOT_FOUND`: no such tenant. | none in the request: a Zitadel failure is a retried step; an organisation that owns the DocIntel project or holds no grant of it blocks the deletion (`status: BLOCKED`) and nothing is removed |
| `GET /api/v1/admin/tenants/{t}/deletion` | the recorded deletion of the tenant, also after the tenant is gone | 404 `TENANT_DELETION_NOT_FOUND`: no deletion of this tenant was ever requested | — |
| `GET /api/v1/tenants/{t}/users` | find the org; search its users in pages of 100 until a page holds fewer; read each user's grant | — | 502 `IDENTITY_PROVIDER_ERROR`, never an empty or partially-roled list. A tenant without an org has no users (200, `[]`). |

Deactivating the org stops new sign-ins. It does not end sessions: the gateway validates JWTs
locally, so access tokens issued before the deletion keep working until they expire, up to 15
minutes, while the tenant's data is being deleted, and can write new rows under the tenant id.

**Tenant ids are not reused.** A deleted tenant's reservation stays with `deleted_at` set
(Flyway V8), and creating a tenant with that id is 409 `TENANT_ID_RETIRED`; otherwise a new
tenant given the id would see the rows those tokens wrote. A tenant deleted before V8, or created
before reservations existed, is retired too when it is deleted. Reusing an id is a manual clean-up
(`docs/dev/MENTAL-MODEL.md` §9); a supported path is an open decision of the tenant lifecycle.

`TenantUser.role` in the user list is the coarse role the user's tokens carry permissions for:
the highest of `platform_admin`, `tenant_admin`, `tenant_user` on the user's active DocIntel
grant, and `""` when the user has no active DocIntel grant naming one of them (no grant, a
deactivated grant, or only unknown role keys). Such a user's token has `role` `tenant_user` but
no permissions (see Token roles), so listing them as `tenant_user` would overstate their access.

## Token roles

The claims webhook (`config/zitadel/actions-v2/main.py`) derives `role`, `roles` and `clearance`
only from the user's grants on the DocIntel project (`ZITADEL_PROJECT_ID`), whether they come
from the webhook payload or from the Management API. A grant on any other project counts for
nothing, whatever its role keys. Without a configured project id no grant counts. The payload
carries only active grants; the Management API search returns grants in every state, so there a
grant counts only when its `state` is `USER_GRANT_STATE_ACTIVE` (a missing or other value does
not). The search runs exactly when the payload holds no active DocIntel grant, so without that
check a grant an operator deactivated would count again on the next token. A user with no
counted grant, or whose grant lookup failed, gets `role` `tenant_user`, no permissions and
clearance `public` in that token.

## Error codes

The body is the problem document of [errors](errors.md).

| Status | `code` | Emitted by | Cause |
|---|---|---|---|
| 400 | (Spring Security default) | api-gateway | the path is rejected by the firewall (see Tenant scope) |
| 403 | `FORBIDDEN` | api-gateway | OPA denied the request (any rule, including tenant scope) |
| 403 | `TENANT_SCOPE_VIOLATION` | admin-service, rag-service, ingestion-service | path tenant ≠ caller tenant and caller is not a platform admin |
| 403 | `PLATFORM_ADMIN_REQUIRED` | admin-service, rag-service | a platform route called by anyone but a platform admin |
| 403 | `TENANT_IDENTITY_MISSING` | every backend but data-loader | the verified caller has no tenant |
| 403 | `USER_IDENTITY_MISSING` | rag-service, analytics-service-py, admin-service | a route that acts for a user (conversations, a query naming a conversation, user settings cache, feedback, `/users/me/preferences`) reached by a caller without a user: a SERVICE caller, or a token without `sub` |
| 403 | `SERVICE_CALLER_REQUIRED` | rag-service, analytics-service-py, document-service | a route written for admin-service (`DELETE /internal/conversations/tenant`; `/internal/analytics/tenant*`; `DELETE /internal/tenant-data`) called by a GATEWAY caller or another backend |
| 503 | `ANALYTICS_STORE_UNAVAILABLE` | analytics-service-py | ClickHouse did not answer a `/internal/analytics/tenant*` call; nothing is reported removed |
| 503 | `TENANT_REMOVAL_PENDING` | analytics-service-py | `DELETE /internal/analytics/tenant`: the removal is queued in ClickHouse and had not finished after 8 seconds; repeat the call |
| 403 | `ROLE_ASSIGNMENT_FORBIDDEN` | admin-service | role assignment refused by the table above |
| 400 | `UNKNOWN_ROLE` | admin-service | `role` is not one of the three coarse roles (exact, lowercase) |
| 400 | `MALFORMED_REQUEST` | admin-service | body missing, not JSON, or without a required field such as `role` (any admin-service endpoint) |
| 400 | `VALIDATION_FAILED` | admin-service | a body field breaks its constraint, e.g. a tenant `id` that is not a tenant id ([tenant-id.md](tenant-id.md)); the message names the fields (any admin-service endpoint) |
| 404 | `TENANT_ORG_NOT_FOUND` | admin-service | role assignment: no Zitadel organisation is named after the tenant |
| 404 | `TENANT_USER_NOT_FOUND` | admin-service | role assignment: the user is not in the tenant's organisation (or does not exist) |
| 404 | `TENANT_NOT_FOUND` | admin-service | tenant delete (before any remote call) or update: no tenant with that id; the detail names the id from the path |
| 404 | `TENANT_DELETION_NOT_FOUND` | admin-service | `GET …/tenants/{t}/deletion`: no deletion of this tenant was ever requested |
| 404 | `MODEL_PROFILE_NOT_FOUND` | admin-service | model profile update or delete: no profile with that id in the addressed scope (a tenant profile's id under the platform path, or the reverse, included) |
| 404 | `NOT_FOUND` | admin-service | nothing is served at the path |
| 405 | `METHOD_NOT_ALLOWED` | admin-service | the path exists and does not take the method; `Allow` names those it does |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | admin-service | a body that is not JSON by its `Content-Type` |
| 409 | `TENANT_ALREADY_EXISTS` | admin-service | tenant create: a tenant with that id exists (before any remote call) |
| 409 | `TENANT_ID_RETIRED` | admin-service | tenant create: the id belonged to a deleted tenant (before any remote call) |
| 409 | `ROLE_GRANT_INACTIVE` | admin-service | role assignment: the user's DocIntel grant is deactivated in Zitadel; reactivate it there first |
| 409 | `TENANT_ORG_CONFLICT` | admin-service | tenant create: a Zitadel organisation with the tenant's name exists that admin-service did not create for it, or that is deactivated |
| 409 | `TENANT_PROTECTED` | admin-service | tenant delete: the tenant is `default` |
| 409 | `TENANT_ORG_PROTECTED` | admin-service | no longer answered by a request: the refusal to deactivate an organisation that owns the DocIntel project or holds no grant of it now blocks the tenant's deletion (`GET …/deletion`: `BLOCKED`) |
| 502 | `IDENTITY_PROVIDER_ERROR` | admin-service | role assignment, tenant create or delete, user list: a Zitadel call failed, timed out or answered unexpectedly, the PAT or project id is not configured, or more than one organisation matches the tenant |
