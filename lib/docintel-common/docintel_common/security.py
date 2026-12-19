"""
Security domain models shared across DocIntel services.

Classification hierarchy (ascending clearance):
  public < internal < confidential < restricted

UserContext is built by rag-service from the verified caller of a request.
DocumentACL is stored as Qdrant point payload metadata at ingestion time; acl_permits
is the rule that reads it.
RetrievalAuditEvent is emitted as a structured log entry per RAG query.
"""

from __future__ import annotations

from datetime import datetime
from enum import Enum
from typing import Optional

from pydantic import BaseModel, Field


class Classification(str, Enum):
    PUBLIC = "public"
    INTERNAL = "internal"
    CONFIDENTIAL = "confidential"
    RESTRICTED = "restricted"


CLASSIFICATION_ORDER: dict[Classification, int] = {
    Classification.PUBLIC: 0,
    Classification.INTERNAL: 1,
    Classification.CONFIDENTIAL: 2,
    Classification.RESTRICTED: 3,
}


def clearance_permits(user_clearance: Classification, doc_classification: Classification) -> bool:
    """Return True if the user's clearance level covers the document classification."""
    return CLASSIFICATION_ORDER[user_clearance] >= CLASSIFICATION_ORDER[doc_classification]


class DocumentACL(BaseModel):
    """
    Who in the tenant may read a document; stored on every chunk of it.

    The default is the baseline: internal, open to every member of the tenant.
    The rule that reads it is `acl_permits`.
    """

    classification: Classification = Classification.INTERNAL
    # coarse roles (tenant_user, tenant_admin, platform_admin)
    allowed_roles: list[str] = Field(default_factory=list)
    # user ids named individually
    allowed_users: list[str] = Field(default_factory=list)

    def to_meta(self) -> dict:
        """Serialize to a flat dict suitable for Qdrant point payload storage."""
        return {
            "classification": self.classification.value,
            "allowed_roles": self.allowed_roles,
            "allowed_users": self.allowed_users,
        }


class UserContext(BaseModel):
    """
    The verified caller as the read rule sees it.

      user_id    the user, empty for a service caller
      tenant_id  the tenant, empty when the request carried none
      role       the coarse role (tenant_user, tenant_admin, platform_admin): what
                 `allowed_roles` of a document is compared with
      roles      fine-grained permissions (documents:rw, query:execute, …): what a
                 route requires, never what a document's ACL lists
      clearance  None when the identity carries none or an unknown one: such a
                 caller reads no document
    """

    user_id: str
    org_id: str
    tenant_id: str
    role: str = ""
    roles: list[str] = Field(default_factory=list)
    clearance: Optional[Classification] = None

    def has_role(self, role: str) -> bool:
        return role in self.roles

    def clearance_permits(self, classification: Classification) -> bool:
        return self.clearance is not None and clearance_permits(self.clearance, classification)

    def readable_classifications(self) -> list[str]:
        """The classifications at or below the caller's clearance; none without a clearance."""
        if self.clearance is None:
            return []
        top = CLASSIFICATION_ORDER[self.clearance]
        return [c.value for c, level in CLASSIFICATION_ORDER.items() if level <= top]

    @classmethod
    def from_gateway_headers(cls, headers: dict) -> "UserContext":
        """
        Build UserContext from a dict of identity values keyed like the gateway's headers.

        A missing tenant or user stays the empty string: no shared tenant is
        substituted, so a caller that needs one must refuse the request. A missing or
        unknown clearance stays None: no clearance is substituted either.
        """
        raw_roles = headers.get("x-user-roles") or headers.get("X-User-Roles") or ""
        roles = [r.strip() for r in raw_roles.split(",") if r.strip()] if raw_roles else []

        raw_clearance = headers.get("x-user-clearance") or headers.get("X-User-Clearance") or ""
        try:
            clearance: Optional[Classification] = Classification(raw_clearance.strip().lower())
        except ValueError:
            clearance = None

        tenant_id = headers.get("x-tenant-id") or headers.get("X-Tenant-Id") or ""
        org_id = headers.get("x-org-id") or headers.get("X-Org-Id") or tenant_id
        user_id = headers.get("x-user-id") or headers.get("X-User-Id") or ""
        role = headers.get("x-user-role") or headers.get("X-User-Role") or ""

        return cls(
            user_id=user_id,
            org_id=org_id,
            tenant_id=tenant_id,
            role=role,
            roles=roles,
            clearance=clearance,
        )


def acl_permits(user: UserContext, acl: dict) -> bool:
    """
    The read rule of docs/contracts/document-acl.md over a chunk's ACL fields
    (`classification`, `allowed_roles`, `allowed_users`, as in a point's `meta`).

    clearance ≥ classification, and either both lists are empty or the caller's role
    is listed or the caller is named. A chunk without a classification is `internal`
    (chunks written before ACLs existed); a classification or a list that is not what
    the contract writes permits nobody.
    """
    raw = acl.get("classification")
    try:
        classification = Classification.INTERNAL if raw is None else Classification(raw)
    except ValueError:
        return False
    if not user.clearance_permits(classification):
        return False
    roles, users = acl.get("allowed_roles"), acl.get("allowed_users")
    roles = [] if roles is None else roles
    users = [] if users is None else users
    if not isinstance(roles, list) or not isinstance(users, list):
        return False
    if not roles and not users:
        return True
    return (bool(user.role) and user.role in roles) or (bool(user.user_id) and user.user_id in users)


class RetrievalAuditEvent(BaseModel):
    """Structured audit log emitted by OpaChunkValidator after every RAG retrieval."""

    request_id: str
    user_id: str
    org_id: str
    tenant_id: str
    query: str
    retrieved_chunk_ids: list[str]
    denied_chunk_ids: list[str]
    document_ids: list[str]
    timestamp: datetime
    latency_ms: int
