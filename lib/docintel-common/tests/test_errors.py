"""The problem document every Python service answers an error with (docs/contracts/errors.md)."""

import pytest
from fastapi import FastAPI, HTTPException
from fastapi.testclient import TestClient
from pydantic import BaseModel

from docintel_common.errors import ApiError, install_error_handlers, problem, problem_type


class _Body(BaseModel):
    name: str


@pytest.fixture
def client() -> TestClient:
    app = FastAPI()
    install_error_handlers(app)

    @app.get("/missing")
    async def missing():
        raise HTTPException(status_code=404, detail="No such thing.")

    @app.get("/specific")
    async def specific():
        raise ApiError(403, "TENANT_SCOPE_VIOLATION", "Outside the caller's tenant.")

    @app.get("/limited")
    async def limited():
        raise HTTPException(status_code=429, detail="Slow down.", headers={"Retry-After": "7"})

    @app.get("/broken")
    async def broken():
        raise RuntimeError("password=hunter2 at db-internal:5432")

    @app.post("/body")
    async def body(_: _Body):
        return {}

    return TestClient(app, raise_server_exceptions=False)


def test_an_error_is_a_problem_document_with_exactly_the_contract_members(client):
    response = client.get("/missing", headers={"X-Request-Id": "req-1"})

    assert response.status_code == 404
    assert response.headers["content-type"] == "application/problem+json"
    assert response.json() == {
        "type": "urn:docintel:problem:not-found",
        "title": "Not Found",
        "status": 404,
        "detail": "No such thing.",
        "code": "NOT_FOUND",
        "request_id": "req-1",
    }


def test_a_specific_refusal_carries_its_own_code_and_type(client):
    body = client.get("/specific").json()

    assert body["code"] == "TENANT_SCOPE_VIOLATION"
    assert body["type"] == "urn:docintel:problem:tenant-scope-violation"
    assert body["title"] == "Forbidden"
    assert body["status"] == 403


def test_the_headers_of_the_error_are_kept(client):
    response = client.get("/limited")

    assert response.headers["Retry-After"] == "7"
    assert response.json()["code"] == "TOO_MANY_REQUESTS"


def test_an_invalid_body_is_refused_without_repeating_what_was_sent(client):
    response = client.post("/body", json={"nam": "secret-value"})

    assert response.status_code == 422
    assert response.headers["content-type"] == "application/problem+json"
    assert response.json()["code"] == "VALIDATION_ERROR"
    assert "secret-value" not in response.text


def test_an_unhandled_exception_answers_500_and_never_its_text(client):
    response = client.get("/broken")

    assert response.status_code == 500
    assert response.headers["content-type"] == "application/problem+json"
    assert response.json()["code"] == "INTERNAL_ERROR"
    assert response.json()["detail"] == "Internal server error."
    assert "hunter2" not in response.text


def test_a_request_without_an_id_still_gets_one(client):
    assert client.get("/missing").json()["request_id"] not in ("", "-")


def test_a_status_without_a_generic_code_is_named_by_its_number():
    body = problem("Short and stout.", 418, "r")

    assert body["code"] == "HTTP_418"
    assert body["type"] == "urn:docintel:problem:http-418"
    assert body["status"] == 418


def test_a_status_python_does_not_know_still_has_a_title():
    assert problem("x", 599, "r")["title"] == "HTTP 599"


def test_the_type_is_the_code_as_a_urn():
    assert problem_type("INGEST_RUN_SUPERSEDED") == "urn:docintel:problem:ingest-run-superseded"
