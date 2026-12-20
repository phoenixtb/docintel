# Contract — reranker (rag-service → LMForge `POST /v1/rerank`)

What rag-service relies on from LMForge, and what it does when that fails. Client:
`services/rag-service/src/components/reranker.py`; gate: `src/pipelines/query.py` step 8.

## Request

```json
{ "model": "qwen3-reranker:0.6b:8bit", "query": "...", "documents": ["...", "..."], "top_n": 10 }
```

`RERANKER_URL` (default `http://host.docker.internal:11430/v1`) and `RERANKER_MODEL` select the
server and model.

## Response (200)

| Field | Meaning | Relied on |
|---|---|---|
| `score_type` | must be `"probability"` | anything else (or absent) is treated as **degraded**. Older LMForge squeezed probabilities into [0.5, 0.73] without declaring it, and misreading that scale is what made every threshold wrong |
| `results[].index` | position in the request's `documents` | yes |
| `results[].relevance_score` | relevance probability in [0, 1] | yes: compared with `rag_min_relevance_score` |
| `meta.truncated_documents` | indexes of documents cut to fit the model | logged only |

## Errors

| Status / `error.code` (the model server's own error shape, not a DocIntel problem document) | Cause | rag-service |
|---|---|---|
| 400 `query_too_long` | the query alone fills the model window | degraded, reason `query_too_long` |
| 400 `input_too_long` | an input exceeds what the model can hold | degraded, reason `input_too_long` |
| 422 `reranker_unusable` | the installed reranker file is broken | degraded, reason `reranker_unusable` |
| other non-200 | anything else | degraded, reason `http_<status>` |
| transport error / timeout | LMForge down or slow | degraded, reason `unavailable` |
| 200 with a body outside this contract | e.g. an `index` the request did not send | degraded, reason `invalid_response` |
| (no call made) | the circuit breaker is open | degraded, reason `circuit_open` |

## Bounds on a failing LMForge

A rerank that cannot succeed must cost a query little and LMForge nothing. Settings are in
`src/config.py`; `RERANKER_TIMEOUT_S` is also a compose variable.

| Bound | Setting (default) | Rule |
|---|---|---|
| deadline of one rerank | `RERANKER_TIMEOUT_S` (15) | covers every attempt and the wait between them; each attempt gets what is left. It must stay above a healthy call on the slowest host: 30 chunks of 1,600 characters took 2.4 s on the reference Mac, and up to 2 × `rag_retriever_top_k` (100, with query expansion) are sent |
| connect timeout | `RERANKER_CONNECT_TIMEOUT_S` (2) | within the deadline |
| retry | `RERANKER_MAX_RETRIES` (1) | only when the connection was not established, or LMForge answered 429 or 5xx, and only while the deadline allows; after a random wait of up to 0.2 s × 2ⁿ. Not retried: a read or write timeout, a connection lost after the request was sent (LMForge may have done the work), any 4xx |
| circuit breaker | `RERANKER_BREAKER_FAILURES` (5), `RERANKER_BREAKER_OPEN_S` (30) | that many consecutive failed calls open it; while open no call is made; then one probe at a time, whose success closes it and whose failure opens it for another period |

What counts as a failed call for the breaker: every degraded reason except those about one
request to a server that answered (`query_too_long`, `input_too_long`, `http_400`, `http_413`,
`http_422`). So a broken reranker file, an old LMForge without probability scores or a wrong URL
(`http_404`) also open it; the cause is then logged once per open period, by the probe, and the
queries in between log `circuit_open`.

Limits: the breaker is per rag-service process and counts finished calls, so queries that arrive
while the first failing calls are still waiting each wait up to the deadline. Transitions are
logged at WARNING (`Circuit breaker reranker opened …`).

## Conformance

`services/rag-service/tests/test_reranker.py` (one test per row of the tables above) and
`test_rag_service_stream.py` `test_warm_up_gives_the_embedder_and_reranker_their_timeouts_and_retry_limits`.

## Calibration

`rag_min_relevance_score` is calibrated on this probability scale with
`tests/integration/calibrate_threshold.py`: a `--retrieval-only` harness run with
`RAG_MIN_RELEVANCE_SCORE=0` on the harness's seeded corpus.

The two engines produce different probability scales for the same model (llama.cpp GGUF Q8 vs
oMLX mxfp8), so calibrate on both. Recalibrate whenever the reranker model, its quantisation or
the LMForge engine changes.
