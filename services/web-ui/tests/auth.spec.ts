import { sseBody } from './support/fakeApi';
import { API_ORIGIN, APP_ORIGIN, IDP_ORIGIN } from './support/fakeSession';
import { expect, test, userWithRole } from './support/fixtures';

test.describe('Signed out', () => {
  test('shows the landing page with a sign-in button', async ({ page }) => {
    await page.goto('/');

    await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
    await expect(page.getByRole('button', { name: 'Sign In' })).toBeVisible();
  });

  test('sends a visitor to a protected page to the gateway to sign in, naming that page', async ({ page, session }) => {
    session.autoApprove = false;

    await page.goto('/documents?tab=mine');
    await page.waitForURL(`${IDP_ORIGIN}/**`);

    expect(session.signInStarts).toEqual(['/documents?tab=mine']);
  });

  test('starts sign-in from the Sign In button and comes back into the app', async ({ page, session }) => {
    await page.goto('/');

    await page.getByRole('button', { name: 'Sign In' }).click();

    await expect(page).toHaveURL('/chat');
    await expect(page.getByRole('banner')).toBeVisible();
    expect(session.signInStarts).toEqual(['/chat']);
  });

  test('says so when the gateway reports that sign-in did not complete', async ({ page }) => {
    await page.goto('/?signin=failed');

    await expect(page.getByRole('alert')).toHaveText('Sign-in did not complete. Please try again.');
    await expect(page.getByRole('button', { name: 'Sign In' })).toBeVisible();
  });

  test('removes the tokens an earlier version of the app left in the browser', async ({ page }) => {
    await page.addInitScript(() => {
      window.localStorage.setItem('oidc.user:http://idp.test:old-client', '{"refresh_token":"old"}');
      window.localStorage.setItem('theme', 'light');
    });

    await page.goto('/');
    await expect(page.getByRole('button', { name: 'Sign In' })).toBeVisible();

    expect(await page.evaluate(() => Object.keys(window.localStorage))).toEqual(['theme']);
  });
});

test.describe('Signing in', () => {
  test('returns the user to the page they asked for, signed in', async ({ page, signIn }) => {
    await signIn('/documents');

    await expect(page).toHaveURL('/documents');
    await expect(page.getByRole('heading', { name: 'Documents', level: 1 })).toBeVisible();
  });

  test('calls the API with the session cookie and no token', async ({ page, api, signIn }) => {
    // What the app passes to fetch for calls to the gateway: the browser sends the cookie
    // of another origin only when asked to.
    await page.addInitScript((gateway) => {
      const seen: string[] = [];
      (window as unknown as { __credentials: string[] }).__credentials = seen;
      const original = window.fetch.bind(window);
      window.fetch = (input, init) => {
        if (String(input instanceof Request ? input.url : input).startsWith(gateway)) {
          seen.push(init?.credentials ?? 'not set');
        }
        return original(input, init);
      };
    }, API_ORIGIN);

    await signIn('/documents');

    await expect.poll(() => api.requestsTo('GET', '/api/v1/documents').length).toBeGreaterThan(0);
    const call = api.requestsTo('GET', '/api/v1/documents')[0];
    expect(call.headers['authorization']).toBeUndefined();
    expect(call.headers['x-tenant-id']).toBe('acme');
    const credentials = await page.evaluate(() => (window as unknown as { __credentials: string[] }).__credentials);
    expect(credentials.length).toBeGreaterThan(1);
    expect(new Set(credentials)).toEqual(new Set(['include']));
  });

  test('keeps no token where a script could read it', async ({ page, signIn }) => {
    await signIn('/chat');

    const stored = await page.evaluate(() => ({
      local: JSON.stringify(window.localStorage),
      session: JSON.stringify(window.sessionStorage),
      cookies: document.cookie,
    }));
    expect(stored.local).not.toMatch(/token|oidc/i);
    expect(stored.session).not.toMatch(/token|oidc/i);
    expect(stored.cookies).toBe('');
  });

  test('keeps the session across a reload without signing in again', async ({ page, session, signIn }) => {
    await signIn('/chat');

    await page.reload();

    await expect(page.getByRole('banner')).toBeVisible();
    expect(session.signInStarts).toHaveLength(1);
  });

  test('signs the user out at the gateway and the IdP, back to the landing page', async ({ page, session, signIn }) => {
    await signIn('/chat');
    const idpSignOut = page.waitForRequest(`${IDP_ORIGIN}/oidc/v1/end_session**`);

    await page.getByRole('button', { name: 'Account menu' }).click();
    await page.getByRole('button', { name: /sign out/i }).click();

    expect(new URL((await idpSignOut).url()).searchParams.get('post_logout_redirect_uri')).toBe(`${APP_ORIGIN}/`);
    await expect(page).toHaveURL('/');
    await expect(page.getByRole('button', { name: 'Sign In' })).toBeVisible();
    expect(session.signedIn).toBe(false);
  });

  test('sends the user to sign in again when the session ends under a page', async ({ page, session, signIn }) => {
    await signIn('/documents');
    session.autoApprove = false;
    session.signedIn = false;

    await page.reload();

    await page.waitForURL(`${IDP_ORIGIN}/**`);
    expect(session.signInStarts).toEqual(['/documents', '/documents']);
  });
});

