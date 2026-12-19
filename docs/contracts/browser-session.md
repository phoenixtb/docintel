# Contract — the browser session at the gateway

Decision: [ADR-0011](../adr/0011-browser-session-at-the-gateway.md). All paths are on the
api-gateway's public port. Machine clients are not affected: a request with an `Authorization`
header is authenticated by that header and by nothing else.

## Cookie

| Attribute | Value |
|---|---|
| name | `DOCINTEL_SESSION` (`docintel.session.cookie-name`) |
| value | an opaque session id; it changes at sign-in |
| `HttpOnly` | always |
| `SameSite` | `Lax` |
| `Secure` | `docintel.session.cookie-secure` (default true; false on the local http stack) |
| `Path` / `Domain` | `/` / none (host-only) |

The cookie is never forwarded to a backend.

## Endpoints

| Request | Answer |
|---|---|
| `GET /oauth2/authorization/zitadel?return=<path>` | 302 to the IdP's authorization endpoint (code flow, PKCE S256, `state`, `nonce`, scopes `openid profile email offline_access`) and the cookie of a session that lives 10 minutes until sign-in completes. `return` is a path of the web UI (`/…`, at most 512 characters, only characters valid unencoded in a URL: letters, digits, ``-._~!$&'()*+,;=:@/?#`` and `%XX` escapes); anything else is read as `/`. On a session that is already signed in, its lifetime is unchanged |
| `GET /login/oauth2/code/zitadel?code&state` | the IdP's redirect target. Success: the session is signed in under a new id, 302 to `<ui origin><return path>`. Failure (unknown `state`, refused code, id token that does not verify): 302 to `<ui origin>/?signin=failed`; the session is dropped unless it is already signed in, which it then stays |
| `GET /auth/session` | 200, `Cache-Control: no-store`. Signed in: `{"authenticated": true, "user": {"id", "email", "name", "tenantId", "role"}, "csrfToken"}`; `role` is the coarse role; `csrfToken` is null for a caller authenticated by a bearer token. Nobody signed in: `{"authenticated": false}`, and no session is created. Never contains a token |
| `POST /auth/logout` | needs the CSRF token when the cookie names a signed-in session. Ends the session and deletes the cookie; 200 `{"logoutUrl"}`: the IdP's end-session address with `client_id` and `post_logout_redirect_uri` (the UI's start page), to which the UI sends the browser. It carries no token. Without a signed-in session (no cookie, or one that names none): 200 with the UI's start page |
| `POST /logout` | not an endpoint: answered like any unknown path |

## A request of a session

A request with the cookie and no `Authorization` header is authenticated with the session's
access token, which passes the checks any bearer token passes
([internal-auth.md](internal-auth.md), [gateway-errors.md](gateway-errors.md)).

| Situation | Answer |
|---|---|
| no cookie, no header; a cookie naming no session; a session that is not signed in | 401 `UNAUTHORIZED` |
| unsafe method (not GET, HEAD, OPTIONS, TRACE) by the cookie of a signed-in session without that session's token in `X-CSRF-Token` | 403 `CSRF_TOKEN_INVALID` |
| access token due (30 s before expiry): renewed with the refresh token first; concurrent requests of the session share the renewal, and the renewed tokens are stored before any of them goes on | as the request itself |
| the IdP refuses the renewal (`invalid_grant`, `invalid_token`) | 401 `UNAUTHORIZED`; the session is no longer signed in |
| the IdP cannot be reached for the renewal, or answers anything else | 503 `SERVICE_UNAVAILABLE`; the session is kept |

## Lifetime

Idle timeout 8 h (`docintel.session.idle-timeout`). Sign-out, or a refused renewal, ends the
sign-in at once. The IdP bounds a refresh token at 24 h idle and 30 days in total.

## Configuration

`docintel.session.*` (`SessionProperties`), all required at startup: `client-id`,
`client-secret` (from `config/zitadel/gateway.env`, loaded by the gateway only), `public-url`,
`authorization-uri`, `token-uri`, `end-session-uri`, `ui-origin`, `store.host` and
`store.password` (`SESSION_REDIS_PASSWORD`, given to the gateway and its session Redis only).

## What a session holds

Stored in the gateway's own Redis under `docintel:gateway:session:`: the access token, the
refresh token, their times, the subject, the CSRF token, and during a sign-in the pending
authorization request and return path. Not the client secret and not the id token.

## Conformance

`BrowserSessionTest`, `ReturnPathTest`, `SessionPropertiesTest` (api-gateway);
`tests/scripts/test_compose_env_files.py`, `tests/scripts/test_compose_networks.py`,
`tests/scripts/test_zitadel_env_files.bats`.
