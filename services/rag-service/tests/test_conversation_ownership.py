"""
A conversation belongs to one user of one tenant, against a real Postgres with the
conversations schema and its row-level security, through the real identity
dependencies (no dependency_overrides) and gateway-signed headers.

Another user of the same tenant gets exactly what a missing conversation gets: 404 on
the conversation routes, nothing in the list, no history and no message written by a
query that names it.
"""

import asyncio
import contextvars
from collections.abc import Generator, Iterator
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from docintel_common.internal_auth import compute_internal_token, compute_service_token
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, text
from sqlalchemy.engine import Engine
from sqlalchemy.orm import sessionmaker
from test_rag_service_stream import _collect, _make_service, _make_stream_kwargs, _patch_llm

from src import db
from src.api.main import app
from src.components.model_resolver import TenantResolved
from src.config import Settings
from src.context import _role_ctx, _tenant_ctx
from src.pipelines.query import RAGService

# Same tag as the postgres service in docker-compose.yml.
POSTGRES_IMAGE = "postgres:18.1-trixie"
SECRET = "rag-ownership-test-secret"
TENANT = "acme"
ALICE = "312000000000000001"
BOB = "312000000000000002"

# The conversations part of config/postgres/init.sql (tables, RLS for the rag-service
# role, grants), without the foreign key to admin.tenants. Tests may not read files
# outside their module, so this is a copy; keep it in step with init.sql.
SCHEMA = """
CREATE ROLE docintel_rag LOGIN PASSWORD 'rag';
CREATE SCHEMA conversations;

CREATE TABLE conversations.conversations (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           VARCHAR(64) NOT NULL,
    user_id             VARCHAR(64),
    title               VARCHAR(500) NOT NULL DEFAULT 'New Conversation',
    session_summary     TEXT,
    summary_upto_count  INTEGER NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE conversations.messages (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    conversation_id UUID NOT NULL REFERENCES conversations.conversations(id) ON DELETE CASCADE,
    role            VARCHAR(20) NOT NULL
                    CHECK (role IN ('user', 'assistant', 'system', 'context_summary')),
    content         TEXT NOT NULL,
    sources         JSONB,
    metadata        JSONB DEFAULT '{}',
    created_at      TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE conversations.conversations ENABLE ROW LEVEL SECURITY;
ALTER TABLE conversations.conversations FORCE ROW LEVEL SECURITY;
ALTER TABLE conversations.messages      ENABLE ROW LEVEL SECURITY;
ALTER TABLE conversations.messages      FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_conversations_rag ON conversations.conversations
    AS PERMISSIVE FOR ALL TO docintel_rag
    USING (
        current_setting('app.user_role', true) = 'platform_admin'
        OR tenant_id = current_setting('app.current_tenant', true)
    );

CREATE POLICY tenant_isolation_messages_rag ON conversations.messages
    AS PERMISSIVE FOR ALL TO docintel_rag
    USING (
        current_setting('app.user_role', true) = 'platform_admin'
        OR EXISTS (
            SELECT 1 FROM conversations.conversations c
            WHERE c.id = messages.conversation_id
              AND c.tenant_id = current_setting('app.current_tenant', true)
        )
    );

GRANT USAGE ON SCHEMA conversations TO docintel_rag;
GRANT ALL ON ALL TABLES IN SCHEMA conversations TO docintel_rag;
ALTER ROLE docintel_rag SET search_path = conversations, public;
"""


@pytest.fixture(scope="module")
def admin_engine() -> Iterator[Engine]:
    """A real Postgres (Testcontainers) with the conversations schema; superuser engine."""
    from testcontainers.community.postgres import PostgresContainer

    with PostgresContainer(POSTGRES_IMAGE, driver="psycopg2") as postgres:
        engine = create_engine(postgres.get_connection_url())
        with engine.begin() as conn:
            conn.execute(text(SCHEMA))
        yield engine
        engine.dispose()


