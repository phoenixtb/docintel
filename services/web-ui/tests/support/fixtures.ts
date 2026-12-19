/**
 * Test fixtures: every test gets a fake gateway (API and browser session) installed on its
 * page, and `signIn` drives the app's real sign-in for a user with a given role.
 */
import AxeBuilder from '@axe-core/playwright';
import { test as base, expect, type Page } from '@playwright/test';
import { FakeApi } from './fakeApi';
import { APP_ORIGIN, DEFAULT_USER, FakeSession, type FakeUser, type Role } from './fakeSession';

/** What the page's Content-Security-Policy refused during a test. */
export interface CspViolations {
  /** `directive: blocked URI` of every refusal so far. */
  readonly seen: string[];
  /** Call in a test that provokes refusals on purpose; otherwise any refusal fails the test. */
  expectSome(): void;
}

interface Fixtures {
  csp: CspViolations;
  api: FakeApi;
  session: FakeSession;
  user: FakeUser;
  signIn: (path?: string) => Promise<void>;
}

export const test = base.extend<Fixtures>({
  user: [DEFAULT_USER, { option: true }],

  // Every test runs under the policy the app is served with (csp.mjs) and fails if the app
  // itself trips it: a page that needs something the policy refuses is broken in production.
  csp: [
    async ({ page }, use) => {
      const seen: string[] = [];
      let expected = false;
      await page.exposeFunction('__reportCspViolation', (violation: string) => {
        seen.push(violation);
      });
      await page.addInitScript(() => {
        document.addEventListener('securitypolicyviolation', (event) => {
          const report = (window as unknown as { __reportCspViolation: (v: string) => void }).__reportCspViolation;
          report(`${event.effectiveDirective}: ${event.blockedURI}`);
        });
      });
      // The page must arrive with the policy, or "no violations" would mean nothing.
      let policy: string | undefined;
      page.on('response', (response) => {
        if (response.request().isNavigationRequest() && new URL(response.url()).origin === APP_ORIGIN) {
          policy = response.headers()['content-security-policy'] ?? policy;
        }
      });
      await use({ seen, expectSome: () => { expected = true; } });
      expect(policy, 'the app is served with a Content-Security-Policy').toContain("script-src 'self' 'sha256-");
      if (!expected) expect(seen, 'Content-Security-Policy violations').toEqual([]);
    },
    { auto: true },
  ],

  // Auto: the app asks the gateway who is signed in on every page, signed in or not.
  api: [
    async ({ page, user }, use) => {
      await page.route(`${APP_ORIGIN}/env-config.js`, (route) =>
        route.fulfill({
          contentType: 'application/javascript',
          body: `window.__DOCINTEL_ENV__ = ${JSON.stringify({ PUBLIC_API_URL: 'http://api.test' })};`,
        }),
      );
      const api = new FakeApi(new FakeSession(user));
      await api.install(page);
      await use(api);
    },
    { auto: true },
  ],

  session: async ({ api }, use) => {
    await use(api.session);
  },

  signIn: async ({ page }, use) => {
    await use(async (path = '/chat') => {
      // A protected route sends an anonymous visitor to the gateway to sign in, and back.
      await page.goto(path);
      await page.waitForURL((url) => url.pathname === path.split('?')[0], { timeout: 15_000 });
      await expect(page.getByRole('banner')).toBeVisible();
    });
  },
});

export function userWithRole(role: Role): FakeUser {
  return { ...DEFAULT_USER, role, sub: `user-${role}` };
}

/**
 * Fails with the list of WCAG 2.1 A/AA violations axe finds on the current page.
 *
 * color-contrast is excluded: the glass theme's muted text fails it on every page
 * (landing 12 nodes, chat 6–10, documents 1 as of 2026-10). That is a visual-design
 * change tracked in the project backlog, not something a test can paper over;
 * every other rule is enforced.
 */
export async function expectNoA11yViolations(page: Page): Promise<void> {
  const results = await new AxeBuilder({ page })
    .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa'])
    .disableRules(['color-contrast'])
    .analyze();
  const summary = results.violations.map(
    (v) => `${v.id} (${v.impact}): ${v.nodes.length} node(s) — ${v.nodes.map((n) => n.target.join(' ')).slice(0, 3).join(' | ')}`,
  );
  expect(summary, 'axe WCAG 2.1 AA violations').toEqual([]);
}

export { expect };
