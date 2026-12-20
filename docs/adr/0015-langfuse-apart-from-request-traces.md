# ADR-0015 — Langfuse query traces are kept apart from the request traces

Status: accepted

## Context

rag-service records each query in Langfuse: the question, the answer, who asked. From major
version 3 on, the Langfuse Python SDK is built on OpenTelemetry, which is also what carries the
service's request traces to Tempo ([ADR-0013](0013-traces-to-tempo.md)). By default the SDK
attaches its span processor to the process-wide tracer provider and shares the active context:

- a Langfuse observation, question and answer included, would be handed to every exporter of
  that provider, so to Tempo, where ADR-0013 allows no request or response body;
- an observation started while a request is served would be a child of the request's server
  span: its trace id would be the request's, and the provider's sampler, which follows the
  caller's sampling decision, would decide whether Langfuse records the query;
- the service's HTTP spans would be offered to Langfuse, kept out only by the SDK's default
  filter.

The SDK's version is also bound to the server's: SDK 5 needs Langfuse server 4.59 or later;
SDK 3 and 4 work with server 3.63 or later.

## Decision

1. **Langfuse gets a tracer provider of its own**, created in `src/tracing.py` and never
   registered as the process-wide one. What Langfuse records goes to Langfuse only; what the
   service's provider records goes to Tempo only.
2. **A query's trace is one root observation with an explicit trace id**, derived from the
   request id (`create_trace_id(seed=request_id)`): Langfuse accepts only 32 hex characters,
   and an explicit id makes the observation a root whatever span is active. Every query is
   recorded, sampled for Tempo or not.
3. **The observation is not made the current span**, so the calls the request makes stay
   children of the request's server span. **Nor is the request's span current while the
   trace's attributes are set**: the SDK's `propagate_attributes` also writes user, session,
   tags and trace name onto whatever span is current, which would be the server span. The
   attributes are set in an empty context, so baggage of the request (which the SDK would
   copy onto the observation) does not reach Langfuse either.
4. **`RAGService.stream` owns the observation's lifetime** and ends it whichever way the
   stream ends; an error event sets level `ERROR` and the error code as the status message.
5. **The query event stores the trace's id** (`trace_id`), not the request id; the two were
   equal before. The link in the feedback review is built from the stored value.
6. **The SDK's major follows the server's**: the server is raised first, then the SDK (4 with
   server 3, 5 with server 4). `tracing.py` uses only what both majors have, so the step from
   4 to 5 changed no code.

## Consequences

- The same query has two ids in two stores: the request trace in Tempo and the query trace in
  Langfuse. They are joined by the request id (`query_id` of the query event), not by a
  shared trace id.
- Events stored before this change link to traces by request id; those links still resolve
  for traces Langfuse already holds.
- Nothing inside the query (retrieval, rerank, generation) is an observation of its own yet;
  the trace is the question and its outcome.
- A trace that cannot be started, or a Langfuse that is down, costs the trace and nothing else
  while queries are served. At shutdown an unreachable Langfuse delays the process by the
  SDK's flush time-out.
- Every query is recorded. `LANGFUSE_SAMPLE_RATE` has no effect: the SDK applies it only to a
  provider it creates itself.
