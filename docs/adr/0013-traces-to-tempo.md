# ADR-0013 — Traces go to Tempo over OTLP, straight from each service

- Status: accepted; in code for all seven services, over HTTP and across the event streams.
- Date: 2026-12-20

## Context

A request crosses the gateway and one or two backends. Until now the only thing that tied its
log lines together was `requestId`; where the time went between services, and which call of a
chain failed, had to be read out of three logs. Langfuse records the steps of a query inside
rag-service, not the hops around it. The compose stack already has Prometheus for metrics and
Grafana to look at them.

The project default is OpenTelemetry over OTLP with `grafana/otel-lgtm` locally. That image
bundles its own Prometheus and Grafana beside Loki and Tempo; the stack would then run two of
each, or move its dashboards, alert rules and scrape configuration into the bundle.

## Decision

1. **The wire format is OTLP over HTTP, the context header W3C `traceparent`.** Nothing in a
   service names the store; another OTLP backend is a change of one URL.
2. **The store is Grafana Tempo, one container, shown in the Grafana that is already there.**
   Not `otel-lgtm`: the stack keeps one Prometheus and one Grafana. Tempo keeps blocks on a
   local volume for 72 hours; it is not published to the host and not exposed through the
   gateway.
3. **No collector.** Each service sends to Tempo itself. A collector earns its place when there
   is a second destination, tail sampling, or something to strip centrally; none exists.
4. **Kotlin services use Micrometer Tracing with the OpenTelemetry bridge**, as Spring Boot
   wires it, not the OpenTelemetry Java agent: the observations that feed the request timers
   become the spans, and no agent is added to the images.
   **Python services use the OpenTelemetry SDK with the FastAPI and httpx (and httpx2) instrumentation**,
   set up in one place (`docintel_common.telemetry`), not the auto-instrumentation launcher:
   what is instrumented is in the code and the same in tests.
5. **Tracing is off unless switched on** (`TRACING_ENABLED`), so tests and a service run by hand
   export nothing and send no trace header. Spring Boot keeps a tracer either way, so log lines
   then carry ids that are local to the service. Compose switches it on and samples every request; the default when only the
   switch is set is one request in ten (`TRACING_SAMPLING_PROBABILITY`).
6. **A span holds a path, never a query string**, and nothing of a request or response body.
   An exception is sent as its type: its message and stack trace stay in the log, because the
   message of a binding or parsing failure quotes what the caller sent. Every exporter is
   wrapped to enforce this (`ScrubbedSpanExporter`). Spans of actuator requests, scheduled
   tasks and security filters are not produced or not sent.
   The Python services apply the same rule in `docintel_common.telemetry.scrubbed`.
7. **A trace starts at the gateway.** Trace and baggage headers of a caller are dropped at the
   edge: honoured, they would let anyone pick the trace id a request is stored under and set
   the sampled flag, which overrides the sampling rate.

## Consequences

- A request through the gateway is one trace with the gateway's server and client spans, the
  backend's server span and the backend's own HTTP calls: to other services and, from the
  Python services, to the vector store, the policy engine and the model runtime. Its log lines carry
  `traceId` and `spanId`.
- A trace crosses the event streams in the envelope's `traceparent` (ADR-0007): an event
  queued while a request is served or an entry is handled names that span as its parent, and
  the consumer's handling is a span under it. An upload is one trace from the gateway through
  the outbox, ingestion and the result's consumer. The span covers the handling, not the wait
  in the stream; the gap before it is the queueing time.
- A retried entry is handled again under the same parent: one span per delivery. A handling
  that fails is a span without an error status: the consumers catch the failure to decide
  between retry and dead letter.
- A chain that starts outside any span (a scheduled sweep that queues a document again, each
  file of a data-loader load) carries a made-up `traceparent` marked sampled, so it is stored
  whatever the sampling probability. The probability governs traces that start with a request.
- Each file of a data-loader load is a trace of its own, not a child of the load request: one
  request publishes up to a million files.
- In a Python service a call made outside any request starts no trace (model downloads at
  start-up, a client library's background flush); it goes out marked not sampled, so the
  callee stores nothing either. A Kotlin service's scheduled job does start a trace with its
  first outbound call, and an event it queues starts a trace that begins at the consumer.
- The default thread pool of rag-service and ingestion-service, and ingestion's processing
  pool, carry the trace context into their worker threads, and only that context, when tracing
  is on.
- A Python span holds no user agent: the gateway forwards the browser's.
- A Python service stopped while Tempo is down tries to send what it still holds, for up to
  5 s a batch; with more than one batch queued Docker's 10 s grace ends first and the
  container is killed. Nothing but those spans is lost.
- Each service holds up to 2048 finished spans in memory until they are sent. With Tempo down
  the spans of that time are dropped, the exporter logs its failures, and requests are
  unaffected; services do not wait for Tempo at start-up.
- Tempo has no authentication and sits on the `backend` network, as Prometheus does: any
  backend container can read every trace or write spans.
- A proxy in front of the gateway that starts traces itself would need decision 7 revisited.
- Sampling every request is a development setting. A deployment with real traffic sets the
  probability, and decides who may read Tempo: span attributes include tenant ids and document
  ids in paths.
- Three more moving parts per Kotlin service's dependency set (Micrometer Tracing, the bridge,
  the OTLP exporter) and one more container (512 MB limit).
- Metrics stay on Prometheus scraping; logs stay in Docker's buffers. Moving either to OTLP is a
  separate decision.