@pytest.fixture
def rag_sessions(
    admin_engine: Engine, monkeypatch: pytest.MonkeyPatch
) -> Iterator[None]:
    """
    Point src.db at the container as the rag-service role, which RLS applies to, with
    the service's own RLS listener; empty the tables afterwards.
    """
    url = admin_engine.url.set(username="docintel_rag", password="rag")
    engine = create_engine(url)
    event.listen(engine, "begin", db._set_rls_on_begin)
    monkeypatch.setattr(db, "SessionLocal", sessionmaker(bind=engine, autoflush=False))
    yield
    engine.dispose()
    with admin_engine.begin() as conn:
        conn.execute(text("DELETE FROM conversations.conversations"))


@pytest.fixture
def client(rag_sessions: None) -> Generator[TestClient, None, None]:
    settings = Settings(internal_gateway_secret=SECRET)
    app.state.settings = settings
    app.state.llm_semaphore = asyncio.Semaphore(settings.llm_concurrency_limit)
    app.state.tracer = MagicMock()
    app.state.http = MagicMock()
    app.state.analytics_bus = MagicMock()
    app.state.summarizer = MagicMock()
    app.state.model_profile_resolver = MagicMock()
    resolver = MagicMock()
    resolver.resolve = AsyncMock(return_value=TenantResolved(model="m", thinking_mode=False))
    app.state.model_resolver = resolver
    app.dependency_overrides.clear()
    yield TestClient(app, raise_server_exceptions=False)


def as_user(user: str, tenant: str = TENANT) -> dict[str, str]:
    """Headers as the gateway forwards them for this user."""
    request_id = f"req-{user[-4:]}"
    return {
        "X-Request-Id": request_id,
        "X-Tenant-Id": tenant,
        "X-User-Id": user,
        "X-Internal-Service-Token": compute_internal_token(request_id, tenant, user, SECRET),
    }


def as_service(tenant: str = TENANT) -> dict[str, str]:
    """Headers as another service sends them: signed over the tenant alone."""
    return {
        "X-Tenant-Id": tenant,
        "X-Internal-Service-Token": compute_service_token(tenant, SECRET),
    }


def alice_conversation(client: TestClient, *turns: str) -> str:
    response = client.post("/conversations", json={"title": "Alice's"}, headers=as_user(ALICE))
    assert response.status_code == 200
    conversation_id: str = response.json()["id"]
    for turn in turns:
        db_add_as(ALICE, conversation_id, "user", turn)
    return conversation_id


def db_add_as(user: str, conversation_id: str, role: str, content: str) -> dict[str, Any]:
    """add_message with the tenant bound as require_tenant binds it."""

    def _add() -> dict[str, Any]:
        _tenant_ctx.set(TENANT)
        _role_ctx.set("tenant_user")
        return db.add_message(conversation_id, role, content, tenant_id=TENANT, user_id=user)

    return contextvars.Context().run(_add)


def message_count(admin_engine: Engine, conversation_id: str) -> int:
    with admin_engine.connect() as conn:
        return int(
            conn.execute(
                text("SELECT count(*) FROM conversations.messages WHERE conversation_id = :c"),
                {"c": conversation_id},
            ).scalar_one()
        )


