import { expect, Locator, Page, test } from '@playwright/test'

// The burger drawer (below 900px) lists the cases for a finger: a full-width panel, rows of at least 44px, a
// chevron with a 44px-high touch area, the statuses always shown, and one always-visible "⋯" menu per row instead
// of the hover-only actions. The desktop sidebar keeps its hover actions.
//
// Rows use the compact lead of the desktop (chevron on parents only, a glyph column, 6px per level); the chevron
// takes no room but keeps a 44px-high touch area that stays off the title.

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

async function centreY(locator: Locator): Promise<number> {
  const box = await locator.boundingBox()
  if (!box) throw new Error('element has no box: it is not rendered')
  return box.y + box.height / 2
}

async function left(locator: Locator): Promise<number> {
  const box = await locator.boundingBox()
  if (!box) throw new Error('element has no box: it is not rendered')
  return box.x
}

/** The element hit at a point of the page, as a finger tap would find it. */
async function hitClass(page: Page, x: number, y: number): Promise<string> {
  return page.evaluate(
    ([px, py]) => {
      const el = document.elementFromPoint(px, py)
      if (el?.closest('.case-tree-node__toggle')) return 'toggle'
      if (el?.closest('.case-tree-node__select')) return 'select'
      return el?.className?.toString() ?? 'none'
    },
    [x, y]
  )
}

/** Title and glyph column of every row sit on the same line (the column exists even when an idle glyph is not drawn). */
async function expectTitlesCentredOnGlyphs(rows: Locator): Promise<void> {
  const count = await rows.count()
  expect(count).toBeGreaterThanOrEqual(2)
  for (let i = 0; i < count; i++) {
    const row = rows.nth(i)
    const title = await centreY(row.locator('.case-tree-node__name'))
    const glyph = await centreY(row.locator('.case-tree-node__glyph-slot'))
    expect(Math.abs(title - glyph)).toBeLessThanOrEqual(1)
  }
}

