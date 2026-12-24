import { expect, Locator, Page, test } from '@playwright/test'

// The burger drawer (below 900px) lists the cases for a finger: a full-width panel, rows of at least 44px, a
// chevron with a 44px-high touch area, the statuses always shown, and one always-visible "⋯" menu per row instead
// of the hover-only actions. The desktop sidebar keeps its hover actions.
//
// Rows carry the tree at the start (chevron hanging in the row padding, out of flow, 14px per level) and the state at
// the end (git badge, status glyph when not idle, then the actions); the chevron keeps a 44px-high touch area that
// stops at the title.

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

/**
 * The status glyph sits on the title line, after the title. Rows without a glyph (IDLE) are skipped, and at least one
 * row must have one.
 */
async function expectGlyphsAfterTitles(rows: Locator): Promise<void> {
  const count = await rows.count()
  expect(count).toBeGreaterThanOrEqual(2)
  let withGlyph = 0
  for (let i = 0; i < count; i++) {
    const row = rows.nth(i)
    const glyph = row.locator('.case-tree-node__glyph')
    if ((await glyph.count()) === 0) continue
    withGlyph++
    const name = row.locator('.case-tree-node__name')
    expect(Math.abs((await centreY(name)) - (await centreY(glyph)))).toBeLessThanOrEqual(1)
    const nameBox = await name.boundingBox()
    if (!nameBox) throw new Error('title has no box: it is not rendered')
    expect(await left(glyph)).toBeGreaterThan(nameBox.x + nameBox.width - 1)
  }
  expect(withGlyph).toBeGreaterThanOrEqual(1)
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
  await expect(page.locator('.mobile-drawer .ds-modal-panel__panel')).toBeVisible()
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

      const panel = await size(page.locator('.mobile-drawer .ds-modal-panel__panel'))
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
      // The hit area ends 4px after the 12px box, exactly where the title starts
      expect(await hitClass(page, box.x + box.width + 3, cy)).toBe('toggle')
      expect(await hitClass(page, box.x + box.width / 2, box.y + 1)).toBe('toggle')
      expect(await hitClass(page, box.x + box.width / 2, box.y + box.height - 1)).toBe('toggle')

      const nameBox = await row.locator('.case-tree-node__name').boundingBox()
      if (!nameBox) throw new Error('title has no box: it is not rendered')
      expect(await hitClass(page, nameBox.x + 1, cy)).toBe('select')

      await toggle.tap()

      await expect(page.locator('.case-tree-node__row', { hasText: 'Child case' })).toBeVisible()
    })

    test('keeps the chevron off the status glyph', async ({ page }) => {
      await openDrawer(page)

      const rows = page.locator('.case-tree-node__row')
      const count = await rows.count()
      for (let i = 0; i < count; i++) {
        const row = rows.nth(i)
        if ((await row.locator('.case-tree-node__toggle').count()) === 0) continue
        if ((await row.locator('.case-tree-node__glyph').count()) === 0) continue
        const toggle = await row.locator('.case-tree-node__toggle').boundingBox()
        if (!toggle) throw new Error('chevron has no box: it is not rendered')
        expect(await left(row.locator('.case-tree-node__glyph'))).toBeGreaterThan(toggle.x + toggle.width)
      }
    })

    test('indents a sub-case by 14px', async ({ page }) => {
      await openDrawer(page)
      const parent = page.locator('.case-tree-node__row', { hasText: 'Quarterly planning' })

      await parent.locator('.case-tree-node__toggle').tap()

      const child = page.locator('.case-tree-node__row', { hasText: 'Child case' })
      await expect(child).toBeVisible()
      const parentX = await left(parent.locator('.case-tree-node__name'))
      const childX = await left(child.locator('.case-tree-node__name'))
      expect(Math.abs(childX - parentX - 14)).toBeLessThanOrEqual(1)
    })

    test('starts a top-level title 24px into the row', async ({ page }) => {
      await openDrawer(page)
      const row = page.locator('.case-tree-node__row', { hasText: 'Running case' })

      // The row has a 1px transparent border before its 24px of padding
      const offset = (await left(row.locator('.case-tree-node__name'))) - (await left(row))
      expect(Math.abs(offset - 25)).toBeLessThanOrEqual(1)
    })

    test('shows a glyph only when not idle and a 44px "⋯" button on every row, without hover', async ({ page }) => {
      await openDrawer(page)

      await expect(page.locator('.case-tree-node__status-label')).toHaveCount(0)
      await expect(page.locator('.case-tree-node__glyph-slot')).toHaveCount(0)
      const rows = page.locator('.case-tree-node__row')
      const count = await rows.count()
      for (let i = 0; i < count; i++) {
        const row = rows.nth(i)
        const trigger = row.locator('[data-track^="CaseDrawer-menu_"]')
        await expect(trigger).toBeVisible()
        const box = await size(trigger)
        expect(box.width).toBeGreaterThanOrEqual(44)
        expect(box.height).toBeGreaterThanOrEqual(44)
      }
      const running = rows.filter({ hasText: 'Running case' })
      await expect(running.locator('.case-tree-node__glyph')).toHaveCount(1)
      await expect(running.locator('agentos-case-status-glyph')).toHaveCount(1)
      await expect(rows.filter({ hasText: 'Quarterly planning' }).locator('.case-tree-node__glyph')).toHaveCount(0)
      await expect(rows.filter({ hasText: 'Quarterly planning' }).locator('agentos-case-status-glyph')).toHaveCount(0)

      // Order at the end of the row: glyph, then the kebab
      const glyphBox = await running.locator('.case-tree-node__glyph').boundingBox()
      const kebabBox = await running.locator('[data-track^="CaseDrawer-menu_"]').boundingBox()
      if (!glyphBox || !kebabBox) throw new Error('glyph or kebab has no box: it is not rendered')
      expect(glyphBox.x + glyphBox.width).toBeLessThanOrEqual(kebabBox.x + 1)
    })

    test('puts the status glyph after the title, on its line', async ({ page }) => {
      await openDrawer(page)

      await expectGlyphsAfterTitles(page.locator('.case-tree-node__row'))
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
      // A dialog fits the small screen, and its actions are a touch target.
      const viewport = page.viewportSize()!
      const box = (await dialog.boundingBox())!
      expect(box.x).toBeGreaterThanOrEqual(0)
      expect(box.x + box.width).toBeLessThanOrEqual(viewport.width)
      expect(box.y + box.height).toBeLessThanOrEqual(viewport.height)
      const cancel = dialog.getByRole('button', { name: 'Cancel' })
      expect((await cancel.boundingBox())!.height).toBeGreaterThanOrEqual(44)
      await cancel.tap()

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

      await expect(page.locator('.mobile-drawer .ds-modal-panel__panel')).toBeHidden()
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
    // The status stays at rest and on hover, right before the actions
    await expect(row.locator('.case-tree-node__glyph')).toBeVisible()
    await expect(row.locator('.case-tree-node__status-label')).toHaveCount(0)
  })

  test('gives every row action and the inline kebab a target of at least 32 x 32px', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()

    await row.hover()

    const targets = [
      row.locator('[title="Add to favorites"]'),
      row.locator('[title="Delete case"]'),
      row.locator('[title^="Stop case"]'),
      row.locator(`[data-track="CaseDrawer-menu_${RUNNING_ID}"]`),
    ]
    for (const target of targets) {
      await expect(target).toBeVisible()
      const box = await size(target)
      expect(box.width).toBeGreaterThanOrEqual(32)
      expect(box.height).toBeGreaterThanOrEqual(32)
    }
  })

  test('draws the kebab like the star', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()

    await row.hover()

    const kebab = row.locator(`[data-track="CaseDrawer-menu_${RUNNING_ID}"]`)
    const star = row.locator('[title="Add to favorites"]')
    await expect(kebab).toBeVisible()
    const kebabBox = await size(kebab)
    const starBox = await size(star)
    expect(Math.abs(kebabBox.width - starBox.width)).toBeLessThanOrEqual(0.5)
    expect(Math.abs(kebabBox.height - starBox.height)).toBeLessThanOrEqual(0.5)
    const radius = (locator: Locator) => locator.evaluate((el) => getComputedStyle(el).borderRadius)
    expect(await radius(kebab)).toBe(await radius(star))

    await kebab.hover()
    expect(await kebab.evaluate((el) => getComputedStyle(el).transform)).toBe('none')
  })

  test('puts the status glyph after the title, on its line', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const rows = page.locator('agentos-shell-sidebar .case-tree-node__row')
    await expect(rows.first()).toBeVisible()

    await expectGlyphsAfterTitles(rows)
  })

  test('starts a depth-0 title on the group-label line', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()
    const label = page.locator('agentos-shell-sidebar .case-drawer-list__group-label').first()
    await expect(label).toBeVisible()

    const paddingLeft = await label.evaluate((el) => parseFloat(getComputedStyle(el).paddingLeft))
    const labelX = (await left(label)) + paddingLeft
    expect(Math.abs((await left(row.locator('.case-tree-node__name'))) - labelX)).toBeLessThanOrEqual(1)
  })

  test('aligns parent and leaf titles at the same depth', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const rows = page.locator('agentos-shell-sidebar .case-tree-node__row')
    await expect(rows.first()).toBeVisible()

    await expectTitlesAligned(rows.filter({ hasText: 'Quarterly planning' }), rows.filter({ hasText: 'Running case' }))
  })

  test('indents a sub-case by 14px', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const rows = page.locator('agentos-shell-sidebar .case-tree-node__row')
    const parent = rows.filter({ hasText: 'Quarterly planning' })
    await expect(parent).toBeVisible()

    await parent.locator('.case-tree-node__toggle').click()

    const child = rows.filter({ hasText: 'Child case' })
    await expect(child).toBeVisible()
    const parentX = await left(parent.locator('.case-tree-node__name'))
    const childX = await left(child.locator('.case-tree-node__name'))
    expect(Math.abs(childX - parentX - 14)).toBeLessThanOrEqual(1)
  })

  test('starts a top-level title near the edge of the row', async ({ page }) => {
    await page.goto(`/home?ns=${NAMESPACE_ID}`)
    const row = page.locator('agentos-shell-sidebar .case-tree-node__row', { hasText: 'Running case' })
    await expect(row).toBeVisible()

    const offset = (await left(row.locator('.case-tree-node__name'))) - (await left(row))
    expect(offset).toBeLessThanOrEqual(40)
  })
})
