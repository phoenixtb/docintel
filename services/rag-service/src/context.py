"""
Async context variables for tenant isolation.

Set by api.dependencies.require_tenant from the verified request identity; read by
the db.py RLS listener and any code that doesn't use FastAPI Depends().

The defaults are "no tenant" and the least-privileged role: under the RLS policies
an empty app.current_tenant matches no row, so code that reaches the database
without a verified identity sees nothing rather than some shared tenant's data.
"""

from contextvars import ContextVar

_tenant_ctx: ContextVar[str] = ContextVar("tenant_id", default="")
_role_ctx: ContextVar[str] = ContextVar("user_role", default="tenant_user")
