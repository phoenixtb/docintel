"""
Database module for conversation persistence.
Uses SQLAlchemy with psycopg2 for PostgreSQL access.
"""

import uuid
from datetime import UTC, datetime
from typing import TYPE_CHECKING, Any

from sqlalchemy import (
    DateTime,
    ForeignKey,
    Integer,
    String,
    Text,
    create_engine,
    desc,
    event,
    func,
    text,
)
from sqlalchemy.dialects.postgresql import JSONB, UUID
from sqlalchemy.engine import URL, make_url
from sqlalchemy.orm import (
    DeclarativeBase,
    Mapped,
    Session,
    mapped_column,
    relationship,
    sessionmaker,
)

from .config import get_settings as _get_settings
from .context import _role_ctx, _tenant_ctx


def psycopg2_url(url: str) -> URL:
    """
    Pin a bare ``postgresql://`` URL to the psycopg2 driver this service ships.

    SQLAlchemy 2.1 changed the default driver for ``postgresql://`` from psycopg2
    to psycopg (v3), which is not installed. POSTGRES_URL stays a plain libpq URL
    because other services pass the same form straight to ``psycopg2.connect``.
    An explicit driver (``postgresql+...://``) is left untouched.
    """
    parsed = make_url(url)
    if parsed.drivername == "postgresql":
        return parsed.set(drivername="postgresql+psycopg2")
    return parsed


engine = create_engine(
    psycopg2_url(_get_settings().postgres_url),
    pool_size=5,
    max_overflow=10,
    pool_pre_ping=True,
    # Questions, answers and summaries are parameters; error texts reach the log.
    hide_parameters=True,
)
SessionLocal = sessionmaker(bind=engine, autocommit=False, autoflush=False)


if TYPE_CHECKING:
    from sqlalchemy.engine import Connection


@event.listens_for(engine, "begin")
def _set_rls_on_begin(conn: Connection) -> None:
    """
    Set PostgreSQL RLS session variables at the start of each transaction.

    Without a verified identity the tenant is the empty string (context.py), which
    the policies match to no row.
    """
    tenant_id = _tenant_ctx.get()
    role = _role_ctx.get()
    conn.execute(text("SET LOCAL app.current_tenant = :tid"), {"tid": tenant_id})
    conn.execute(text("SET LOCAL app.user_role = :role"), {"role": role})


class Base(DeclarativeBase):
    pass


class Conversation(Base):
    __tablename__ = "conversations"
    __table_args__ = {"schema": "conversations"}

    id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), primary_key=True, default=uuid.uuid4)
    tenant_id: Mapped[str] = mapped_column(String(64), nullable=False)
    user_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    title: Mapped[str] = mapped_column(String(500), nullable=False, default="New Conversation")
    session_summary: Mapped[str | None] = mapped_column(Text, nullable=True)
    summary_upto_count: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    created_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True, server_default=func.now()
    )
    updated_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True, server_default=func.now(), onupdate=func.now()
    )

    messages: Mapped[list[Message]] = relationship(
        "Message",
        back_populates="conversation",
        cascade="all, delete-orphan",
        order_by="Message.created_at",
    )


class Message(Base):
    __tablename__ = "messages"
    __table_args__ = {"schema": "conversations"}

    id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), primary_key=True, default=uuid.uuid4)
    conversation_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True),
        ForeignKey("conversations.conversations.id", ondelete="CASCADE"),
        nullable=False,
    )
    role: Mapped[str] = mapped_column(String(20), nullable=False)  # user, assistant, system
    content: Mapped[str] = mapped_column(Text, nullable=False)
    sources: Mapped[Any] = mapped_column(JSONB, nullable=True)
    metadata_: Mapped[Any] = mapped_column("metadata", JSONB, nullable=True, default=dict)
    created_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True, server_default=func.now()
    )

    conversation: Mapped[Conversation] = relationship("Conversation", back_populates="messages")


# =============================================================================
# Repository functions
#
# A conversation belongs to one user of one tenant. Every function takes both,
# keyword-only and required, and matches rows on both: someone else's
# conversation reads exactly like one that does not exist. Rows without a
# user_id (created before ownership was enforced) match no user. The only
# tenant-wide operation is the service-only delete in api/main.py.
# =============================================================================


class ConversationNotFoundError(LookupError):
    """The conversation does not exist for this tenant and user."""


def get_db() -> Session:
    """Get a database session."""
    return SessionLocal()


def _find_owned(
    db: Session, conversation_id: str, *, tenant_id: str, user_id: str
) -> Conversation | None:
    """The conversation if it belongs to this tenant and user, else None."""
    if not tenant_id or not user_id:
        return None
    return (
        db.query(Conversation)
        .filter(
            Conversation.id == conversation_id,
            Conversation.tenant_id == tenant_id,
            Conversation.user_id == user_id,
        )
        .first()
    )


def create_conversation(
    *,
    tenant_id: str,
    user_id: str,
    title: str = "New Conversation",
) -> dict[str, Any]:
    """Create a new conversation owned by user_id."""
    if not tenant_id or not user_id:
        raise ValueError("A conversation needs a tenant and an owning user")
    with get_db() as db:
        conv = Conversation(tenant_id=tenant_id, user_id=user_id, title=title)
        db.add(conv)
        db.commit()
        db.refresh(conv)
        return _conv_to_dict(conv, include_messages=False)


