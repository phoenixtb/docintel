/**
 * Who is signed in, as the gateway's browser session says (docs/contracts/browser-session.md).
 *
 * The app holds no token. The gateway signs the user in at the IdP, keeps the tokens in its
 * session and gives the browser an HttpOnly cookie; this module asks the gateway who that
 * session belongs to, sends the browser to the gateway to sign in, and ends the session.
 * What it keeps is the user's profile and the session's CSRF token, both in memory only.
 */

import { browser } from '$app/environment';
import { get, writable } from 'svelte/store';
import { getEnv } from '$lib/env';

export interface User {
  id: string;
  email: string;
  name: string;
  tenantId: string;
  role: string;
}

export interface AuthState {
  isAuthenticated: boolean;
  user: User | null;
}

export const UNAUTHED_STATE: AuthState = { isAuthenticated: false, user: null };

/** The single source of truth for pages and guards. */
export const authStore = writable<AuthState>(UNAUTHED_STATE);

export function setAuthState(state: AuthState) {
  authStore.set(state);
}

export function getAuthState(): AuthState {
  return get(authStore);
}

export function getTenantId(): string {
  return get(authStore).user?.tenantId || 'default';
}

export function getRole(): string {
  return get(authStore).user?.role || 'tenant_user';
}

export function isPlatformAdmin(): boolean {
  return getRole() === 'platform_admin';
}

export function isTenantAdmin(): boolean {
  const role = getRole();
  return role === 'tenant_admin' || role === 'platform_admin';
}

// ---- Session-expired callback (registered once by hooks.client.ts) ----

let sessionExpiredHandler: (() => void) | null = null;

export function onSessionExpired(handler: () => void) {
  sessionExpiredHandler = handler;
}

export function triggerSessionExpired() {
  sessionExpiredHandler?.();
}

// ---- The session ----

/** Sent back in X-CSRF-Token on requests that change something; never stored outside memory. */
let csrf: string | null = null;

export function csrfToken(): string | null {
  return csrf;
}

function gateway(): string {
  return getEnv().PUBLIC_API_URL;
}

const ROLES = new Set(['tenant_user', 'tenant_admin', 'platform_admin']);

/** The gateway's answer as this app's state; anything not shaped like a signed-in session is "nobody". */
export function sessionToState(body: unknown): { state: AuthState; csrfToken: string | null } {
  const session = body as { authenticated?: unknown; user?: Record<string, unknown>; csrfToken?: unknown } | null;
  const user = session?.user;
  if (session?.authenticated !== true || !user || typeof user.id !== 'string' || !user.id) {
    return { state: UNAUTHED_STATE, csrfToken: null };
  }
  const text = (value: unknown) => (typeof value === 'string' ? value : '');
  const role = text(user.role);
  return {
    state: {
      isAuthenticated: true,
      user: {
        id: user.id,
        email: text(user.email),
        name: text(user.name) || 'User',
        tenantId: text(user.tenantId) || 'default',
        // An unknown role gets the least: the gateway decides what a request may do anyway.
        role: ROLES.has(role) ? role : 'tenant_user',
      },
    },
    csrfToken: text(session.csrfToken) || null,
  };
}

let restoring: Promise<AuthState> | null = null;

/**
 * Asks the gateway who is signed in and updates the store. Concurrent callers share one
 * request. A gateway that cannot be reached counts as nobody signed in.
 */
export function restoreSession(): Promise<AuthState> {
  if (!browser) return Promise.resolve(UNAUTHED_STATE);
  restoring ??= fetch(`${gateway()}/auth/session`, {
    credentials: 'include',
    headers: { Accept: 'application/json' },
    signal: AbortSignal.timeout(10_000),
  })
    .then(async (response) => sessionToState(response.ok ? await response.json() : null))
    .catch(() => sessionToState(null))
    .then((session) => {
      csrf = session.csrfToken;
      setAuthState(session.state);
      if (session.state.isAuthenticated) forgetSignInStarted();
      return session.state;
    })
    .finally(() => {
      restoring = null;
    });
  return restoring;
}

