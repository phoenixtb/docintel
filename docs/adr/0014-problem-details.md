# ADR-0014 — Errors are RFC 9457 problem documents

Status: accepted

## Context

Every service answered an error with `{"error": {"code", "message", "request_id"}}`, a shape of
the project's own. It worked, with three costs:

- a client or a tool that knows HTTP APIs does not know this shape; RFC 9457
  (`application/problem+json`) is what Spring, FastAPI tooling, API gateways and generated
  clients expect;
- the two Kotlin backends wrote the id as `requestId`, the gateway and the Python services as
  `request_id`: one contract in name, two on the wire;
- the body did not say its own status, so a log line or a saved response lost it.

## Decision

Every error response that a service or the gateway writes a body for is a problem document with the members
`type`, `title`, `status`, `detail` and two extensions, `code` and `request_id`
([contract](../contracts/errors.md)).

- **`code` stays the member clients branch on**, with the values it had. `type` is the same name
  as a URI, derived from the code (`urn:docintel:problem:<code>`), so that there is one catalogue
  and not two that can drift.
- **`type` is a URN, not a URL.** A URL promises a page; the project has no public host to serve
  one from, and a link to a repository path breaks when a file moves. RFC 9457 allows a
  non-resolvable URI.
- **`title` is the status' reason phrase**, what `ProblemDetail` and `http.HTTPStatus` give. A
  title per code would be a third list to maintain for a member the RFC says not to parse.
- **One switch, no period with both shapes.** All readers are in this repository (web UI,
  ingestion-service, admin-service, the harness); a body with both shapes would have needed a
  second change to remove the old one, and nothing outside depends on it.
- **Kotlin uses Spring's `ProblemDetail`**, serialised with Spring's mix-in by a mapper the error
  file owns, so that a servlet filter's answer and a handler's are the same bytes whichever
  `ObjectMapper` is in the context. Spring MVC adds `instance` (the request path) to a problem a
  handler returns; behind the gateway that is an internal path, so it is taken out again.

## Not done here

- The gateway responses written by the framework before the gateway's code runs (firewall 400,
  rate-limiter 429, unrouted 404, unexpected 500) keep their bodies; an open decision in the
  mental model.
- Error events inside a stream keep their shape: they are not HTTP error responses.
- Seventeen controller branches in the two Kotlin backends answer `404` or `403` with no body;
  they stay so here and are listed in the contract.
- The three `Problems.kt` files are copies, as the three `ErrorEnvelope.kt` were. A shared
  Kotlin error module is the next step, with the per-code catalogue as data.

## Consequences

- A breaking change for any client that read `error.code`: it reads `code`. `message` is
  `detail`. None is known outside this repository.
- `request_id` is spelled one way everywhere.
- The generated API description (`docs/api/openapi.json` and the copy the gateway serves) names
  the new schema and media type.
