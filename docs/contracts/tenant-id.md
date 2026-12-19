# Contract: tenant id

A tenant id is chosen when the tenant is created and never changes. It becomes part of an S3
bucket name (`docintel-{id}`), of a Qdrant collection name (`documents_{id}`) and of URLs
between services, so its shape is fixed and checked where an id enters the system.

## Rule

`^[a-z0-9][a-z0-9-]{0,51}[a-z0-9]$`, matched against the whole string (`Matcher.matches()`,
`re.fullmatch`; with `re.match`, `$` would let a trailing newline through): 2 to 53 characters, lowercase letters, digits and
hyphens, starting and ending with a letter or digit.

| Part of the rule | Why |
|---|---|
| lowercase letters, digits, hyphens | S3 bucket names allow nothing else (no underscore); none of them needs escaping in a URL or a collection name |
| at most 53 characters | `docintel-` + id must fit a bucket name's 63 |
| starts and ends with a letter or digit | a bucket name may not end with a hyphen |

| Accepted | Refused |
|---|---|
| `ab`, `e2e`, `alpha`, `acme-corp`, `0a`, `287391823012345678`, 53 × `a` | empty, `a`, 54 × `a`, `Alpha`, `tenant_a`, `-alpha`, `alpha-`, `al.pha`, `al pha`, `al/pha`, `../alpha`, `alpha?x=1`, `alpha%2f`, `älpha` |

## Where it is checked

| Entry | Check | Refusal |
|---|---|---|
| tenant creation, `POST /api/v1/tenants` (admin-service `CreateTenantRequest`) | the `id` of the body | 400 `VALIDATION_FAILED`; no row, no organisation, no bucket |
| every request through the gateway (`TenantFilter`) | the access token's `tenant_id` claim | 403 `TENANT_CLAIM_INVALID`; the request reaches no backend |
| cleanup for another tenant (document-service, `targetTenantId`) | the body field | 400 `TENANT_ID_INVALID` |

Every id that reaches a bucket name or a collection name passed one of these checks: backends
build those names from the tenant of the signed identity or service token
([internal-auth.md](internal-auth.md)), or, in a tenant's deletion, from the id of an existing
row. A platform admin can still name an arbitrary tenant in a path or query parameter
(admin-service `/tenants/{tenantId}/…`, document-service `?tenant_id=`, rag-service tenant
paths); those values are unchecked and reach only database, ClickHouse and cache lookups.

The rule is one constant per service that checks it (`TenantId.PATTERN` in api-gateway,
admin-service, document-service); `TenantIdTest` in each runs the table above.
`scripts/check-tenant-id-copies.sh` (CI) fails when the copies differ beyond the package line.

## Tenants created before the rule

Earlier, creation accepted `_` and up to 64 characters, so a tenant could exist whose bucket
name S3 does not allow. The users of a tenant with such an id are now refused at the gateway. A platform admin can
still delete it: `DELETE /api/v1/tenants/{id}` does not apply the rule to the path. To list
them: `SELECT id FROM admin.tenants WHERE id !~ '^[a-z0-9][a-z0-9-]{0,51}[a-z0-9]$';`
There is no database constraint yet: it would make every update of such a row fail.

Proved by `TenantIdTest` (each service); api-gateway `TenantFilterTest` "rejects a JWT whose
tenant_id claim is not a tenant id with 403 TENANT_CLAIM_INVALID"; admin-service
`TenantLifecycleZitadelTest` "a tenant id that cannot be a bucket name is 400 and nothing is
created anywhere"; document-service `DocumentControllerTest` "POST cleanup preview for a
target that is not a tenant id returns 400 TENANT_ID_INVALID".
