# Contract — error responses

What a client receives when a request fails, from the gateway or from any service behind it.
The gateway passes a backend's error through unchanged, so one shape covers both.

## The body

An [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem document,
`Content-Type: application/problem+json`:

```json
{
  "type": "urn:docintel:problem:upstream-timeout",
  "title": "Gateway Timeout",
  "status": 504,
  "detail": "The upstream service did not respond in time.",
  "code": "UPSTREAM_TIMEOUT",
  "request_id": "3f0c…"
}
```

| Member | Meaning | Stable |
|---|---|---|
| `type` | the problem's name as a URI: `urn:docintel:problem:` + `code` in lower case with `-` for `_`. It names, it does not resolve | yes |
| `title` | the reason phrase of `status` as the answering runtime spells it ("Unprocessable Entity" or "Unprocessable Content") | no |
| `status` | the HTTP status of the response | yes, per `code` where the catalogue gives one status |
| `detail` | a sentence for a person; never an exception text, a hostname or a value the caller sent unless the catalogue says so | no |
| `code` | upper snake case; **the member clients branch on** | yes |
| `request_id` | equal to the response's `X-Request-Id` header and to `requestId` in the log lines of the request ([log-fields](log-fields.md)) | — |

`instance` is not sent: behind the gateway it would be the backend's internal path
(`NoProblemInstance` takes out the one Spring MVC adds). A client must ignore members it does
not know.

## Codes

A status without a code of its own carries the generic code of its status:

| Status | Generic `code` |
|---|---|
| 400 | `BAD_REQUEST` (Python), `MALFORMED_REQUEST` (Kotlin) |
| 401 | `UNAUTHORIZED` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND` |
| 405 | `METHOD_NOT_ALLOWED` |
| 409 | `CONFLICT` |
| 413 | `PAYLOAD_TOO_LARGE` |
| 422 | `VALIDATION_ERROR` |
| 429 | `TOO_MANY_REQUESTS` |
| 500 | `INTERNAL_ERROR` |
| 502 | (gateway only: `UPSTREAM_CONNECTION_LOST`) |
| 503 | `SERVICE_UNAVAILABLE` |
| other | `HTTP_<status>` (Python services) |

The specific codes are catalogued with the surface that emits them:

| Surface | Catalogue |
|---|---|
| api-gateway | [gateway-errors](gateway-errors.md) |
| document-service | [document-lifecycle](document-lifecycle.md), [document-acl](document-acl.md) |
| admin-service | [admin-authorisation](admin-authorisation.md) |
| rag-service, `POST /query` | [query-errors](query-errors.md) |
| identity refusals of every backend | [internal-auth](internal-auth.md) |

## What is not a problem document

| Response | Body | Why |
|---|---|---|
| an error event inside a stream that already answered `200` (`POST /query/stream`, job progress) | the stream's own event ([query-errors](query-errors.md), `docs/api/sse-contracts.md`) | it is not an HTTP error response |
| document-service and admin-service: an exception thrown inside a servlet filter | Boot's default JSON | filters run outside the exception handlers; the filters' own refusals are problem documents |
| an error of the model server or of Qdrant, read by a service | that server's own shape ([reranker](reranker.md)) | not a DocIntel surface |

## Where it is written

| Runtime | File | Used by |
|---|---|---|
| Python | `lib/docintel-common/docintel_common/errors.py` (`install_error_handlers`, `ApiError`, `problem`) | the four Python services |
| Kotlin, servlet | `services/document-service/.../error/Problems.kt`, `services/admin-service/.../error/Problems.kt` (`problemResponse`, `refused`, `writeProblem`) | handlers, controllers, filters |
| Kotlin, reactive | `services/api-gateway/.../error/Problems.kt` (`writeProblem`) | every gateway filter and handler that ends a request |

## Conformance

| Claim | Test |
|---|---|
| The Python body has exactly the six members, the media type, the request id; an unhandled exception never shows its text | `lib/docintel-common/tests/test_errors.py` |
| The gateway body has exactly the six members and the media type | `ProblemsTest` "writes a problem document with its status, media type, code and request id" |
| What the framework would answer at the gateway (firewall 400, rate-limiter 429, unrouted 404, any unexpected error) is a problem document; a backend's bodiless answer stays bodiless | `EmptyRefusalFilterTest`, `UnexpectedErrorHandlerTest`, `GatewayIntegrationTest` "a path no route serves is a 404 problem", "rejects a non-normalised tenant path before OPA or any backend", "a backend's 404 without a body stays without one" |
| A gateway problem's `request_id` equals `X-Request-Id` | `GatewayTestInfra.assertProblemRequestIdMatchesHeader`, used by `GatewayIntegrationTest`, `BrowserSessionTest`, `UpstreamResilienceTest` |
| document-service and admin-service filters and handlers build the members and the media type | `ProblemsTest` in each service |
| Through Spring MVC a handler's answer has exactly the six members (no `instance`) and the media type | `DocumentControllerTest` (every `andExpectError`: exception handlers, and the controller's own refusal in "POST cleanup preview for a target that is not a tenant id returns 400 TENANT_ID_INVALID"), `TenantLifecycleZitadelTest` "a tenant id that cannot be a bucket name is 400 and nothing is created anywhere" |
| A missing document, data source, cleanup job, tenant or model profile, another tenant's documents without the permission, and a path nothing is served at answer with a code and the six members; admin-service answers 405 and 415 as such | `DocumentControllerTest` "a document that does not exist is 404 DOCUMENT_NOT_FOUND with the contract's members", "a cleanup job that does not exist is 404 CLEANUP_JOB_NOT_FOUND to read and to cancel", "another tenant's documents without the role are refused with a body", "a path nothing is served at is 404, not an internal error"; `AdminControllerTest` "a path nothing is served at is 404, not an internal error", "a method the path does not take is 405 and names the ones it does", "a body of another content type is 415", "updating a tenant that does not exist is 404 TENANT_NOT_FOUND" |
| A document the caller may not read is answered with the same body as one that does not exist | `DocumentAclReadTest` "a document the caller may not read is answered word for word as one that does not exist" |
| The API description's `422` and `default` responses are the problem schema | `tests/scripts/test_openapi_errors.py` |
| rag-service `POST /query` failure | `tests/test_api.py` `test_a_failed_query_answers_with_a_code_and_never_the_exception_text` |
| ingestion-service reads `code` of a 409 from document-service | `tests/test_document_client.py` |
| the web UI reads `code` and `detail` | `tests/documents.spec.ts` "shows the reason the server gives for a refused upload", `tests/auth.spec.ts` |
