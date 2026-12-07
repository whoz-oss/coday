import { expect, Locator, Page, test } from '@playwright/test'

// The burger drawer (below 900px) lists the cases for a finger: a full-width panel, rows and chevrons of at least
// 44px, the statuses always shown, and one always-visible "⋯" menu per row instead of the hover-only actions. The
// desktop sidebar keeps its hover actions.

const NAMESPACE_ID = '11111111-1111-4111-8111-111111111111'
const PARENT_ID = '22222222-2222-4222-8222-222222222221'
const CHILD_ID = '22222222-2222-4222-8222-222222222222'
const RUNNING_ID = '22222222-2222-4222-8222-222222222223'
const NOW = new Date().toISOString()

const PARENT = {
  id: PARENT_ID,
  namespaceId: NAMESPACE_ID,
  title: 'Quarterly planning of the data platform migration, with a deliberately very long title',
  status: 'IDLE',
  role: 'ADMIN',
  modified: NOW,
}
const CHILD = {
  id: CHILD_ID,
  namespaceId: NAMESPACE_ID,
  title: 'Child case',
  status: 'IDLE',
  role: 'ADMIN',
  parentCaseId: PARENT_ID,
  modified: NOW,
}
const RUNNING = {
  id: RUNNING_ID,
  namespaceId: NAMESPACE_ID,
  title: 'Running case',
  status: 'RUNNING',
  role: 'ADMIN',
  modified: NOW,
}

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
      body = [PARENT, CHILD, RUNNING]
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

async function size(locator: Locator): Promise<{ width: number; height: number }> {
  const box = await locator.boundingBox()
  if (!box) throw new Error('element has no box: it is not rendered')
  return { width: box.width, height: box.height }
}

async function openDrawer(page: Page): Promise<void> {
  await page.goto(`/home?ns=${NAMESPACE_ID}`)
  await page.getByTitle('Cases', { exact: true }).tap()
  await expect(page.locator('.mobile-drawer__panel')).toBeVisible()
  await expect(page.locator('.case-tree-node__row').first()).toBeVisible()
}

test.beforeEach(async ({ page }) => {
  await mockBackend(page)
})

for (const viewport of [
  { width: 360, height: 780 },
  { width: 390, height: 844 },
  { width: 768, height: 1024 },
]) {
  test.describe(`mobile drawer at ${viewport.width}px`, () => {
    test.use({ viewport, hasTouch: true })

    test('takes the full width of the screen', async ({ page }) => {
      await openDrawer(page)

      const panel = await size(page.locator('.mobile-drawer__panel'))
      expect(panel.width).toBe(viewport.width)
    })

    test('has rows and a chevron of at least 44px', async ({ page }) => {
      await openDrawer(page)

      const rows = page.locator('.case-tree-node__row')
      const count = await rows.count()
      expect(count).toBeGreaterThanOrEqual(2)
      for (let i = 0; i < count; i++) {
        expect((await size(rows.nth(i))).height).toBeGreaterThanOrEqual(44)
      }

      const toggle = await size(page.locator('.case-tree-node__toggle').first())
      expect(toggle.width).toBeGreaterThanOrEqual(44)
      expect(toggle.height).toBeGreaterThanOrEqual(44)
    })

    test('shows the status and a 44px "⋯" button on every row, without hover', async ({ page }) => {
      await openDrawer(page)

      const rows = page.locator('.case-tree-node__row')
      const count = await rows.count()
      for (let i = 0; i < count; i++) {
        const row = rows.nth(i)
        await expect(row.locator('.case-tree-node__status-label')).toBeVisible()
        const trigger = row.locator('[data-track^="CaseDrawer-menu_"]')
        await expect(trigger).toBeVisible()
        const box = await size(trigger)
        expect(box.width).toBeGreaterThanOrEqual(44)
        expect(box.height).toBeGreaterThanOrEqual(44)
      }
    })

    test('opens the menu without opening the case, with stop and delete after a separator', async ({ page }) => {
      await openDrawer(page)

      await page.locator(`[data-track="CaseDrawer-menu_${PARENT_ID}"]`).tap()

      await expect(page.getByRole('menuitem', { name: 'Delete case' })).toBeVisible()
      await expect(page.getByRole('menuitem', { name: 'Stop case' })).toBeVisible()
      const tags = await page
        .locator('.mat-mdc-menu-content')
        .evaluate((content) => Array.from(content.children).map((child) => child.tagName.toLowerCase()))
      expect(tags.slice(-3)).toEqual(['mat-divider', 'button', 'button'])
      expect(page.url()).not.toContain('case=')
    })

    test('asks before deleting, and keeps the case when cancelled', async ({ page }) => {
      await openDrawer(page)

      await page.locator(`[data-track="CaseDrawer-menu_${RUNNING_ID}"]`).tap()
      await page.getByRole('menuitem', { name: 'Delete case' }).tap()

      const dialog = page.getByRole('dialog', { name: 'Delete this case?' })
      await expect(dialog).toBeVisible()
      await dialog.getByRole('button', { name: 'Cancel' }).tap()

      await expect(dialog).toBeHidden()
      await expect(page.locator(`[data-track="CaseDrawer-menu_${RUNNING_ID}"]`)).toBeVisible()
    })

    test('closes with a 44px close button', async ({ page }) => {
      await openDrawer(page)

      const close = page.locator('.mobile-drawer__close-btn')
      const box = await size(close)
      expect(box.width).toBeGreaterThanOrEqual(44)
      expect(box.height).toBeGreaterThanOrEqual(44)

      await close.tap()

      await expect(page.locator('.mobile-drawer__panel')).toBeHidden()
    })
  })
}

test.describe('desktop sidebar', () => {
  test.use({ viewport: { width: 1200, height: 800 } })

  test('keeps the hover actions and has no "⋯" menu', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()
    await expect(page.locator('[data-track^="CaseDrawer-menu_"]')).toHaveCount(0)

    await row.hover()

    await expect(row.locator('[title="Rename case"]')).toBeVisible()
    await expect(row.locator('.case-tree-node__statuses')).toHaveCSS('opacity', '0')
  })
})
