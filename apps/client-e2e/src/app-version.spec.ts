import { expect, Page, test } from '@playwright/test'

// The release version of AgentOS (GET /api/version) is shown in the desktop sidebar, under the user block when it is
// expanded and under the avatar when it is collapsed, as `v<major>.<minor>.<patch>`. When it cannot be read, the line
// says `version unknown` and nothing else changes. Below 900px the sidebar is hidden and so is the line.

const NAMESPACE_ID = '11111111-1111-4111-8111-111111111111'
const NOW = new Date().toISOString()
const CASE = {
  id: '22222222-2222-4222-8222-222222222221',
  namespaceId: NAMESPACE_ID,
  title: 'A case in the list',
  status: 'IDLE',
  role: 'ADMIN',
  modified: NOW,
}

type VersionAnswer = { status: 200; version: string | null } | { status: 500 }

/** Isolate the UI from all real APIs; `/api/version` answers what the test says. */
async function mockBackend(page: Page, answer: VersionAnswer): Promise<void> {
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
    } else if (path.endsWith('/api/version')) {
      if (answer.status === 500) {
        await route.fulfill({ status: 500, json: {} })
        return
      }
      body = { version: answer.version }
    } else if (path.endsWith('/users/me')) {
      body = { id: 'user-1', externalId: 'user-1', email: 'e2e@example.test', firstname: 'Test', lastname: 'User' }
    } else if (path.endsWith('/namespaces')) {
      body = [{ id: NAMESPACE_ID, name: 'Test namespace', role: 'ADMIN' }]
    } else if (path.endsWith(`/cases/by-parentId/${NAMESPACE_ID}/mine`)) {
      body = [CASE]
    } else if (path.endsWith('/directory')) {
      body = { path: '', entries: [], totalEntries: 0, hasMore: false, page: 0, capability: 'READ_WRITE' }
    } else if (path.endsWith('/voice-messages/capability')) {
      body = { available: false }
    } else if (path.endsWith('/usage-configuration') || path.endsWith('/git-workspaces-configuration')) {
      body = { enabled: false }
    } else if (path.endsWith('/workspaces') || path.endsWith('/integration-types')) {
      body = []
    } else {
      await route.fulfill({ status: 404, json: {} })
      return
    }
    await route.fulfill({ json: body })
  })
}

async function openHome(page: Page): Promise<void> {
  await page.goto(`/home?ns=${NAMESPACE_ID}`)
  await expect(page.locator('agentos-shell-sidebar .case-tree-node__row').first()).toBeVisible()
}

function overlaps(a: { x: number; y: number; width: number; height: number }, b: typeof a): boolean {
  return a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
}

test.describe('desktop sidebar', () => {
  test.use({ viewport: { width: 1200, height: 800 } })

  test('shows the version of AgentOS under the user block, expanded', async ({ page }) => {
    await mockBackend(page, { status: 200, version: '1.4.2' })
    await openHome(page)

    const line = page.locator('agentos-shell-sidebar agentos-app-version p')
    await expect(line).toHaveText('v1.4.2')
    await expect(line).toHaveAttribute('title', 'AgentOS 1.4.2')

    const bottom = await page.locator('agentos-shell-sidebar .shell-sidebar__bottom').boundingBox()
    const text = await line.boundingBox()
    if (!bottom || !text) throw new Error('the user block or the version line is not rendered')
    expect(text.y).toBeGreaterThanOrEqual(bottom.y + bottom.height - 1)
  })

  test('shows it centred under the avatar once the sidebar is collapsed', async ({ page }) => {
    await mockBackend(page, { status: 200, version: '1.4.2' })
    await openHome(page)
    await page.locator('agentos-shell-sidebar .shell-sidebar__bottom .shell-sidebar__collapse-btn').click()

    const line = page.locator('agentos-shell-sidebar agentos-app-version p')
    await expect(line).toHaveText('v1.4.2')
    const avatar = await page.locator('agentos-shell-sidebar .shell-sidebar__user-avatar-btn').boundingBox()
    const text = await line.boundingBox()
    if (!avatar || !text) throw new Error('the avatar or the version line is not rendered')
    expect(text.y).toBeGreaterThanOrEqual(avatar.y + avatar.height - 1)
  })

  test('cuts a workstream prerelease to v0.0.0 and keeps its full version in the tooltip', async ({ page }) => {
    await mockBackend(page, { status: 200, version: '0.0.0-workstream-forge.12' })
    await openHome(page)

    const line = page.locator('agentos-shell-sidebar agentos-app-version p')
    await expect(line).toHaveText('v0.0.0')
    await expect(line).toHaveAttribute('title', 'AgentOS 0.0.0-workstream-forge.12')
  })

  test('says version unknown when AgentOS cannot answer, and still renders the case list', async ({ page }) => {
    await mockBackend(page, { status: 500 })
    await openHome(page)

    await expect(page.locator('agentos-shell-sidebar agentos-app-version p')).toHaveText('version unknown')
    await expect(page.locator('agentos-shell-sidebar agentos-app-version p')).toHaveAttribute(
      'title',
      'AgentOS version unknown'
    )    await expect(
      page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'A case in the list' })
    ).toBeVisible()
  })

  test('overlaps neither the user button nor the case list', async ({ page }) => {
    await mockBackend(page, { status: 200, version: '1.4.2' })
    await openHome(page)
    await expect(page.locator('agentos-shell-sidebar agentos-app-version p')).toHaveText('v1.4.2')

    const text = await page.locator('agentos-shell-sidebar agentos-app-version p').boundingBox()
    const user = await page.locator('agentos-shell-sidebar .shell-sidebar__user-btn').boundingBox()
    const list = await page.locator('agentos-shell-sidebar .shell-sidebar__cases-scroll').boundingBox()
    if (!text || !user || !list) throw new Error('the version line, the user button or the list is not rendered')
    expect(overlaps(text, user)).toBe(false)
    expect(overlaps(text, list)).toBe(false)
  })
})

test.describe('small screen', () => {
  test.use({ viewport: { width: 390, height: 844 } })

  test('shows no version line: the desktop sidebar is hidden', async ({ page }) => {
    await mockBackend(page, { status: 200, version: '1.4.2' })
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    await expect(page.getByTitle('Cases', { exact: true })).toBeVisible()

    await expect(page.locator('agentos-app-version:visible')).toHaveCount(0)
  })
})
