/**
 * Central API fetch wrapper: every call to the gateway goes through apiFetch.
 *
 * The request is authenticated by the session cookie the browser sends by itself
 * (`credentials: 'include'`); the app has no token to attach. A request that changes
 * something also carries the session's CSRF token, which the gateway requires.
 *
 * A 401 means the session may have ended. The gateway is asked once; if the session is still
 * there the request is repeated and its answer returned whatever it is, otherwise the central
 * session-expired handler runs (hooks.client.ts) whichever page made the call.
 *
 * A 403 CSRF_TOKEN_INVALID on a write means the token is of an earlier session: the user signed
 * in again in another tab. The session is asked for its token and the request repeated once.
 */

import { csrfToken, getTenantId, restoreSession, triggerSessionExpired } from '$lib/auth';
import { getEnv } from '$lib/env';

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

function buildHeaders(base: HeadersInit | undefined, method: string): Record<string, string> {
  const existing = base ? Object.fromEntries(new Headers(base).entries()) : {};
  const csrf = csrfToken();
  return {
    ...existing,
    'X-Tenant-Id': getTenantId(),
    ...(!SAFE_METHODS.has(method) && csrf ? { 'X-CSRF-Token': csrf } : {}),
  };
}

export async function apiFetch(url: string, options: RequestInit = {}): Promise<Response> {
  const method = (options.method ?? 'GET').toUpperCase();
  // Use caller's AbortSignal (e.g. SSE AbortController) if provided, else 30s default.
  // SSE callers supply their own signal so they must not be capped at 30s.
  const signal = options.signal ?? AbortSignal.timeout(30_000);
  const send = () =>
    fetch(`${getEnv().PUBLIC_API_URL}${url}`, {
      ...options,
      headers: buildHeaders(options.headers, method),
      credentials: 'include',
      signal,
    });

  const response = await send();
  if (response.status === 403 && !SAFE_METHODS.has(method) && (await isCsrfRefusal(response))) {
    await restoreSession();
    return send();
  }
  if (response.status !== 401) return response;

  const session = await restoreSession();
  // Still signed in: signing in again would not help, so a second 401 is the caller's answer.
  if (session.isAuthenticated) return send();
  triggerSessionExpired();
  throw new Error('Session expired');
}

async function isCsrfRefusal(response: Response): Promise<boolean> {
  try {
    const body = (await response.clone().json()) as { error?: { code?: unknown } } | null;
    return body?.error?.code === 'CSRF_TOKEN_INVALID';
  } catch {
    return false;
  }
}
