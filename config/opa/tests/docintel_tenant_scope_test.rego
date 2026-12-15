package docintel_tenant_scope_test

import rego.v1

import data.docintel.authz

# Tenant scope of /api/v1/tenants/{tenant}/... routes (docintel.authz.tenant_scope_satisfied).
#
# Permission lists mirror GROUP_ROLES in config/zitadel/actions-v2/main.py.

platform_admin_roles := [
	"documents:r", "documents:rw", "documents:delete_all", "query:execute", "conversations:rw",
	"analytics:r", "analytics:r_all", "analytics:feedback", "ingestion:rw", "admin:rw",
	"vector_stats:r", "models:r", "user.preferences:rw",
]

tenant_admin_roles := [
	"documents:r", "documents:rw", "documents:delete", "query:execute", "conversations:rw",
	"analytics:r", "analytics:feedback", "ingestion:rw", "admin.cache:rw",
	"admin.tenants.settings:rw", "vector_stats:r", "models:r", "user.preferences:rw",
]

tenant_user_roles := [
	"documents:r", "query:execute", "conversations:rw", "analytics:feedback", "models:r",
	"user.preferences:rw",
]

user(tenant, roles) := {"tenant_id": tenant, "roles": roles, "clearance": "internal", "user_id": "u1"}

# Every route the policy opens to admin.tenants.settings:rw, per method it lists.
tenant_admin_routes := [
	{"method": "GET", "suffix": "/settings"},
	{"method": "PATCH", "suffix": "/settings"},
	{"method": "DELETE", "suffix": "/settings/invalidate-cache"},
	{"method": "GET", "suffix": "/users"},
	{"method": "PUT", "suffix": "/users/287364519283746/role"},
	{"method": "GET", "suffix": "/usage"},
	{"method": "GET", "suffix": "/model-profiles"},
	{"method": "POST", "suffix": "/model-profiles"},
	{"method": "POST", "suffix": "/model-profiles/seed"},
	{"method": "PUT", "suffix": "/model-profiles/11111111-1111-1111-1111-111111111111"},
	{"method": "DELETE", "suffix": "/model-profiles/11111111-1111-1111-1111-111111111111"},
	{"method": "DELETE", "suffix": "/model-profiles-cache"},
	{"method": "GET", "suffix": "/model-profiles/resolve"},
]

# Tenant routes the policy opens to admin:rw only.
platform_only_routes := [
	{"method": "PUT", "suffix": ""},
	{"method": "DELETE", "suffix": ""},
]

allowed_routes(caller, tenant, routes) := {r |
	some r in routes
	authz.allow with input as {
		"user": caller,
		"request": {"method": r.method, "path": concat("", ["/api/v1/tenants/", tenant, r.suffix])},
	}
}

# ---------------------------------------------------------------------------
# The matrix
# ---------------------------------------------------------------------------

test_tenant_admin_is_allowed_every_admin_route_of_their_own_tenant if {
	allowed := allowed_routes(user("alpha", tenant_admin_roles), "alpha", tenant_admin_routes)
	missing := {r | some r in tenant_admin_routes; not r in allowed}
	print("own-tenant routes denied:", missing)
	count(missing) == 0
}

test_tenant_admin_is_denied_every_route_of_another_tenant if {
	allowed := allowed_routes(
		user("alpha", tenant_admin_roles), "beta",
		array.concat(tenant_admin_routes, platform_only_routes),
	)
	print("cross-tenant routes allowed:", allowed)
	count(allowed) == 0
}

test_platform_admin_is_allowed_every_tenant_route_of_any_tenant if {
	routes := array.concat(tenant_admin_routes, platform_only_routes)
	every tenant in ["alpha", "beta"] {
		count(allowed_routes(user("platform", platform_admin_roles), tenant, routes)) == count(routes)
	}
}

