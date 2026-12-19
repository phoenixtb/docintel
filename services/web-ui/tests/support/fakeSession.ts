/**
 * The sign-in side of the stand-in gateway, and the IdP pages a browser passes through.
 *
 * The app's part of sign-in is small: send the browser to the gateway, and ask the gateway
 * who is signed in (docs/contracts/browser-session.md). The code flow itself is the gateway's
 * and is tested there. This fake keeps what the real gateway keeps in its session: whether
 * the browser is signed in, as whom, and the CSRF token writes must carry.
 *
 * The real session is named by a cookie. Here it is state of the test's page, because the
 * fake gateway is another site than the app under test and a Lax cookie would not be sent.
 */
import type { Request, Route } from '@playwright/test';

export const APP_ORIGIN = 'http://localhost:4173';
export const IDP_ORIGIN = 'http://idp.test';
export const API_ORIGIN = 'http://api.test';

export type Role = 'tenant_user' | 'tenant_admin' | 'platform_admin';

export interface FakeUser {
  sub: string;
  email: string;
  name: string;
  tenantId: string;
  role: Role;
}

export const DEFAULT_USER: FakeUser = {
  sub: 'user-1',
  email: 'ana@acme.test',
  name: 'Ana Analyst',
  tenantId: 'acme',
  role: 'tenant_user',
};

/** As the gateway answers the app's origin: credentials allowed, so never a wildcard origin. */
export const CORS_HEADERS = {
  'access-control-allow-origin': APP_ORIGIN,
  'access-control-allow-credentials': 'true',
  'access-control-allow-headers': 'accept, content-type, x-csrf-token, x-tenant-id',
  'access-control-allow-methods': 'GET, POST, PUT, PATCH, DELETE, OPTIONS',
};


type Fulfilment = Parameters<Route['fulfill']>[0];

export class FakeSession {
  signedIn = false;
  /** The session's CSRF token; a test changes it to stand for a new session of the same browser. */
  csrfToken = 'csrf-token-1';
  /** When true the browser comes back from sign-in and is still nobody: its cookie was not kept. */
  cookieLost = false;
  /** When false, starting a sign-in ends on the IdP's login page instead of coming back signed in. */
  autoApprove = true;
  /** The `return` parameter of every sign-in the browser started, in order. */
  readonly signInStarts: (string | null)[] = [];
  /** How often the app asked who is signed in. */
  sessionRequests = 0;

  constructor(readonly user: FakeUser = DEFAULT_USER) {}

  /** The gateway's session endpoints; undefined for any other path. */
  handle(request: Request, url: URL): Fulfilment | undefined {
    switch (`${request.method()} ${url.pathname}`) {
      case 'GET /oauth2/authorization/zitadel':
        return this.startSignIn(url);
      case 'GET /auth/session':
        this.sessionRequests += 1;
        return { headers: { 'cache-control': 'no-store' }, json: this.session() };
      case 'POST /auth/logout':
        return this.signOut(request);
      default:
        return undefined;
    }
  }

  /** The IdP's pages: its login page, and its end-session address, which returns to the app. */
  idpPage(url: URL): Fulfilment {
    if (url.pathname === '/oidc/v1/end_session') {
      return { status: 302, headers: { location: url.searchParams.get('post_logout_redirect_uri') ?? `${APP_ORIGIN}/` } };
    }
    return { contentType: 'text/html', body: '<title>IdP login</title><h1>IdP login</h1>' };
  }

  private startSignIn(url: URL): Fulfilment {
    const requested = url.searchParams.get('return');
    this.signInStarts.push(requested);
    if (!this.autoApprove) {
      // The real gateway answers 302. Playwright does not route the request a fulfilled
      // redirect leads to, so the hop to the IdP is a page that navigates there at once.
      return {
        contentType: 'text/html',
        body: `<meta http-equiv="refresh" content="0;url=${IDP_ORIGIN}/oauth/v2/authorize">`,
      };
    }
    this.signedIn = !this.cookieLost;
    // As the gateway does: back to a path of the UI, or to its start page.
    const path = requested && /^\/(?!\/)/.test(requested) ? requested : '/';
    return { status: 302, headers: { location: `${APP_ORIGIN}${path}` } };
  }

  private session() {
    if (!this.signedIn) return { authenticated: false };
    const { sub, email, name, tenantId, role } = this.user;
    return { authenticated: true, user: { id: sub, email, name, tenantId, role }, csrfToken: this.csrfToken };
  }

  private signOut(request: Request): Fulfilment {
    if (!this.signedIn) return { json: { logoutUrl: `${APP_ORIGIN}/` } };
    if (request.headers()['x-csrf-token'] !== this.csrfToken) return csrfRefusal();
    this.signedIn = false;
    const idp = new URL(`${IDP_ORIGIN}/oidc/v1/end_session`);
    idp.searchParams.set('client_id', 'session-client');
    idp.searchParams.set('post_logout_redirect_uri', `${APP_ORIGIN}/`);
    return { json: { logoutUrl: idp.toString() } };
  }
}

export function csrfRefusal(): Fulfilment {
  return { status: 403, json: { error: { code: 'CSRF_TOKEN_INVALID', message: 'The request needs the session CSRF token.' } } };
}

export function unauthorized(): Fulfilment {
  return { status: 401, json: { error: { code: 'UNAUTHORIZED', message: 'Missing or invalid access token.' } } };
}
