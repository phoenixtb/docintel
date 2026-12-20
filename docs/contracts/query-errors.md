# Contract — rag-service query errors

What a client of `POST /api/v1/query` and `POST /api/v1/query/stream` receives when rag-service
cannot answer. The gateway passes both through unchanged; errors the gateway emits itself are in
[gateway-errors](gateway-errors.md). Refusals before the pipeline runs (422 `VALIDATION_ERROR`,
the 403 identity codes of [internal-auth](internal-auth.md)) are problem documents too and are
not listed here.

The rule: **the client gets a code and a fixed sentence; the cause (exception text, hostnames,
collection names) is written to the rag-service log under the request id and nowhere else.**

## `POST /query` — 500

```json
{"type": "urn:docintel:problem:retrieval-failed", "title": "Internal Server Error", "status": 500, "detail": "The document search failed. Please try again.", "code": "RETRIEVAL_FAILED", "request_id": "5b1e…"}
```

The body is the problem document of [errors](errors.md), written by `docintel_common/errors.py`. `request_id`
equals the response's `X-Request-Id` header and the `requestId` field of the log lines of that
request ([log-fields](log-fields.md)). A failed `/query` publishes no analytics event.

## `POST /query/stream` — error event

The response is `200 text/event-stream` once it has started, so a failure is an event that ends
the stream, not an error response and not a problem document:

```
data: {"error": "The document search failed. Please try again.", "code": "RETRIEVAL_FAILED"}
```

| Field | Meaning |
|---|---|
| `error` | the fixed sentence for the code, for display; may change |
| `code` | stable; clients branch on it |

The id to quote is the response's `X-Request-Id` header; the log line of the failure also names
the `query_id` of the stream's first event (`{"metadata": {"query_id": …}}`). No `sources` event
and no `done` follow an error event.

## Codes

Defined in `services/rag-service/src/events.py` (`ErrorCode`, `ERROR_MESSAGES`).

| `code` | Stage that failed |
|---|---|
| `EMBEDDING_FAILED` | embedding the question (dense or sparse) |
| `RETRIEVAL_FAILED` | the vector search |
| `ACCESS_CHECK_FAILED` | OPA gave no decision on the retrieved chunks (unreachable, error, or an answer that is not one); it fails closed, no chunk is used ([document-acl.md](document-acl.md#where-it-is-enforced)) |
| `PROMPT_BUILD_FAILED` | assembling the prompt |
| `GENERATION_FAILED` | the language model failed before producing any text |
| `INTERNAL_ERROR` | anything else |

A reranker failure is not an error: the answer is produced from the retrieval order and the
stream's metadata carries `reranker_degraded: true` ([reranker](reranker.md)).

## Conformance

`services/rag-service/tests/test_rag_service_stream.py`
`test_a_failed_stage_ends_the_stream_with_its_code_and_no_exception_text` (one case per stage),
`test_query_raises_the_pipeline_error_code_not_the_cause`; `tests/test_events.py`
`TestErrorEventSerialisation`; `tests/test_api.py`
`test_a_failed_query_answers_with_a_code_and_never_the_exception_text`,
`test_a_failed_pipeline_stage_answers_with_that_stage_code`,
`test_an_unexpected_failure_mid_stream_sends_a_code_and_no_exception_text`,
`test_a_failure_after_events_were_sent_ends_the_stream_with_a_code`.
