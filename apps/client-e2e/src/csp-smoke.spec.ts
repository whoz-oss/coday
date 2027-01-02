import { randomUUID } from 'node:crypto'
import { type ChildProcess, spawn } from 'node:child_process'
import * as fs from 'node:fs'
import * as path from 'node:path'
import { workspaceRoot } from '@nx/devkit'
import { expect, type Page, test } from '@playwright/test'

// Smoke test of the security headers, through the REAL Express app in front of the BUILT client (the dev server of the
// other specs sends no Content-Security-Policy): the app loads without a single violation, an HTML file of the Files
// panel runs its inline script in the sandboxed preview, a selection in it reaches the composer of the viewer, and a
// request the file makes to send something out is blocked. The AgentOS API is mocked in the browser, as in the other
// specs; only the bytes of the HTML file come from a fake AgentOS, through the preview route of the server.
//
// Run it with `pnpm nx run client-e2e:csp-e2e` (it builds the client first). Skipped, with a reason, when the client is
// not built.

const CLIENT = path.join(workspaceRoot, 'apps/client/dist/browser')
const CASE_ID = randomUUID()
const NAMESPACE_ID = randomUUID()

/** A report with an inline script: it writes to its own page, and tries to send a request out of it. */
const REPORT = `<!doctype html><html><head><title>Report</title></head><body>
<p id="sentence">Select this sentence please</p>
<p id="ran">script did not run</p>
<p id="outgoing">pending</p>
<script>
  document.getElementById('ran').textContent = 'script ran'
  // mode no-cors: the request would be sent (and its answer hidden) if the policy let it leave the page.
  fetch('/api/config/client', { mode: 'no-cors' }).then(
    function () { document.getElementById('outgoing').textContent = 'request sent' },
    function () { document.getElementById('outgoing').textContent = 'request blocked' }
  )
</script></body></html>`

async function startStack(env: Record<string, string> = {}): Promise<{ base: string; stop: () => void }> {
  const child: ChildProcess = spawn('pnpm', ['exec', 'tsx', 'apps/client-e2e/src/support/csp-stack.ts'], {
    cwd: workspaceRoot,
    env: { ...process.env, CSP_E2E_CLIENT: CLIENT, CSP_E2E_HTML: REPORT, ...env },
    stdio: ['pipe', 'pipe', 'inherit'],
  })
  const port = await new Promise<number>((resolve, reject) => {
    let out = ''
    child.stdout?.on('data', (chunk: Buffer) => {
      out += chunk.toString()
      const match = /LISTENING (\d+)/.exec(out)
      if (match) resolve(Number(match[1]))
    })
    child.on('exit', (code) => reject(new Error(`the test stack stopped with code ${code}`)))
    setTimeout(() => reject(new Error('the test stack did not start')), 60_000)
  })
  return { base: `http://127.0.0.1:${port}`, stop: () => stop(child) }
}

/** The stack stops when its standard input ends (pnpm may not pass a signal down to it), or when it is killed. */
function stop(child: ChildProcess): void {
  child.stdin?.end()
  child.kill('SIGTERM')
}

/** The AgentOS API of one case with one HTML file, answered in the browser. Nothing is ever written. */
async function mockApi(page: Page): Promise<void> {
  const caseBase = `/api/agentos/api/cases/${CASE_ID}`
  await page.route('**/api/setup/status', (route) =>
    route.fulfill({
      json: { mode: 'managed', setupEnabled: false, setupDone: true, steps: { agentos: { state: 'done' } } },
    })
  )
  await page.route('**/api/agentos/**', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const json = (status: number, body: unknown) => route.fulfill({ status, json: body })
    if (request.method() !== 'GET') return json(405, { message: 'Read-only test' })
    if (url.pathname === '/api/agentos/api/git-workspaces-configuration') return json(200, { enabled: false })
    if (url.pathname === '/api/agentos/api/usage-configuration') return json(200, { enabled: false })
    if (!url.pathname.startsWith(caseBase)) return json(404, { message: 'Not provided by this test' })
    const rest = url.pathname.slice(caseBase.length)
    if (rest === '/files/directory') {
      return json(200, {
        path: '',
        entries: [
          { path: 'report.html', name: 'report.html', directory: false, size: REPORT.length, lastModified: '' },
        ],
        totalEntries: 1,
        page: 0,
        pageSize: 200,
        hasMore: false,
        capability: 'READ',
      })
    }
    if (rest === '/files/manifest') return json(200, { capability: 'READ', files: [] })
    if (rest === '/files/content') return json(200, { content: REPORT, etag: 'e1' })
    return json(404, { message: 'Not provided by this test' })
  })
}

/**
 * Collects the violations the browser reports for the APP (its own document), whatever the console says. The page of a
 * preview is left out on purpose: blocking what it tries to send out is what its policy is for.
 */
