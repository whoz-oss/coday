import { defineConfig, devices } from '@playwright/test'

/**
 * Playwright config of the security headers smoke test: no dev server (the spec starts the Express app of Coday over the
 * built client itself, see `src/support/csp-stack.ts`), one browser.
 */
export default defineConfig({
  testDir: './src',
  testMatch: /csp-smoke\.spec\.ts$/,
  timeout: 120_000,
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  use: { trace: 'retain-on-failure', screenshot: 'only-on-failure' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
})