def list_conversations(
    *,
    tenant_id: str,
    user_id: str,
    limit: int = 50,
    offset: int = 0,
) -> list[dict[str, Any]]:
    """List the user's conversations, most recent first."""
    if not tenant_id or not user_id:
        return []
    with get_db() as db:
        convs = (
            db.query(Conversation)
            .filter(Conversation.tenant_id == tenant_id, Conversation.user_id == user_id)
            .order_by(desc(Conversation.updated_at))
            .offset(offset)
            .limit(limit)
            .all()
        )
        return [_conv_to_dict(c, include_messages=False) for c in convs]


def get_conversation(
    conversation_id: str, *, tenant_id: str, user_id: str
) -> dict[str, Any] | None:
    """Get a conversation with all its messages."""
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            return None
        return _conv_to_dict(conv, include_messages=True)


def delete_conversation(conversation_id: str, *, tenant_id: str, user_id: str) -> bool:
    """Delete a conversation and all its messages."""
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            return False
        db.delete(conv)
        db.commit()
        return True


def add_message(
    conversation_id: str,
    role: str,
    content: str,
    *,
    tenant_id: str,
    user_id: str,
    sources: list[dict[str, Any]] | None = None,
    metadata: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """
    Add a message to the user's conversation; also bumps updated_at and auto-titles.

    Ownership is checked before the insert: ConversationNotFoundError when the
    conversation is not this user's, and nothing is written.
    """
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            raise ConversationNotFoundError(conversation_id)
        msg = Message(
            conversation_id=conv.id,
            role=role,
            content=content,
            sources=sources,
            metadata_=metadata or {},
        )
        db.add(msg)
        conv.updated_at = datetime.now(UTC)
        # Auto-title from first user message
        if role == "user" and conv.title == "New Conversation":
            conv.title = content[:100] + ("..." if len(content) > 100 else "")

        db.commit()
        db.refresh(msg)
        return _msg_to_dict(msg)


def get_conversation_summary_state(
    conversation_id: str, *, tenant_id: str, user_id: str
) -> dict[str, Any]:
    """
    Lightweight fetch: returns summary state + total user/assistant message count.
    Does NOT load all message content — avoids the N+1 problem on large conversations.
    """
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            return {"session_summary": None, "summary_upto_count": 0, "total_message_count": 0}

        total = (
            db.query(func.count(Message.id))
            .filter(
                Message.conversation_id == conv.id,
                Message.role.in_(["user", "assistant"]),
            )
            .scalar()
        ) or 0

        return {
            "session_summary": conv.session_summary,
            "summary_upto_count": conv.summary_upto_count,
            "total_message_count": total,
        }


def get_messages_slice(
    conversation_id: str,
    *,
    tenant_id: str,
    user_id: str,
    offset: int,
    limit: int,
) -> list[dict[str, Any]]:
    """Fetch a slice of user/assistant messages by position (oldest-first)."""
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            return []
        msgs = (
            db.query(Message)
            .filter(
                Message.conversation_id == conv.id,
                Message.role.in_(["user", "assistant"]),
            )
            .order_by(Message.created_at)
            .offset(offset)
            .limit(limit)
            .all()
        )
        return [{"role": m.role, "content": m.content} for m in msgs]


def update_conversation_summary(
    conversation_id: str,
    *,
    tenant_id: str,
    user_id: str,
    summary: str,
    upto_count: int,
) -> None:
    """Persist the updated rolling summary and the message count it covers."""
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if conv:
            conv.session_summary = summary
            conv.summary_upto_count = upto_count
            db.commit()


def get_recent_messages(
    conversation_id: str,
    *,
    tenant_id: str,
    user_id: str,
    limit: int,
) -> list[dict[str, Any]]:
    """Fetch the most recent N user/assistant messages (newest-last order)."""
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            return []
        msgs = (
            db.query(Message)
            .filter(
                Message.conversation_id == conv.id,
                Message.role.in_(["user", "assistant"]),
            )
            .order_by(Message.created_at.desc())
            .limit(limit)
            .all()
        )
        return [{"role": m.role, "content": m.content} for m in reversed(msgs)]


def update_conversation_title(
    conversation_id: str, *, tenant_id: str, user_id: str, title: str
) -> dict[str, Any] | None:
    """Update a conversation's title."""
    with get_db() as db:
        conv = _find_owned(db, conversation_id, tenant_id=tenant_id, user_id=user_id)
        if not conv:
            return None
        conv.title = title
        db.commit()
        db.refresh(conv)
        return _conv_to_dict(conv, include_messages=False)


# =============================================================================
# Serialization helpers
# =============================================================================


def _conv_to_dict(conv: Conversation, include_messages: bool = False) -> dict[str, Any]:
    d: dict[str, Any] = {
        "id": str(conv.id),
        "tenant_id": conv.tenant_id,
        "user_id": conv.user_id,
        "title": conv.title,
        "summary_upto_count": conv.summary_upto_count,
        "created_at": conv.created_at.isoformat() if conv.created_at else None,
        "updated_at": conv.updated_at.isoformat() if conv.updated_at else None,
    }
    if include_messages:
        d["messages"] = [_msg_to_dict(m) for m in conv.messages]
    return d


def _msg_to_dict(msg: Message) -> dict[str, Any]:
    return {
        "id": str(msg.id),
        "conversation_id": str(msg.conversation_id),
        "role": msg.role,
        "content": msg.content,
        "sources": msg.sources,
        "metadata": msg.metadata_,
        "created_at": msg.created_at.isoformat() if msg.created_at else None,
    }
