"""
FastAPI dependency providers.

All injectable resources live here so endpoints declare what they need
via Depends() rather than reaching into global state directly.

Identity chain (docs/contracts/internal-auth.md):

  require_internal_token  verifies the HMAC and reports the caller kind
  require_tenant          refuses a verified request without a tenant and binds
                          the Postgres RLS variables to the verified identity
  extract_user_context    the UserContext of a request with a tenant
  require_user            additionally refuses an identity without a signed user

Nothing reads X-Tenant-Id or X-User-Id except through this chain, and no
database access happens before require_tenant has bound the RLS variables.
"""

import logging
from dataclasses import dataclass, field
from typing import Annotated, Any

from docintel_common.errors import ApiError
from docintel_common.internal_auth import CallerKind, VerifiedCaller, verify_caller
from docintel_common.security import UserContext
from docintel_common.tracing import TraceContext
from fastapi import Depends, Header, HTTPException, Request

from ..config import Settings
from ..context import _role_ctx, _tenant_ctx
from ..pipelines.query import RAGService
from ..tracing import LangfuseTracer
from ..utils.asyncio import _run_db
from .schemas import QueryRequest

logger = logging.getLogger(__name__)

# Error codes (docs/contracts): stable strings clients branch on.
TENANT_IDENTITY_MISSING = "TENANT_IDENTITY_MISSING"
USER_IDENTITY_MISSING = "USER_IDENTITY_MISSING"
TENANT_SCOPE_VIOLATION = "TENANT_SCOPE_VIOLATION"
PLATFORM_ADMIN_REQUIRED = "PLATFORM_ADMIN_REQUIRED"
SERVICE_CALLER_REQUIRED = "SERVICE_CALLER_REQUIRED"

PLATFORM_ADMIN_ROLE = "platform_admin"
# The least-privileged coarse role, used whenever no gateway-forwarded role applies.
LEAST_PRIVILEGED_ROLE = "tenant_user"


def get_settings(request: Request) -> Settings:
    """Return the Settings instance stored on app.state."""
    settings: Settings = request.app.state.settings
    return settings


def get_rag_service(request: Request) -> RAGService:
    """Return the RAGService instance stored on app.state."""
    rag_service: RAGService = request.app.state.rag_service
    return rag_service


def get_tracer(request: Request) -> LangfuseTracer:
    """Return the LangfuseTracer instance stored on app.state."""
    tracer: LangfuseTracer = request.app.state.tracer
    return tracer


# ---------------------------------------------------------------------------
# Inter-service authentication + claim extraction
# ---------------------------------------------------------------------------


def require_internal_token(
    request: Request,
    x_internal_service_token: Annotated[
        str | None, Header(alias="X-Internal-Service-Token")
    ] = None,
    x_request_id: Annotated[str | None, Header(alias="X-Request-Id")] = None,
    x_tenant_id: Annotated[str | None, Header(alias="X-Tenant-Id")] = None,
    x_user_id: Annotated[str | None, Header(alias="X-User-Id")] = None,
) -> VerifiedCaller:
    """
    Verify X-Internal-Service-Token HMAC before trusting any X-* headers.

    Accepts the gateway form HMAC("{requestId}:{tenantId}:{userId}") and the service
    form HMAC(":{tenantId}:") that other services (admin-service) send, and returns
    which one matched; see docintel_common.internal_auth.verify_caller. A SERVICE
    caller's X-User-Id is not signed and is dropped. Anything else is rejected with 403.
    """
    settings: Settings = request.app.state.settings
    secret = settings.internal_gateway_secret

    if not secret:
        # Secret not configured — service misconfiguration, fail closed.
        logger.error("INTERNAL_GATEWAY_SECRET is not set; rejecting all requests.")
        raise HTTPException(status_code=403, detail="Service misconfiguration.")

    caller = verify_caller(
        token=x_internal_service_token or "",
        request_id=x_request_id or "",
        tenant_id=x_tenant_id or "",
        user_id=x_user_id or "",
        secret=secret,
    )
    if caller is None:
        logger.warning(
            "Invalid X-Internal-Service-Token — request may have bypassed the gateway "
            "(request_id=%s, tenant=%s, user=%s)",
            x_request_id,
            x_tenant_id,
            x_user_id,
        )
        raise HTTPException(
            status_code=403,
            detail=(
                "Missing or invalid internal service token. "
                "All requests must pass through the API Gateway."
            ),
        )
    return caller


