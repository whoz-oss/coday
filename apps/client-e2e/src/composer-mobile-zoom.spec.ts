import { expect, Locator, Page, test } from '@playwright/test'

// iOS Safari zooms the page in when a focused text field has a font size below 16px. The composers must stay at or
// above 16px on touch / narrow viewports (the viewport meta tag is left alone so that pinch-zoom stays possible), and
// keep their 14px on desktop.

const NAMESPACE_ID = '11111111-1111-4111-8111-111111111111'
const CASE_ID = '22222222-2222-4222-8222-222222222222'
const CASE = { id: CASE_ID, namespaceId: NAMESPACE_ID, title: 'Existing conversation', status: 'IDLE', role: 'ADMIN' }

/** Isolate the UI from all real APIs, including mutations and event streams. */
async function mockBackend(page: Page): Promise<void> {
  await page.addInitScript(() => {
    class FakeEventSource extends EventTarget {
      readonly readyState = 1
      close(): void {}
    }
    Object.defineProperty(window, 'EventSource', { value: FakeEventSource })
  })
  await page.route('**/api/**', async (route) => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (request.method() !== 'GET') {
      await route.abort('blockedbyclient')
      return
    }
    let body: unknown
    if (path === '/api/setup/status') {
      body = { mode: 'unmanaged', setupEnabled: true, setupDone: true, steps: { agentos: { state: 'done' } } }
    } else if (path.endsWith('/users/me')) {
      body = { id: 'user-1', externalId: 'user-1', email: 'e2e@example.test', firstname: 'Test', lastname: 'User' }
    } else if (path.endsWith('/namespaces')) {
      body = [{ id: NAMESPACE_ID, name: 'Test namespace', role: 'ADMIN' }]
    } else if (path.endsWith(`/cases/by-parentId/${NAMESPACE_ID}/mine`)) {
      body = [CASE]
    } else if (path.endsWith(`/cases/${CASE_ID}`)) {
      body = CASE
    } else if (path.endsWith('/directory')) {
      body = { path: '', entries: [], totalEntries: 0, hasMore: false, page: 0, capability: 'READ_WRITE' }
    } else if (path.endsWith('/voice-messages/capability')) {
      body = { available: false }
    } else if (path.endsWith('/usage-configuration') || path.endsWith('/git-workspaces-configuration')) {
      body = { enabled: false }
    } else if (path.endsWith('/workspaces')) {
      body = []
    } else if (path.endsWith('/integration-types')) {
      body = []
    } else {
      await route.fulfill({ status: 404, json: {} })
      return
    }
    await route.fulfill({ json: body })
  })
}

async function fontSize(input: Locator): Promise<number> {
  return input.evaluate((el) => parseFloat(getComputedStyle(el).fontSize))
}

async function openNewCase(page: Page): Promise<Locator> {
  await page.goto(`/home?ns=${NAMESPACE_ID}`)
  const input = page.getByPlaceholder('Describe your task or ask a question…')
  await expect(input).toBeVisible()
  return input
}

async function openCase(page: Page): Promise<Locator> {
  await page.goto(`/home?ns=${NAMESPACE_ID}&case=${CASE_ID}`)
  const input = page.getByPlaceholder('Reply…')
  await expect(input).toBeEnabled()
  return input
}

test.beforeEach(async ({ page }) => {
  await mockBackend(page)
})

test.describe('mobile viewport', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true })

  test('new case composer is at least 16px, so focusing it does not zoom the page', async ({ page }) => {
    const input = await openNewCase(page)
    expect(await fontSize(input)).toBeGreaterThanOrEqual(16)
  })

  test('open case composer is at least 16px, so focusing it does not zoom the page', async ({ page }) => {
    const input = await openCase(page)
    expect(await fontSize(input)).toBeGreaterThanOrEqual(16)
  })
})

test.describe('desktop viewport', () => {
  test.use({ viewport: { width: 1200, height: 736 } })

  test('composers keep their 14px', async ({ page }) => {
    expect(await fontSize(await openNewCase(page))).toBe(14)
    expect(await fontSize(await openCase(page))).toBe(14)
  })
})
