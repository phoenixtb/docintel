# ADR-0011 — The browser's session is held by the gateway; the browser holds a cookie

- Status: accepted; gateway and IdP side in code, the web UI still signs in on its own (future:
  it switches to the session and its public client is removed)
- Date: 2026-12-19

## Context

The web UI is a static single-page app. It signs in with the IdP itself (authorization code
with PKCE as a public client) and keeps the access token, the id token and a refresh token
valid for up to 30 days in `localStorage`. Anything that runs in the page can read them: a
script injected through an answer or a compromised dependency takes a credential that works
from anywhere, for weeks, and that the user cannot see being used. The page's
Content-Security-Policy and the answer sanitiser lower the odds of such a script; they do not
change what it would find.

The gateway already validates every access token (signature, expiry, issuer, audience), derives
the identity from it, asks OPA and signs the identity for the backend. Machine clients (the
E2E accounts, a future mobile app) send bearer tokens and must keep working.

## Decision

1. **The gateway is the OIDC client for the browser.** A confidential client ("DocIntel Web
   Session": authorization code with PKCE, client secret, refresh tokens) whose redirect is the
   gateway's callback. The browser is sent to the IdP and comes back to the gateway; it never
   receives a token.
2. **Tokens live in a server-side session; the browser gets its id.** The session (access
   token, refresh token, CSRF token) is stored through Spring Session in a Redis that only the
   gateway reaches (`gateway-redis`: its own network, its own password, nothing on disk), so
   any gateway replica serves it and a gateway restart signs nobody out. It is not the Redis
   the backends share: a session holds a user's refresh token, and session values are
   Java-serialised, so a service that could write there could hand the gateway bytes to
   deserialise. A session stores token values and their times only; the client registration,
   and with it the client secret, is not copied into sessions. The cookie is
   `HttpOnly`, `SameSite=Lax`, `Secure` (off only on the local plain-http stack), without a
   `Domain`. Lax, not Strict: the IdP's redirect to the callback is a cross-site navigation and
   must carry it.
3. **One way to authenticate a request.** The resource server's token is taken from the
   `Authorization` header or, without one, from the session the cookie names
   (`SessionAccessTokens`). From there on the two are the same: the JWT checks, the tenant
   filter, OPA and the signed identity do not know which it was. The sign-in itself leaves no
   security context in the session, so there is no second kind of principal to keep in step.
4. **Renewal is the gateway's.** A session's access token is renewed with the refresh token
   shortly before it expires. Requests of one session that arrive together share one renewal,
   because the IdP rotates refresh tokens and a second use of the old one would end the session.
   The renewed tokens are written to the store before the renewal is released, not when the
   request that renewed is answered. A renewal the IdP refuses ends the sign-in (401); an IdP that cannot be reached is 503 and the
   session is kept.
5. **Cross-site request forgery.** A request that changes something and is authenticated by the
   cookie must carry the session's CSRF token in `X-CSRF-Token`. The UI reads the token from
   `GET /auth/session`. A request with an `Authorization` header is not such a request.
6. **Where the browser may be sent.** After sign-in, to a path on the configured UI origin;
   after sign-out, to the IdP's end-session endpoint and from there to the UI's start page.
   Nothing else: a `return` value that is not a path becomes `/`. The sign-out address names
   the client and carries no id token: it is handed to page script, and an id token is a
   signed token of the same issuer.
7. **The id from before sign-in is never the signed-in one.** The session id changes at the
   callback before anything else is done, and a failure after that ends the session.
8. **What any site can make a browser do changes nothing for a signed-in user.** Opening the
   sign-in or the callback address with a signed-in session neither signs it out nor shortens
   it.
9. **The cookie stops at the gateway.** It is removed from the request before it is forwarded.

## Consequences

- A script in the page can still act as the user while the page is open (it can call the API
  with the cookie); it can no longer take a credential away. The 30-day refresh token is out of
  the browser entirely.
- One more container (`gateway-redis`, 64 MB limit) holds user tokens in memory: access tokens
  good for 15 minutes, refresh tokens good until used or 24 hours idle. Restarting it signs
  everyone out. Whoever takes over the gateway process can read them; no backend can.
- Session values are Java-serialised by Spring Session (the CSRF token and the pending
  authorization request are Spring Security classes). An upgrade of Spring Security can make
  existing sessions unreadable; users then sign in again.
- At sign-out the IdP is not told which session to end, so it asks the user to confirm on its
  own page. Sending the id token as a hint would skip that page; it would need a sign-out that
  is a navigation, not an answer to script.
- A cookie can still be planted in a browser by another application on the same host or a
  parent domain (login CSRF by cookie tossing); `state`, `nonce` and PKCE are bound to the
  session, so a forged callback fails, but a user could be signed in to a session an attacker
  started. A deployment under https should name the cookie `__Host-…`
  (`docintel.session.cookie-name`).
- Starting a sign-in writes a small session for 10 minutes and is not rate limited; a flood
  fills only the session store, where sign-ins never finished are evicted first.
- The gateway has state and one more outbound dependency on the request path, but only for a
  session whose token is due: the token endpoint, bounded by a timeout.
- The UI and the gateway must be the same site for the cookie to be sent on the UI's requests
  (`localhost:3001` and `localhost:8080` are; in a deployment, two hosts under one registrable
  domain, or one host).
- The one-renewal rule holds within a gateway instance. Two replicas renewing the same session
  at the same moment can still collide, as can a request that loaded the session an instant
  before a renewal was stored; the IdP refuses the old refresh token and the session is signed
  out, so the user signs in again. Accepted until there is more than one replica.
- A session ends when it is idle for 8 hours, when the user signs out, or when the IdP refuses
  its refresh token. Signing out at the IdP elsewhere does not reach the gateway before the next
  renewal (no back-channel logout).

## Alternatives considered

- **Tokens in memory, silent renewal through the IdP session.** Removes the stored refresh
  token but keeps access tokens in script reach and needs third-party cookies or a hidden frame
  that browsers increasingly block. Rejected.
- **A separate session service next to the gateway.** The same design with one more hop and one
  more thing to deploy; the gateway already owns token validation. Rejected.
- **Keep the session's login as its own principal** (Spring's default for `oauth2Login`) and map
  it to the identity separately from bearer tokens. Two paths that must agree on every claim
  rule. Rejected for point 3.
- **`SameSite=Strict`.** Breaks the return from an IdP on another site. Rejected; Lax plus the
  CSRF token covers what Strict would.
