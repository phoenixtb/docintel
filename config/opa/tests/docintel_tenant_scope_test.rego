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
# The tenant segment cannot be disguised
# ---------------------------------------------------------------------------

test_tenant_admin_cannot_reach_another_tenant_through_a_dot_dot_segment if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/alpha/../beta/users"},
	}
}

test_tenant_admin_cannot_use_a_dot_segment_in_a_tenant_path if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/alpha/./users"},
	}
}

test_tenant_admin_cannot_shift_the_tenant_segment_with_a_double_slash if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants//beta/users"},
	}
}

test_tenant_admin_cannot_use_an_empty_segment_inside_their_own_tenant_path if {
	not authz.allow with input as {
		"user": user("alpha", tenant_admin_roles),
		"request": {"method": "GET", "path": "/api/v1/tenants/alpha//users"},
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
