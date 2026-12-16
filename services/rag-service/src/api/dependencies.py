"""
FastAPI dependency providers.

All injectable resources live here so endpoints declare what they need
via Depends() rather than reaching into global state directly.

Identity chain (docs/contracts/internal-auth.md):

  require_internal_token  authenticates the gateway's identity token or another
                          backend's service token and returns the verified caller
  require_tenant          refuses a verified request without a tenant and binds
                          the Postgres RLS variables to the verified identity
  extract_user_context    the UserContext of a request with a tenant
  require_user            additionally refuses an identity without a signed user

Tenant, user, role, permissions and clearance come from the verified caller only;
no X-User-*, X-Tenant-* or X-Org-* header is read anywhere in this service. No
database access happens before require_tenant has bound the RLS variables.
"""

import logging
from dataclasses import dataclass, field
from typing import Annotated, Any

from docintel_common.errors import ApiError
from docintel_common.internal_auth import (
    CallerKind,
    CallerRefused,
    VerifiedCaller,
    authenticate_request,
    load_identity_public_keys,
    load_service_public_keys,
)
from docintel_common.security import UserContext
from docintel_common.tracing import TraceContext
from fastapi import Depends, HTTPException, Request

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
# The name the gateway issues identity tokens for on routes to this service.
IDENTITY_AUDIENCE = "rag-service"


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


def require_internal_token(request: Request) -> VerifiedCaller:
    """
    Authenticate the request (docintel_common.internal_auth.authenticate_request).

    The caller is either a user behind the gateway, with the identity the gateway
    signed for this service, or another backend (admin-service) acting for a tenant,
    with no user, the least privileged role and no permissions. Anything else is
    rejected with 403.
    """
    settings: Settings = request.app.state.settings
    try:
        return authenticate_request(
            request.headers,
            audience=IDENTITY_AUDIENCE,
            public_keys=load_identity_public_keys(settings.internal_identity_public_keys),
            service_keys=load_service_public_keys(settings.internal_service_public_keys),
        )
    except ValueError as e:
        logger.error("Identity public keys are unusable; rejecting all requests: %s", e)
        raise HTTPException(status_code=403, detail="Service misconfiguration.") from e
    except CallerRefused as refused:
        logger.warning("Request to %s refused: %s", request.url.path, refused.reason)
        raise HTTPException(
            status_code=403,
            detail=(
                "Missing or invalid internal credentials. "
                "All requests must pass through the API Gateway."
            ),
        ) from refused


CallerDep = Annotated[VerifiedCaller, Depends(require_internal_token)]


async def require_tenant(caller: CallerDep) -> VerifiedCaller:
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
    _role_ctx.set(caller.role)
    # The request id the middleware chose for this request; now with the verified identity.
    TraceContext.set(TraceContext.get_request_id(), caller.tenant_id, caller.user_id)
    return caller


TenantCallerDep = Annotated[VerifiedCaller, Depends(require_tenant)]


def extract_user_context(caller: TenantCallerDep) -> UserContext:
    """
    Build UserContext from the verified caller alone.

    A SERVICE caller has no user, no permissions and the default clearance. The
    organisation is the tenant, and department and region are not part of the signed
    identity, so they take their defaults. The JWT is NOT re-decoded: the gateway is
    the sole JWT validation point.
    """
    return UserContext.from_gateway_headers(
        {
            "X-Tenant-Id": caller.tenant_id,
            "X-User-Id": caller.user_id,
            "X-User-Roles": ",".join(caller.roles),
            "X-User-Clearance": caller.clearance or "internal",
        }
    )


UserContextDep = Annotated[UserContext, Depends(extract_user_context)]


def require_user(user_ctx: UserContextDep) -> UserContext:
    """The UserContext of a request whose identity carries a signed user id."""
    if not user_ctx.user_id:
        raise ApiError(403, USER_IDENTITY_MISSING, "No user in the request identity.")
    return user_ctx


OwnerContextDep = Annotated[UserContext, Depends(require_user)]


def require_path_tenant_scope(tenant_id: str, caller: TenantCallerDep) -> str:
    """
    Authorise a route whose path names a tenant ({tenant_id}).

    The path tenant must be the signed tenant, unless the caller is another service
    (it signs for the tenant it acts on, and is trusted to act on any) or a platform
    admin behind the gateway. Returns the path tenant.
    """
    if caller.kind is CallerKind.SERVICE:
        return tenant_id
    if caller.role == PLATFORM_ADMIN_ROLE:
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


def require_platform_scope(caller: TenantCallerDep) -> VerifiedCaller:
    """Authorise a platform-wide operation: another service, or a platform admin."""
    if caller.kind is CallerKind.SERVICE:
        return caller
    if caller.role == PLATFORM_ADMIN_ROLE:
        return caller
    raise ApiError(403, PLATFORM_ADMIN_REQUIRED, "Only a platform admin may do this.")


# The one backend whose service routes exist here (tenant deletion).
ADMIN_SERVICE = "admin-service"


def require_service_caller(caller: TenantCallerDep) -> VerifiedCaller:
    """
    Authorise a route written for admin-service: never a gateway-forwarded user, and no
    other backend even if this service is later given its key for another purpose.
    """
    if caller.kind is not CallerKind.SERVICE or caller.service != ADMIN_SERVICE:
        raise ApiError(403, SERVICE_CALLER_REQUIRED, "Only admin-service may call this route.")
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