@pytest.mark.integration
class TestConversationRoutes:
    def test_creates_the_conversation_for_the_signed_user_ignoring_the_body_owner(
        self, client: TestClient
    ) -> None:
        response = client.post(
            "/conversations",
            json={"title": "t", "user_id": BOB, "tenant_id": "victim"},
            headers=as_user(ALICE),
        )

        assert response.status_code == 200
        assert response.json()["user_id"] == ALICE
        assert response.json()["tenant_id"] == TENANT

    def test_the_owner_reads_renames_and_deletes_their_conversation(
        self, client: TestClient
    ) -> None:
        conversation_id = alice_conversation(client, "What is the leave policy?")

        got = client.get(f"/conversations/{conversation_id}", headers=as_user(ALICE))
        assert got.status_code == 200
        assert [m["content"] for m in got.json()["messages"]] == ["What is the leave policy?"]
        renamed = client.patch(
            f"/conversations/{conversation_id}", json={"title": "Leave"}, headers=as_user(ALICE)
        )
        assert renamed.json()["title"] == "Leave"
        deleted = client.delete(f"/conversations/{conversation_id}", headers=as_user(ALICE))
        assert deleted.status_code == 200

    def test_another_user_of_the_tenant_gets_404_on_get_patch_and_delete(
        self, client: TestClient
    ) -> None:
        conversation_id = alice_conversation(client, "secret question")

        assert client.get(f"/conversations/{conversation_id}", headers=as_user(BOB)).status_code == 404
        patched = client.patch(
            f"/conversations/{conversation_id}", json={"title": "pwned"}, headers=as_user(BOB)
        )
        assert patched.status_code == 404
        assert client.delete(f"/conversations/{conversation_id}", headers=as_user(BOB)).status_code == 404

        still_there = client.get(f"/conversations/{conversation_id}", headers=as_user(ALICE))
        assert still_there.status_code == 200
        assert still_there.json()["title"] == "Alice's"

    def test_another_user_does_not_see_the_conversation_in_the_list(
        self, client: TestClient
    ) -> None:
        conversation_id = alice_conversation(client)

        bobs = client.get("/conversations", headers=as_user(BOB)).json()
        alices = client.get("/conversations", headers=as_user(ALICE)).json()

        assert bobs == []
        assert [c["id"] for c in alices] == [conversation_id]

    def test_a_conversation_without_an_owner_is_reachable_by_no_user(
        self, client: TestClient, admin_engine: Engine
    ) -> None:
        with admin_engine.begin() as conn:
            legacy_id = conn.execute(
                text(
                    "INSERT INTO conversations.conversations (tenant_id, title) "
                    "VALUES (:t, 'legacy') RETURNING id"
                ),
                {"t": TENANT},
            ).scalar_one()

        assert client.get(f"/conversations/{legacy_id}", headers=as_user(ALICE)).status_code == 404
        assert client.get("/conversations", headers=as_user(ALICE)).json() == []

    @pytest.mark.parametrize(
        ("method", "path"),
        [
            ("GET", "/conversations"),
            ("POST", "/conversations"),
            ("GET", "/conversations/00000000-0000-0000-0000-000000000001"),
            ("PATCH", "/conversations/00000000-0000-0000-0000-000000000001"),
            ("DELETE", "/conversations/00000000-0000-0000-0000-000000000001"),
        ],
    )
    def test_an_identity_without_a_user_is_refused(
        self, client: TestClient, method: str, path: str
    ) -> None:
        # A service token signs no user; an X-User-Id it sends is not trusted.
        headers = as_service() | {"X-User-Id": ALICE}
        response = client.request(method, path, json={"title": "t"}, headers=headers)

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "USER_IDENTITY_MISSING"

    def test_the_tenant_wide_service_delete_removes_every_users_conversations(
        self, client: TestClient, admin_engine: Engine
    ) -> None:
        alice_conversation(client, "a")
        client.post("/conversations", json={}, headers=as_user(BOB))

        response = client.delete("/internal/conversations/tenant", headers=as_service())

        assert response.status_code == 200
        assert response.json() == {"deleted": 2, "tenant_id": TENANT}