CallerDep = Annotated[VerifiedCaller, Depends(require_internal_token)]


def coarse_role(caller: VerifiedCaller, x_user_role: str | None) -> str:
    """
    The coarse role for RLS and platform-wide checks.

    Only the gateway forwards X-User-Role (from the validated token, after stripping any
    client copy). It is not covered by the signature (a known limit of the contract), so a
    SERVICE caller's copy is ignored and that caller runs as the least-privileged role.
    """
    if caller.kind is CallerKind.GATEWAY and x_user_role:
        return x_user_role
    return LEAST_PRIVILEGED_ROLE


async def require_tenant(
    caller: CallerDep,
    x_user_role: Annotated[str | None, Header(alias="X-User-Role")] = None,
) -> VerifiedCaller:
    """
    Refuse a verified request that names no tenant, then bind the request's
    Postgres RLS variables and log context to the verified identity.

    async on purpose: a sync dependency runs in a worker thread, and ContextVars set
    there would not reach the endpoint. Set here, they are visible to the endpoint, to
    _run_db (which copies the context) and to tasks the endpoint spawns.
    """
    if not caller.tenant_id:
        logger.warning("Verified request without a tenant refused (caller=%s)", caller.kind)
        raise ApiError(403, TENANT_IDENTITY_MISSING, "No tenant in the request identity.")
    _tenant_ctx.set(caller.tenant_id)
    _role_ctx.set(coarse_role(caller, x_user_role))
    # The request id the middleware chose for this request; now with the verified identity.
    TraceContext.set(TraceContext.get_request_id(), caller.tenant_id, caller.user_id)
    return caller


TenantCallerDep = Annotated[VerifiedCaller, Depends(require_tenant)]


def extract_user_context(
    caller: TenantCallerDep,
    x_user_roles: Annotated[str | None, Header(alias="X-User-Roles")] = None,
    x_user_clearance: Annotated[str | None, Header(alias="X-User-Clearance")] = None,
    x_org_id: Annotated[str | None, Header(alias="X-Org-Id")] = None,
    x_user_department: Annotated[str | None, Header(alias="X-User-Department")] = None,
    x_user_region: Annotated[str | None, Header(alias="X-User-Region")] = None,
) -> UserContext:
    """
    Build UserContext from the verified identity and the gateway-forwarded attributes.

    Tenant and user come from the verified caller only; the user id is empty for a
    SERVICE caller. The JWT is NOT re-decoded — the gateway is the sole JWT validation point.
    """
    headers = {
        "X-Tenant-Id": caller.tenant_id,
        "X-User-Id": caller.user_id,
        "X-User-Roles": x_user_roles or "",
        "X-User-Clearance": x_user_clearance or "internal",
        "X-Org-Id": x_org_id or caller.tenant_id,
        "X-User-Department": x_user_department,
        "X-User-Region": x_user_region or "global",
    }
    return UserContext.from_gateway_headers(headers)


UserContextDep = Annotated[UserContext, Depends(extract_user_context)]


def require_user(user_ctx: UserContextDep) -> UserContext:
    """The UserContext of a request whose identity carries a signed user id."""
    if not user_ctx.user_id:
        raise ApiError(403, USER_IDENTITY_MISSING, "No user in the request identity.")
    return user_ctx


OwnerContextDep = Annotated[UserContext, Depends(require_user)]


