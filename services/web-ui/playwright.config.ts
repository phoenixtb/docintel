import { defineConfig, devices } from '@playwright/test';

/**
 * E2E tests for the static SPA. The API gateway, its browser session included, and the IdP's
 * pages are faked with Playwright request routing (tests/support), so no backend is needed.
 * The app is the build output under its production Content-Security-Policy
 * (tests/support/serveBuild.mjs); a test fails if the app trips the policy.
 */
export default defineConfig({
  testDir: './tests',

  fullyParallel: true,

  /* Fail the build on CI if you accidentally left test.only in the source code. */
  forbidOnly: !!process.env.CI,

  /* No retries: a flaky test is a bug to fix, not to retry (CLAUDE.md §6). */
  retries: 0,

  workers: process.env.CI ? 2 : undefined,

  reporter: process.env.CI
    ? [['github'], ['html', { outputFolder: 'playwright-report', open: 'never' }]]
    : [['list'], ['html', { outputFolder: 'playwright-report', open: 'never' }]],

  /* Bound every wait so a broken page fails in seconds, not minutes. */
  timeout: 20_000,
  expect: { timeout: 5_000 },

  use: {
    baseURL: 'http://localhost:4173',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },

  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
    { name: 'mobile-chrome', use: { ...devices['Pixel 5'] } },
  ],

  webServer: {
    // The built app with the headers nginx serves it with; run `npm run build` first.
    command: 'node tests/support/serveBuild.mjs 4173',
    // The origin the fake gateway is routed at (tests/support/fakeSession.ts): the only one
    // the app calls. The IdP is only ever navigated to.
    env: { CSP_CONNECT_SRC: 'http://api.test' },
    url: 'http://localhost:4173',
    // Never a server someone else started: it might serve another build or no policy.
    reuseExistingServer: false,
    timeout: 60_000,
  },
});