@pytest.mark.integration
class TestQueryNamingAnotherUsersConversation:
    def test_the_query_route_loads_no_history_for_another_user(
        self, client: TestClient
    ) -> None:
        conversation_id = alice_conversation(client, "Alice asked this")
        service = RAGService.__new__(RAGService)
        service._settings = app.state.settings
        service.query = AsyncMock(  # type: ignore[method-assign]
            return_value={
                "answer": "a",
                "sources": [],
                "cache_hit": False,
                "latency_ms": 1,
            }
        )
        app.state.rag_service = service
        body = {"question": "What did Alice ask?", "conversation_id": conversation_id}

        as_bob = client.post("/query", json=body, headers=as_user(BOB))
        bobs_history = service.query.call_args.kwargs["history"]
        as_alice = client.post("/query", json=body, headers=as_user(ALICE))
        alices_history = service.query.call_args.kwargs["history"]

        assert (as_bob.status_code, as_alice.status_code) == (200, 200)
        assert bobs_history == []
        assert alices_history == [{"role": "user", "content": "Alice asked this"}]

    def test_naming_a_conversation_without_a_user_is_refused(self, client: TestClient) -> None:
        body = {"question": "q", "conversation_id": "00000000-0000-0000-0000-000000000001"}

        response = client.post("/query", json=body, headers=as_service())

        assert response.status_code == 403
        assert response.json()["error"]["code"] == "USER_IDENTITY_MISSING"

    @pytest.mark.asyncio
    async def test_a_streamed_answer_is_not_written_into_another_users_conversation(
        self, rag_sessions: None, admin_engine: Engine
    ) -> None:
        conversation_id = await asyncio.to_thread(_alice_conversation_in_db)
        svc = _make_service()
        _tenant_ctx.set(TENANT)

        with _patch_llm(svc, ["An", " answer."]):
            await _collect(
                svc.stream(
                    **_make_stream_kwargs(
                        svc,
                        tenant_id=TENANT,
                        user_id=BOB,
                        conversation_id=conversation_id,
                    )
                )
            )
        await _drain_background_tasks()

        assert message_count(admin_engine, conversation_id) == 0

    @pytest.mark.asyncio
    async def test_a_streamed_answer_is_written_into_the_owners_conversation(
        self, rag_sessions: None, admin_engine: Engine
    ) -> None:
        conversation_id = await asyncio.to_thread(_alice_conversation_in_db)
        svc = _make_service()
        _tenant_ctx.set(TENANT)

        with _patch_llm(svc, ["An", " answer."]):
            await _collect(
                svc.stream(
                    **_make_stream_kwargs(
                        svc,
                        tenant_id=TENANT,
                        user_id=ALICE,
                        conversation_id=conversation_id,
                    )
                )
            )
        await _drain_background_tasks()

        assert message_count(admin_engine, conversation_id) == 2


@pytest.mark.integration
class TestRepositoryEnforcesOwnership:
    def test_add_message_refuses_another_users_conversation_and_writes_nothing(
        self, rag_sessions: None, admin_engine: Engine
    ) -> None:
        conversation_id = _alice_conversation_in_db()

        with pytest.raises(db.ConversationNotFoundError):
            db_add_as(BOB, conversation_id, "user", "injected")

        assert message_count(admin_engine, conversation_id) == 0

    def test_without_a_verified_tenant_the_database_shows_no_row(
        self, rag_sessions: None
    ) -> None:
        conversation_id = _alice_conversation_in_db()

        # A fresh context: the RLS variables keep their defaults (no tenant).
        unbound = contextvars.Context().run(
            db.get_conversation, conversation_id, tenant_id=TENANT, user_id=ALICE
        )

        assert unbound is None


def _alice_conversation_in_db() -> str:
    def _create() -> str:
        _tenant_ctx.set(TENANT)
        conv = db.create_conversation(tenant_id=TENANT, user_id=ALICE, title="Alice's")
        return str(conv["id"])

    return contextvars.Context().run(_create)


async def _drain_background_tasks() -> None:
    """Await the fire-and-forget persistence tasks stream() spawned."""
    current = asyncio.current_task()
    pending = [t for t in asyncio.all_tasks() if t is not current]
    await asyncio.gather(*pending, return_exceptions=True)