/** A parent row (collapsed) and a leaf row at the same depth start their title at the same x. */
async function expectTitlesAligned(parentRow: Locator, leafRow: Locator): Promise<void> {
  const parent = await left(parentRow.locator('.case-tree-node__name'))
  const leaf = await left(leafRow.locator('.case-tree-node__name'))
  expect(Math.abs(parent - leaf)).toBeLessThanOrEqual(1)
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

    test('has rows of at least 44px', async ({ page }) => {
      await openDrawer(page)

      const rows = page.locator('.case-tree-node__row')
      const count = await rows.count()
      expect(count).toBeGreaterThanOrEqual(2)
      for (let i = 0; i < count; i++) {
        expect((await size(rows.nth(i))).height).toBeGreaterThanOrEqual(44)
      }
    })

    test('gives the chevron a 44 × 32px touch area that reserves no room and stays off the title', async ({ page }) => {
      await openDrawer(page)

      const row = page.locator('.case-tree-node__row', { hasText: 'Quarterly planning' })
      const toggle = row.locator('.case-tree-node__toggle')
      const box = await toggle.boundingBox()
      if (!box) throw new Error('chevron has no box: it is not rendered')
      expect(box.width).toBeLessThanOrEqual(14)
      expect(box.height).toBeGreaterThanOrEqual(44)

      const cy = box.y + box.height / 2
      expect(await hitClass(page, box.x - 7, cy)).toBe('toggle')
      expect(await hitClass(page, box.x + box.width + 11, cy)).toBe('toggle')
      expect(await hitClass(page, box.x + box.width / 2, box.y + 1)).toBe('toggle')
      expect(await hitClass(page, box.x + box.width / 2, box.y + box.height - 1)).toBe('toggle')

      const nameBox = await row.locator('.case-tree-node__name').boundingBox()
      if (!nameBox) throw new Error('title has no box: it is not rendered')
      expect(await hitClass(page, nameBox.x + 1, cy)).toBe('select')

      await toggle.tap()

      await expect(page.locator('.case-tree-node__row', { hasText: 'Child case' })).toBeVisible()
    })

    test('indents a sub-case by 6px', async ({ page }) => {
      await openDrawer(page)
      const parent = page.locator('.case-tree-node__row', { hasText: 'Quarterly planning' })

      await parent.locator('.case-tree-node__toggle').tap()

      const child = page.locator('.case-tree-node__row', { hasText: 'Child case' })
      await expect(child).toBeVisible()
      const parentX = await left(parent.locator('.case-tree-node__name'))
      const childX = await left(child.locator('.case-tree-node__name'))
      expect(Math.abs(childX - parentX - 6)).toBeLessThanOrEqual(1)
    })

    test('starts a top-level title near the edge of the row, 8px after the glyph column', async ({ page }) => {
      await openDrawer(page)
      const row = page.locator('.case-tree-node__row', { hasText: 'Running case' })

      const offset = (await left(row.locator('.case-tree-node__name'))) - (await left(row))
      expect(offset).toBeLessThanOrEqual(50)

      const glyphEnd = (await left(row.locator('.case-tree-node__glyph-slot'))) + 16
      const gap = (await left(row.locator('.case-tree-node__name'))) - glyphEnd
      expect(Math.abs(gap - 8)).toBeLessThanOrEqual(1)
    })

    test('shows a glyph column, a glyph only when not idle, and a 44px "⋯" button on every row, without hover', async ({
      page,
    }) => {
      await openDrawer(page)

      await expect(page.locator('.case-tree-node__status-label')).toHaveCount(0)
      const rows = page.locator('.case-tree-node__row')
      const count = await rows.count()
      for (let i = 0; i < count; i++) {
        const row = rows.nth(i)
        await expect(row.locator('.case-tree-node__glyph-slot')).toHaveCount(1)
        const trigger = row.locator('[data-track^="CaseDrawer-menu_"]')
        await expect(trigger).toBeVisible()
        const box = await size(trigger)
        expect(box.width).toBeGreaterThanOrEqual(44)
        expect(box.height).toBeGreaterThanOrEqual(44)
      }
      await expect(rows.filter({ hasText: 'Running case' }).locator('agentos-case-status-glyph')).toHaveCount(1)
      await expect(rows.filter({ hasText: 'Quarterly planning' }).locator('agentos-case-status-glyph')).toHaveCount(0)
    })

    test('centres the title on the status glyph', async ({ page }) => {
      await openDrawer(page)

      await expectTitlesCentredOnGlyphs(page.locator('.case-tree-node__row'))
    })

    test('aligns parent and leaf titles at the same depth', async ({ page }) => {
      await openDrawer(page)

      await expectTitlesAligned(
        page.locator('.case-tree-node__row', { hasText: 'Quarterly planning' }),
        page.locator('.case-tree-node__row', { hasText: 'Running case' })
      )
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

  test('keeps the hover actions, with no status label', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()

    await row.hover()

    await expect(row.locator('[title="Add to favorites"]')).toBeVisible()
    await expect(row.locator('[title="Delete case"]')).toBeVisible()
    await expect(row.locator('[title^="Stop case"]')).toBeVisible()
    await expect(row.locator(`[data-track="CaseDrawer-menu_${RUNNING_ID}"]`)).toBeVisible()
    await expect(row.locator('.case-tree-node__status-label')).toHaveCount(0)
  })

  test('centres the title on the status glyph', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const rows = page.locator('agentos-shell-sidebar .case-tree-node__row')
    await expect(rows.first()).toBeVisible()

    await expectTitlesCentredOnGlyphs(rows)
  })

  test('aligns parent and leaf titles at the same depth', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const rows = page.locator('agentos-shell-sidebar .case-tree-node__row')
    await expect(rows.first()).toBeVisible()

    await expectTitlesAligned(rows.filter({ hasText: 'Quarterly planning' }), rows.filter({ hasText: 'Running case' }))
  })

  test('indents a sub-case by 6px', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const rows = page.locator('agentos-shell-sidebar .case-tree-node__row')
    const parent = rows.filter({ hasText: 'Quarterly planning' })
    await expect(parent).toBeVisible()

    await parent.locator('.case-tree-node__toggle').click()

    const child = rows.filter({ hasText: 'Child case' })
    await expect(child).toBeVisible()
    const parentX = await left(parent.locator('.case-tree-node__name'))
    const childX = await left(child.locator('.case-tree-node__name'))
    expect(Math.abs(childX - parentX - 6)).toBeLessThanOrEqual(1)
  })

  test('starts a top-level title near the edge of the row', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()

    const offset = (await left(row.locator('.case-tree-node__name'))) - (await left(row))
    expect(offset).toBeLessThanOrEqual(40)
  })
})