test.describe('A session that changes under an open page', () => {
  const ask = async (page: import('@playwright/test').Page) => {
    await page.getByRole('textbox', { name: 'Question' }).fill('How many days of annual leave do I get?');
    await page.getByRole('button', { name: 'Send question' }).click();
  };

  test('sends the user to sign in again, back to this page, when a call finds the session gone', async ({ page, session, signIn }) => {
    await signIn('/chat');
    session.autoApprove = false;
    session.signedIn = false;

    await ask(page);

    await page.waitForURL(`${IDP_ORIGIN}/**`);
    expect(session.signInStarts).toEqual(['/chat', '/chat']);
  });

  test('repeats a call once when the gateway says 401 and the session is still there', async ({ page, api, signIn }) => {
    await signIn('/chat');
    let refusals = 1;
    api.on('POST', '/api/v1/query/stream', () =>
      refusals-- > 0
        ? { status: 401, json: { error: { code: 'UNAUTHORIZED' } } }
        : { contentType: 'text/event-stream', body: sseBody(api.queryEvents) },
    );

    await ask(page);

    await expect(page.getByText('Employees get 25 days of annual leave')).toBeVisible();
    const calls = api.requestsTo('POST', '/api/v1/query/stream');
    expect(calls).toHaveLength(2);
    expect(calls[1].body).toBe(calls[0].body);
  });

  test('picks up the new CSRF token when the user signed in again in another tab', async ({ page, api, session, signIn }) => {
    await signIn('/chat');
    session.csrfToken = 'csrf-token-2';

    await ask(page);

    await expect(page.getByText('Employees get 25 days of annual leave')).toBeVisible();
    expect(api.requestsTo('POST', '/api/v1/query/stream').at(-1)?.headers['x-csrf-token']).toBe('csrf-token-2');
  });

  test('signs out although its CSRF token is of an earlier session', async ({ page, session, signIn }) => {
    await signIn('/chat');
    session.csrfToken = 'csrf-token-2';

    await page.getByRole('button', { name: 'Account menu' }).click();
    await page.getByRole('button', { name: /sign out/i }).click();

    await expect(page).toHaveURL('/');
    expect(session.signedIn).toBe(false);
  });
});

test('does not go round in circles when a sign-in does not stick', async ({ page, session }) => {
  // The browser comes back from the gateway and its cookie was not kept.
  session.cookieLost = true;

  await page.goto('/documents');

  await expect(page).toHaveURL('/?signin=failed');
  await expect(page.getByRole('alert')).toBeVisible();
  expect(session.signInStarts).toEqual(['/documents']);
  // The user can still ask for another try.
  session.cookieLost = false;
  await page.getByRole('button', { name: 'Sign In' }).click();
  await expect(page).toHaveURL('/chat');
});

test.describe('Role guards', () => {
  test('shows a tenant user only Chat and Documents in the navigation', async ({ page, signIn }) => {
    await signIn('/chat');

    const nav = page.getByRole('navigation');
    await expect(nav.getByRole('link')).toHaveText(['Chat', 'Documents']);
  });

  test('redirects a tenant user away from the platform admin page', async ({ page, signIn }) => {
    await signIn('/chat');

    await page.goto('/admin');

    await expect(page).toHaveURL('/chat');
  });

  test.describe('as a platform admin', () => {
    test.use({ user: userWithRole('platform_admin') });

    test('shows the Manage, Insights and Platform sections', async ({ page, signIn }) => {
      await signIn('/chat');

      await expect(page.getByRole('navigation').getByRole('link')).toHaveText([
        'Chat',
        'Documents',
        'Manage',
        'Insights',
        'Platform',
      ]);
    });
  });
});

test('shows the error page for an unknown route', async ({ page, signIn }) => {
  await signIn('/chat');

  await page.goto('/no-such-page');

  await expect(page.getByText('404')).toBeVisible();
});
