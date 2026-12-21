package docintel_test

import rego.v1

import data.docintel.authz

# ---------------------------------------------------------------------------
# Route RBAC tests (docintel.authz)
# ---------------------------------------------------------------------------

test_platform_admin_can_access_admin_routes if {
    authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "documents:delete_all", "analytics:r_all", "ingestion:rw", "admin:rw", "vector_stats:r", "models:r"],
            "clearance": "restricted",
            "tenant_id": "alpha",
            "user_id":   "u1",
        },
        "request": {"method": "GET", "path": "/api/v1/admin/tenants"},
    }
}

test_tenant_user_can_query if {
    authz.allow with input as {
        "user": {
            "roles":     ["documents:r", "query:execute", "conversations:rw", "analytics:feedback", "models:r"],
            "clearance": "internal",
            "tenant_id": "alpha",
            "user_id":   "u2",
        },
        "request": {"method": "POST", "path": "/api/v1/query"},
    }
}

test_tenant_user_cannot_access_admin if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:r", "query:execute", "conversations:rw"],
            "clearance": "internal",
            "tenant_id": "alpha",
            "user_id":   "u2",
        },
        "request": {"method": "GET", "path": "/api/v1/admin/tenants"},
    }
}

test_tenant_user_cannot_delete_all_documents if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:r", "documents:delete", "query:execute"],
            "clearance": "internal",
            "tenant_id": "alpha",
            "user_id":   "u2",
        },
        "request": {"method": "DELETE", "path": "/api/v1/documents/all"},
    }
}

test_tenant_admin_can_reprocess_a_document if {
    authz.allow with input as {
        "user": {
            "roles":     ["documents:r", "documents:rw", "documents:delete", "query:execute"],
            "clearance": "confidential",
            "tenant_id": "alpha",
            "user_id":   "u1",
        },
        "request": {"method": "POST", "path": "/api/v1/documents/6f1c0d0e-0000-4000-8000-000000000001/reprocess"},
    }
}

test_tenant_user_cannot_reprocess_a_document if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:r", "query:execute", "conversations:rw"],
            "clearance": "internal",
            "tenant_id": "alpha",
            "user_id":   "u2",
        },
        "request": {"method": "POST", "path": "/api/v1/documents/6f1c0d0e-0000-4000-8000-000000000001/reprocess"},
    }
}

test_tenant_admin_can_read_settings if {
    authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "admin.tenants.settings:rw", "models:r"],
            "clearance": "confidential",
            "tenant_id": "alpha",
            "user_id":   "u3",
        },
        "request": {"method": "GET", "path": "/api/v1/tenants/alpha/settings"},
    }
}

test_internal_only_from_path_denied_even_with_write_role if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "admin:rw"],
            "clearance": "restricted",
            "tenant_id": "alpha",
            "user_id":   "u9",
        },
        "request": {"method": "POST", "path": "/api/v1/documents/from-path"},
    }
}

test_internal_only_chunks_bulk_denied if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "admin:rw"],
            "clearance": "restricted",
            "tenant_id": "alpha",
            "user_id":   "u9",
        },
        "request": {"method": "POST", "path": "/api/v1/documents/11111111-1111-1111-1111-111111111111/chunks/bulk"},
    }
}

test_internal_only_chunks_append_denied if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "admin:rw"],
            "clearance": "restricted",
            "tenant_id": "alpha",
            "user_id":   "u9",
        },
        "request": {"method": "POST", "path": "/api/v1/documents/11111111-1111-1111-1111-111111111111/chunks/append"},
    }
}

test_internal_only_ingest_run_check_denied if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "admin:rw"],
            "clearance": "restricted",
            "tenant_id": "alpha",
            "user_id":   "u9",
        },
        "request": {
            "method": "GET",
            "path": "/api/v1/documents/11111111-1111-1111-1111-111111111111/ingest-runs/22222222-2222-2222-2222-222222222222",
        },
    }
}

test_internal_only_ingest_run_checkpoint_denied if {
    every method in ["GET", "PUT"] {
        not authz.allow with input as {
            "user": {
                "roles":     ["documents:rw", "admin:rw"],
                "clearance": "restricted",
                "tenant_id": "alpha",
                "user_id":   "u9",
            },
            "request": {
                "method": method,
                "path": "/api/v1/documents/11111111-1111-1111-1111-111111111111/ingest-runs/22222222-2222-2222-2222-222222222222/checkpoint",
            },
        }
    }
}

test_internal_only_data_sources_denied if {
    not authz.allow with input as {
        "user": {
            "roles":     ["documents:rw", "admin:rw"],
            "clearance": "restricted",
            "tenant_id": "alpha",
            "user_id":   "u9",
        },
        "request": {"method": "GET", "path": "/api/v1/documents/data-sources"},
    }
}

test_empty_roles_denied if {
    not authz.allow with input as {
        "user": {
            "roles":     [],
            "clearance": "internal",
            "tenant_id": "alpha",
            "user_id":   "u4",
        },
        "request": {"method": "GET", "path": "/api/v1/documents"},
    }
}
