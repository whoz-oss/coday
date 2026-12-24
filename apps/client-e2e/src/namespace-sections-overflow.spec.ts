import { expect, Locator, Page, test } from '@playwright/test'

// "All at once" sidebar with many namespaces and the list expanded ("Show N more"): the sections used to share the
// height of the sidebar down to slices shorter than their header, so the names were clipped and nothing scrolled. Every
// header now keeps its full height, and the sidebar (desktop) or the drawer (mobile) scrolls instead.

const NAMESPACE_COUNT = 40
const NAMESPACES = Array.from({ length: NAMESPACE_COUNT }, (_, index) => {
  const n = String(index + 1).padStart(2, '0')
  return {
    id: `00000000-0000-4000-8000-0000000000${n}`,
    name: `Namespace ${n}`,
    role: index === 0 ? 'ADMIN' : 'MEMBER',
  }
})
const FIRST_NAMESPACE_ID = NAMESPACES[0]!.id

const DESKTOP_HEADER_MIN_HEIGHT = 32
const MOBILE_HEADER_MIN_HEIGHT = 44

/** Isolate the UI from all real APIs, including mutations and event streams, and start in "All at once", expanded. */
async function mockBackend(page: Page): Promise<void> {
  await page.addInitScript(() => {
    class FakeEventSource extends EventTarget {
      readonly readyState = 1
      close(): void {}
    }
    Object.defineProperty(window, 'EventSource', { value: FakeEventSource })
    // ALL_NAMESPACES_STORAGE_KEY and NAMESPACE_SHOW_ALL_STORAGE_KEY: "All at once" on, hidden namespaces revealed.
    localStorage.setItem('agentos.sidebar.allNamespaces', 'true')
    localStorage.setItem('agentos.sidebar.namespaces.showAll', 'true')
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
      body = NAMESPACES
    } else if (path.includes('/cases/by-parentId/')) {
      body = []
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

async function box(locator: Locator): Promise<{ x: number; y: number; width: number; height: number }> {
  const found = await locator.boundingBox()
  if (!found) throw new Error('element has no box: it is not rendered')
  return found
}

/** Every header keeps at least its floor height, and its name is fully inside its section (not clipped). */
async function expectHeadersReadable(sections: Locator, minHeight: number): Promise<void> {
  await expect(sections).toHaveCount(NAMESPACE_COUNT)
  for (let i = 0; i < NAMESPACE_COUNT; i++) {
    const section = sections.nth(i)
    const sectionBox = await box(section)
    const header = await box(section.locator('.namespace-section__header'))
    const name = await box(section.locator('.namespace-section__name'))

    expect(header.height, `header of section ${i + 1}`).toBeGreaterThanOrEqual(minHeight)
    expect(header.height, `header of section ${i + 1} within its section`).toBeLessThanOrEqual(sectionBox.height + 1)
    expect(name.y, `name of section ${i + 1} starts inside its section`).toBeGreaterThanOrEqual(sectionBox.y - 1)
    expect(name.y + name.height, `name of section ${i + 1} ends inside its section`).toBeLessThanOrEqual(
      sectionBox.y + sectionBox.height + 1
    )
  }
}

/** The headers do not fit: the end of the list, with its "Show less" line, is reached by scrolling. */
async function expectEndReachable(sections: Locator, showLess: Locator): Promise<void> {
  await sections.last().scrollIntoViewIfNeeded()
  await expect(sections.last()).toBeInViewport()
  await showLess.scrollIntoViewIfNeeded()
  await expect(showLess).toBeInViewport()
}

test.beforeEach(async ({ page }) => {
  await mockBackend(page)
})

test.describe('desktop sidebar, many namespaces expanded', () => {
  test.use({ viewport: { width: 1200, height: 800 } })

  test('keeps every section header at its full height and scrolls to the last one', async ({ page }) => {
    await page.goto(`/home?ns=${FIRST_NAMESPACE_ID}`)
    const sidebar = page.locator('agentos-shell-sidebar')
    const sections = sidebar.locator('.namespace-section')

    await expectHeadersReadable(sections, DESKTOP_HEADER_MIN_HEIGHT)
    await expectEndReachable(sections, sidebar.locator('.namespace-sections__more'))
  })
})

test.describe('mobile drawer, many namespaces expanded', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true })

  test('keeps every section header at its full height and scrolls to the last one', async ({ page }) => {
    await page.goto(`/home?ns=${FIRST_NAMESPACE_ID}`)
    await page.getByTitle('Cases', { exact: true }).tap()
    const panel = page.locator('.mobile-drawer .ds-modal-panel__panel')
    await expect(panel).toBeVisible()
    const sections = panel.locator('.namespace-section')

    await expectHeadersReadable(sections, MOBILE_HEADER_MIN_HEIGHT)
    await expectEndReachable(sections, panel.locator('.namespace-sections__more'))
  })
})