async function watchViolations(page: Page): Promise<() => Promise<string[]>> {
  await page.addInitScript(() => {
    const seen: string[] = []
    ;(window as unknown as { __violations: string[] }).__violations = seen
    document.addEventListener('securitypolicyviolation', (event) =>
      seen.push(`${event.violatedDirective} ${event.blockedURI}`)
    )
  })
  const consoleViolations: string[] = []
  page.on('console', (message) => {
    const fromPreview = message.location().url.includes('/preview/exchange/')
    if (!fromPreview && /content security policy/i.test(message.text())) consoleViolations.push(message.text())
  })
  return async () => [
    ...(await page.evaluate(() => (window as unknown as { __violations: string[] }).__violations)),
    ...consoleViolations,
  ]
}

test.describe('security headers through the real server', () => {
  test.skip(!fs.existsSync(path.join(CLIENT, 'index.html')), 'the client is not built (run: pnpm nx run client:build)')
  test.describe.configure({ mode: 'serial' })

  let stack: { base: string; stop: () => void }

  test.beforeAll(async () => {
    stack = await startStack()
  })
  test.afterAll(() => stack?.stop())

  test('the app loads, under its Content-Security-Policy, with no violation in the console', async ({ page }) => {
    const violations = await watchViolations(page)
    await mockApi(page)
    const response = await page.goto(`${stack.base}/home?ns=${NAMESPACE_ID}&case=${CASE_ID}`)

    const policy = response?.headers()['content-security-policy'] ?? ''
    expect(policy).toContain("default-src 'self'")
    expect(policy).toContain("script-src 'self'")
    expect(policy).toContain("frame-ancestors 'none'")
    await expect(page.locator('app-root')).not.toBeEmpty()
    await expect(page.locator('[data-track="CaseChat-openFiles"]')).toBeVisible()
    expect(await violations()).toEqual([])
  })

  test('an HTML file runs its inline script in the sandboxed preview, a selection in it reaches the composer, and its request out is blocked', async ({
    page,
  }) => {
    const violations = await watchViolations(page)
    await mockApi(page)
    const previews: { url: string; csp: string; status: number }[] = []
    page.on('response', (response) => {
      if (new URL(response.url()).pathname.startsWith('/preview/exchange/')) {
        previews.push({
          url: response.url(),
          csp: response.headers()['content-security-policy'] ?? '',
          status: response.status(),
        })
      }
    })

    await page.goto(`${stack.base}/home?ns=${NAMESPACE_ID}&case=${CASE_ID}`)
    await page.locator('[data-track="CaseChat-openFiles"]').click()
    await page.locator('[data-track="ExchangeItem-file_CASE:report.html"]').click()

    const frameElement = page.locator('iframe.exchange-content-viewer__iframe')
    await expect(frameElement).toHaveAttribute('sandbox', 'allow-scripts allow-popups')
    await expect(frameElement).toHaveAttribute(
      'src',
      new RegExp(`^/preview/exchange/case/${CASE_ID}/report\\.html\\?bridge=1`)
    )
    const report = page.frameLocator('iframe.exchange-content-viewer__iframe')

    // The file runs its inline script...
    await expect(report.locator('#ran')).toHaveText('script ran')
    // ... and what it tries to send out of the page never leaves it.
    await expect(report.locator('#outgoing')).toHaveText('request blocked')

    // A selection in the page reaches the composer of the viewer, through the bridge.
    await report.locator('#sentence').selectText()
    await expect(page.locator('agentos-exchange-content-viewer .selection-composer__input')).toBeVisible()

    expect(previews.length).toBeGreaterThan(0)
    for (const preview of previews) {
      expect(preview.status).toBe(200)
      expect(preview.csp).toContain('sandbox allow-scripts allow-popups;')
      expect(preview.csp).toContain("default-src 'none'")
      expect(preview.csp).not.toContain('connect-src')
    }
    expect(await violations()).toEqual([])
  })

  test('the preview refuses to be opened as a page of its own', async ({ request }) => {
    const response = await request.get(`${stack.base}/preview/exchange/case/${CASE_ID}/report.html`, {
      headers: { 'Sec-Fetch-Dest': 'document' },
    })
    expect(response.status()).toBe(403)
    expect(response.headers()['content-security-policy']).toContain('sandbox allow-scripts allow-popups;')
    expect(await response.text()).not.toContain('script did not run')
  })
})

test.describe('report-only mode', () => {
  test.skip(!fs.existsSync(path.join(CLIENT, 'index.html')), 'the client is not built (run: pnpm nx run client:build)')

  test('sends the policy of the app as report-only, and the app still loads', async ({ page }) => {
    const stack = await startStack({ CSP_E2E_REPORT_ONLY: 'true' })
    try {
      await mockApi(page)
      const response = await page.goto(`${stack.base}/home?ns=${NAMESPACE_ID}&case=${CASE_ID}`)
      expect(response?.headers()['content-security-policy']).toBeUndefined()
      expect(response?.headers()['content-security-policy-report-only']).toContain("default-src 'self'")
      await expect(page.locator('app-root')).not.toBeEmpty()
    } finally {
      stack.stop()
    }
  })
})