// ---- Sign-in that does not stick ----
//
// When the browser comes back from a sign-in and the gateway still says nobody is signed in
// (the cookie was not kept or not sent: UI and gateway on different sites, a Secure cookie over
// http, a CORS origin that does not match), sending it to sign in again would loop for ever,
// each round a call to the IdP and a session in the gateway's store. The app remembers that
// it started a sign-in (a time, in sessionStorage; nothing secret) and does not start another
// by itself right after.

const SIGN_IN_STARTED = 'docintel.signin.started';
const SIGN_IN_SETTLES_MS = 60_000;

function signInJustStarted(): boolean {
  try {
    const at = Number(window.sessionStorage.getItem(SIGN_IN_STARTED));
    return Number.isFinite(at) && at > 0 && Date.now() - at < SIGN_IN_SETTLES_MS;
  } catch {
    return false;
  }
}

function forgetSignInStarted(): void {
  try {
    window.sessionStorage.removeItem(SIGN_IN_STARTED);
  } catch {
    // Storage unavailable: nothing to forget.
  }
}

/**
 * Sends the browser to the gateway to sign in; it comes back to [returnPath].
 *
 * @param byUser true when the user asked for it (the Sign In button). A sign-in the app starts
 *   by itself is not repeated right after one that did not stick: the browser goes to the
 *   landing page, which says so.
 */
export function login(returnPath?: string, byUser = false): void {
  if (!browser) return;
  if (!byUser && signInJustStarted()) {
    forgetSignInStarted();
    window.location.assign('/?signin=failed');
    return;
  }
  try {
    window.sessionStorage.setItem(SIGN_IN_STARTED, String(Date.now()));
  } catch {
    // Storage unavailable: sign-in still works, without the guard.
  }
  // From the landing page there is nowhere to come back to but the app itself.
  const here = window.location.pathname === '/' ? '/chat' : window.location.pathname + window.location.search;
  const path = returnPath ?? here;
  window.location.assign(`${gateway()}/oauth2/authorization/zitadel?return=${encodeURIComponent(path)}`);
}

/**
 * Ends the session at the gateway, then sends the browser where the gateway says: the IdP's
 * end-session page, which returns to the start page. If the gateway cannot be asked, the
 * start page.
 */
export async function logout(): Promise<void> {
  if (!browser) return;
  let next = '/';
  const ask = () =>
    fetch(`${gateway()}/auth/logout`, {
      method: 'POST',
      credentials: 'include',
      headers: { Accept: 'application/json', ...(csrf ? { 'X-CSRF-Token': csrf } : {}) },
      signal: AbortSignal.timeout(10_000),
    });
  try {
    let response = await ask();
    if (response.status === 403) {
      // The CSRF token is of an earlier session (signed in again in another tab): get this one's.
      await restoreSession();
      response = await ask();
    }
    const body = response.ok ? ((await response.json()) as { logoutUrl?: unknown }) : null;
    if (typeof body?.logoutUrl === 'string' && /^https?:\/\//.test(body.logoutUrl)) next = body.logoutUrl;
  } catch {
    // Unreachable gateway: the session ends when it expires; the app forgets it now.
  }
  csrf = null;
  setAuthState(UNAUTHED_STATE);
  window.location.assign(next);
}

/**
 * Removes what earlier versions of the app kept in localStorage: the access, id and refresh
 * tokens of the user (oidc-client-ts, keys `oidc.*`). A browser that used such a version
 * still holds them, and the refresh token stays valid for weeks.
 */
export function forgetStoredTokens(): void {
  if (!browser) return;
  try {
    for (const key of Object.keys(window.localStorage)) {
      if (key.startsWith('oidc.')) window.localStorage.removeItem(key);
    }
  } catch {
    // Storage unavailable: nothing was kept there either.
  }
}