test_tenant_user_is_denied_every_tenant_route_of_their_own_tenant if {
	allowed := allowed_routes(
		user("alpha", tenant_user_roles), "alpha",
		array.concat(tenant_admin_routes, platform_only_routes),
	)
	print("routes allowed to tenant user:", allowed)
	count(allowed) == 0
}

test_tenant_admin_is_denied_the_platform_only_routes_of_their_own_tenant if {
	count(allowed_routes(user("alpha", tenant_admin_roles), "alpha", platform_only_routes)) == 0
}

# ---------------------------------------------------------------------------
# Headline cases (ADM-01, ADM-02), spelled out
# ---------------------------------------------------------------------------

test_tenant_admin_cannot_change_a_role_in_another_tenant if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "PUT", "path": "/api/v1/tenants/beta/users/287364519283746/role"},
	}
}

test_tenant_admin_cannot_list_the_users_of_another_tenant if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/beta/users"},
	}
}

# ---------------------------------------------------------------------------
# Non-normalised paths. The gateway firewall rejects these before OPA is
# asked; these tests pin what the policy alone would answer.
# ---------------------------------------------------------------------------

# Denied by the route globs, not by tenant scope: "*" does not cross ".".
test_route_globs_do_not_match_a_dot_dot_path_into_another_tenant if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/alpha/../beta/users"},
	}
}

# Denied by tenant scope: the segment after the prefix is "", not "alpha".
test_a_double_slash_before_the_tenant_names_no_tenant if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants//beta/users"},
	}
}

test_tenant_ids_are_compared_exactly if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/Alpha/users"},
	}
}

test_tenant_admin_trailing_slash_on_own_tenant_route_is_allowed if {
	authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/alpha/users/"},
	}
}

# ---------------------------------------------------------------------------
# Semantic cache clearing
# ---------------------------------------------------------------------------

cache_clear(caller, path) if {
	authz.allow with input as {"user": caller, "request": {"method": "POST", "path": path}}
}

test_tenant_admin_cannot_clear_every_tenants_cache if {
	not cache_clear(user("alpha", tenant_admin_roles), "/api/v1/admin/cache/clear")
}

test_platform_admin_clears_every_tenants_cache if {
	cache_clear(user("platform", platform_admin_roles), "/api/v1/admin/cache/clear")
}

test_tenant_admin_clears_their_own_tenants_cache if {
	cache_clear(user("alpha", tenant_admin_roles), "/api/v1/admin/cache/clear/alpha")
}

test_tenant_admin_cannot_clear_another_tenants_cache if {
	not cache_clear(user("alpha", tenant_admin_roles), "/api/v1/admin/cache/clear/beta")
}

test_tenant_admin_cannot_clear_another_numeric_tenants_cache if {
	cache_clear(user("1001", tenant_admin_roles), "/api/v1/admin/cache/clear/1001")
	not cache_clear(user("1001", tenant_admin_roles), "/api/v1/admin/cache/clear/2002")
}

test_tenant_admin_cannot_clear_a_cache_with_an_empty_tenant_segment if {
	not cache_clear(user("alpha", tenant_admin_roles), "/api/v1/admin/cache/clear/")
}

test_platform_admin_clears_any_tenants_cache if {
	cache_clear(user("platform", platform_admin_roles), "/api/v1/admin/cache/clear/beta")
}

test_tenant_user_cannot_clear_their_own_tenants_cache if {
	not cache_clear(user("alpha", tenant_user_roles), "/api/v1/admin/cache/clear/alpha")
}

# Left as is (backlog): cache stats are global, not per tenant.
test_tenant_admin_still_reads_the_global_cache_stats if {
	authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/admin/cache/stats"},
	}
}

# ---------------------------------------------------------------------------
# Paths that name no tenant are unaffected
# ---------------------------------------------------------------------------

test_tenant_scope_does_not_affect_paths_without_a_tenant_segment if {
	authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/documents"},
	}
}

test_platform_admin_still_lists_tenants if {
	authz.allow with input as {
		"user": user("platform", platform_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants"},
	}
}
