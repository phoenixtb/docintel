/**
 * Runs once before any route loads: asks the gateway who is signed in, so pages and guards
 * start from the real state, and registers what happens when the session ends under a page.
 *
 * A session that ends on a protected page sends the browser to sign in again and back to
 * that page; on the landing page nothing happens until the user clicks Sign In.
 */

import { browser } from '$app/environment';
import { UNAUTHED_STATE, forgetStoredTokens, login, onSessionExpired, restoreSession, setAuthState } from '$lib/auth';

export async function init() {
  if (!browser) return;
  forgetStoredTokens();
  onSessionExpired(() => {
    setAuthState(UNAUTHED_STATE);
    if (window.location.pathname !== '/') login();
  });
  await restoreSession();
}