def require_path_tenant_scope(
    tenant_id: str,
    caller: TenantCallerDep,
    x_user_role: Annotated[str | None, Header(alias="X-User-Role")] = None,
) -> str:
    """
    Authorise a route whose path names a tenant ({tenant_id}).

    The path tenant must be the signed tenant, unless the caller is another service
    (it signs for the tenant it acts on, and is trusted to act on any) or a platform
    admin behind the gateway. Returns the path tenant.
    """
    if caller.kind is CallerKind.SERVICE:
        return tenant_id
    if coarse_role(caller, x_user_role) == PLATFORM_ADMIN_ROLE:
        return tenant_id
    if tenant_id != caller.tenant_id:
        logger.warning("Path tenant %s refused for caller tenant %s", tenant_id, caller.tenant_id)
        raise ApiError(
            403,
            TENANT_SCOPE_VIOLATION,
            f"Tenant '{caller.tenant_id}' may not act on tenant '{tenant_id}'.",
        )
    return tenant_id


PathTenantDep = Annotated[str, Depends(require_path_tenant_scope)]


def require_platform_scope(
    caller: TenantCallerDep,
    x_user_role: Annotated[str | None, Header(alias="X-User-Role")] = None,
) -> VerifiedCaller:
    """Authorise a platform-wide operation: another service, or a platform admin."""
    if caller.kind is CallerKind.SERVICE:
        return caller
    if coarse_role(caller, x_user_role) == PLATFORM_ADMIN_ROLE:
        return caller
    raise ApiError(403, PLATFORM_ADMIN_REQUIRED, "Only a platform admin may do this.")


def require_service_caller(caller: TenantCallerDep) -> VerifiedCaller:
    """Authorise a route meant only for other services, never for a gateway-forwarded user."""
    if caller.kind is not CallerKind.SERVICE:
        raise ApiError(403, SERVICE_CALLER_REQUIRED, "Only another service may call this route.")
    return caller


# Type aliases for DI
SettingsDep = Annotated[Settings, Depends(get_settings)]
RAGServiceDep = Annotated[RAGService, Depends(get_rag_service)]
TracerDep = Annotated[LangfuseTracer, Depends(get_tracer)]
ServiceCallerDep = Annotated[VerifiedCaller, Depends(require_service_caller)]
# For platform-wide routes that read no identity beyond the check itself.
PLATFORM_SCOPE = [Depends(require_platform_scope)]


# ---------------------------------------------------------------------------
# Conversation history dependency
# ---------------------------------------------------------------------------


@dataclass
class LoadedHistory:
    messages: list[dict[str, Any]] = field(default_factory=list)
    context_state: dict[str, Any] = field(default_factory=dict)


async def get_conversation_history(
    request: QueryRequest,
    rag_service: RAGServiceDep,
    user_ctx: UserContextDep,
) -> LoadedHistory:
    """
    Load conversation history and context_state for the current request.

    Returns an empty LoadedHistory when no conversation_id is provided. A conversation
    is read only for its owner (tenant and signed user); someone else's reads as empty,
    exactly like an id that does not exist. Naming a conversation without a signed user
    is refused with 403 USER_IDENTITY_MISSING.
    DB errors are propagated as 500 HTTPException so the caller can handle them.
    """
    conversation_id = request.conversation_id
    if not conversation_id:
        return LoadedHistory()
    owner = require_user(user_ctx)
    try:
        messages, context_state = await _run_db(
            lambda: rag_service._load_conversation_history(
                conversation_id, owner.tenant_id, owner.user_id
            )
        )
        return LoadedHistory(messages=messages, context_state=context_state)
    except Exception as e:
        logger.error("Failed to load conversation history: %s", e)
        raise HTTPException(status_code=500, detail="Failed to load conversation history")


ConversationHistoryDep = Annotated[LoadedHistory, Depends(get_conversation_history)]
