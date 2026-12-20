# Contract — log lines of the services

What the seven services (api-gateway, document-service, admin-service, rag-service,
ingestion-service, data-loader, analytics-service) write to their console in compose, and which
fields a query, a dashboard or an alert may rely on.

## Format

One JSON object per line, [Elastic Common Schema](https://www.elastic.co/guide/en/ecs/8.11/index.html)
8.11 field names. The switch is an environment variable set per service in `docker-compose.yml`;
without it (`bootRun`, `uvicorn` from a shell, tests) the same ids are printed as text.

| Services | Switch | Written by | Text pattern |
|---|---|---|---|
| Kotlin | `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` | Spring Boot's structured logging | `timestamp [requestId] [traceId] [tenantId] [userId] LEVEL logger - message` |
| Python | `LOG_FORMAT=ecs` | `EcsJsonFormatter` in `docintel_common/tracing.py` | `timestamp [request_id] [tenant_id] [user_id] LEVEL logger - message` |

```json
{"@timestamp":"2026-12-19T20:38:22.406Z","log":{"level":"INFO","logger":"com.docintel.gateway.access"},
 "process":{"pid":1,"thread":{"name":"reactor-http-epoll-3"}},
 "service":{"name":"api-gateway","version":"0.1.0","node":{}},
 "message":"GET /api/v1/documents -> 200 in 41 ms",
 "requestId":"b1e5318c-f3a0-424e-af6e-126ab2c5f711","tenantId":"acme","userId":"404111727865848073",
 "http":{"request":{"method":"GET"},"response":{"status_code":200}},"url":{"path":"/api/v1/documents"},
 "event":{"duration":41203917},"ecs":{"version":"8.11"}}
```

## Fields

| Field | On | Meaning |
|---|---|---|
| `@timestamp` | every line | UTC, ISO-8601 |
| `log.level`, `log.logger` | every line | level name; logger name |
| `service.name` | every line | the service's compose name |
| `service.version`, `service.node` | Kotlin lines | not written by the Python services |
| `process.pid`, `process.thread.name` | every line | |
| `message` | every line | for humans; may change. Queries filter on fields, not on its text |
| `error.type`, `error.message`, `error.stack_trace` | lines logged with an exception | |
| `requestId` | lines written while a request is handled | the gateway's `X-Request-Id` ([gateway-errors](gateway-errors.md)); the same value in the gateway, the backend it forwarded to and the problem document of an error ([errors](errors.md)) |
| `tenantId` | from the point the caller's tenant is verified | the tenant id ([tenant-id](tenant-id.md)). Before that point: `-` in a Kotlin backend, absent in a Python service |
| `userId` | as `tenantId` | the IdP's subject, an opaque id; absent or `-` for a service caller |
| `traceId`, `spanId` | every service, on lines written while a request is handled, when tracing is on (`TRACING_ENABLED`) | the W3C trace id and span id the line was written under, 32 and 16 hex digits; `traceId` is the id the trace store holds the request's trace under, and the same in every service the request reached. With tracing off a Python service leaves the fields out; a Kotlin service still writes them, with ids that are local to it: nothing is stored under them and the next service has others. A Python line written on a worker thread carries them only where the thread pool carries the trace (rag-service, ingestion-service) |
| `traceId` | document-service, while a stream entry is handled; ingestion-service's `Processing documents.ready` line | the W3C trace id of the entry ([events](events.md)); the trace of the request or entry that caused the event, when its publisher was under one |
| `labels.<name>` | a Python line logged with `extra={…}` or `stack_info=True` | values of that line only, nested so that a library's keyword (`error`, `url`, `source`) cannot take the name of a field of this table; `traceId` is the one `extra` key written at the top |
| `http.request.method`, `url.path`, `http.response.status_code`, `event.duration` | the gateway's access line (`log.logger` = `com.docintel.gateway.access`), one per request on the API port | nested objects in the JSON (`http.request.method` is `http` → `request` → `method`); the line also has `tenantId` and `userId` when the caller was authenticated; `url.path` has no query string; `event.duration` is nanoseconds to the response's commit; no status when the request ended with nothing committed (the client went away) |

## What is never in a line

Access tokens, session cookies, e-mail addresses and names: no service logs request headers or
token contents. The gateway's access line leaves the query string out, because `/auth/callback`
carries the authorization code there.

The gateway's line for an unexpected error (`UnexpectedErrorHandler`, ERROR, with the stack
trace) names the method and the path, not the query string, for the same reason, and logs a
copy of the exception without what Spring attached to it: Spring adds the request line, query
string included, to every error as a suppressed exception, which a logger prints. On that
line `error.type` is therefore always `…UnexpectedErrorHandler$LoggedError`; the type of the
error is the last word of `message` and the first of `error.message`. Spring Boot's default
handler, which logged the whole URI, is not registered.

Two cases remain where Spring's own last-resort line (`HttpWebHandlerAdapter`) logs the URI
with its query string: an error raised after the response has started, which cannot be
answered, and an error whose problem document could not be written (the session save failing
while the 500 is committed). Both are listed in the open decisions of the
[mental model](../dev/MENTAL-MODEL.md).

uvicorn's access line (`log.logger` = `uvicorn.access`) is the exception to "no query string": its
message is the request line as received. The Python services are reached only by the gateway and
by other services, whose query strings hold ids and filters, never a credential.

A Python record that cannot be formatted (arguments that do not fit the message, a value whose
`str` raises) is still one JSON line: its `message` starts with `log line could not be formatted`.

## Not JSON

Lines the JVM or a library prints before logging is configured (`Picked up JAVA_TOOL_OPTIONS…`,
the commons-logging notice) are plain text. So is what a Python library writes to the console
without logging: progress bars while a model loads or files are fetched, and notices of native
libraries (`onnxruntime cpuid_info warning…`). A library's `warnings.warn` is a JSON line of the
logger `py.warnings`. A consumer skips lines that do not start with `{`.
