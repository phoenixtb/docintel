"""
API request/response schemas.

Defined here (rather than main.py) so they can be imported by both
main.py and dependencies.py without circular imports.
"""

from typing import Any

from pydantic import BaseModel, Field


class QueryRequest(BaseModel):
    question: str = Field(..., min_length=1, max_length=2000)
    # Ignored: tenant, roles and user come from the verified request identity. Kept so
    # clients that still send them are not refused.
    tenant_id: str = ""
    user_roles: list[str] = Field(default_factory=list)
    user_id: str | None = None
    document_type: str | None = None
    conversation_id: str | None = None
    top_k: int | None = Field(default=None, ge=1, le=20)
    min_score: float | None = Field(default=None, ge=0.0, le=1.0)
    use_cache: bool = True
    use_reranking: bool = True
    # None = use tenant preference; true/false = per-query override
    thinking_mode: bool | None = None
    # G3: skip prompt build + LLM generation entirely, return sources right
    # after the min-score/top-k gate. Used by the integration harness for
    # cheap retrieval+rerank+abstention-gate checks (no generation cost).
    retrieve_only: bool = False


class QueryResponse(BaseModel):
    answer: str
    thinking: str = ""
    sources: list[dict[str, Any]]
    cache_hit: bool
    latency_ms: int
    model_used: str
    routed_domain: str | None = None
