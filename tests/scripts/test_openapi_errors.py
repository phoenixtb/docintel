"""The API description names the error body the services answer with (docs/contracts/errors.md)."""

import importlib.util
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
COPIES = [ROOT / "docs/api/openapi.json", ROOT / "services/api-gateway/src/main/resources/static/openapi.json"]
PROBLEM = {"application/problem+json": {"schema": {"$ref": "#/components/schemas/Error"}}}
METHODS = ("get", "post", "put", "patch", "delete", "options", "head")


def _generator():
    spec = importlib.util.spec_from_file_location("generate_openapi", ROOT / "scripts/generate-openapi.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _operations(document):
    for item in document["paths"].values():
        for method, operation in item.items():
            if method in METHODS:
                yield operation


def test_the_gateway_serves_the_same_description_as_the_documentation():
    assert COPIES[0].read_bytes() == COPIES[1].read_bytes()


def test_the_error_schema_is_the_one_the_generator_writes():
    document = json.loads(COPIES[0].read_text())

    assert document["components"]["schemas"]["Error"] == _generator().ERROR_SCHEMA
    assert set(_generator().ERROR_SCHEMA["properties"]) == {"type", "title", "status", "detail", "code", "request_id"}


def test_every_operation_answers_an_error_with_a_problem_document():
    document = json.loads(COPIES[0].read_text())

    operations = list(_operations(document))
    assert operations
    for operation in operations:
        assert operation["responses"]["default"]["content"] == PROBLEM
        if "422" in operation["responses"]:
            assert operation["responses"]["422"]["content"] == PROBLEM
    assert "HTTPValidationError" not in COPIES[0].read_text()


def test_every_schema_reference_names_a_schema_that_exists():
    text = COPIES[0].read_text()
    schemas = set(json.loads(text)["components"]["schemas"])

    referenced = set(re.findall(r'"#/components/schemas/([^"]+)"', text))

    assert referenced - schemas == set()


def test_the_generator_rewrites_the_422_fastapi_documents():
    paths = {
        "/x": {
            "post": {
                "responses": {
                    "200": {"description": "ok"},
                    "422": {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/HTTPValidationError"}}}},
                }
            }
        }
    }

    _generator().annotate_error_responses(paths)

    responses = paths["/x"]["post"]["responses"]
    assert responses["422"]["content"] == PROBLEM
    assert responses["default"]["content"] == PROBLEM
    assert responses["200"] == {"description": "ok"}
