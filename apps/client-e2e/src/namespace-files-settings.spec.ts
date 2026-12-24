import { randomUUID } from 'node:crypto'
import { expect, type Page, test } from '@playwright/test'

// TC-012: the Files page of the namespace settings (`/:namespaceId/files`), the full-page version of the namespace
// files drawer. Browser test with synthetic API responses (a stateful fake folder tree of ONE namespace), not a real
// backend permission test: every non-GET request that is not one of the expected writes is refused, so a stray
// mutation could never reach a real service.

type Capability = 'READ' | 'READ_WRITE'

interface FakeEntry {
  path: string
  directory: boolean
}

const entryOf = ({ path, directory }: FakeEntry) => ({
  path,
  name: path.split('/').pop(),
  directory,
  ...(directory ? {} : { size: 32, lastModified: '2026-01-01T00:00:00Z' }),
})

const parentOf = (path: string) => (path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : '')

/** Mocks the AgentOS API of one namespace over a small mutable tree. Returns the writes seen. */
async function mockApi(page: Page, namespaceId: string, capability: Capability) {
  const namespaceBase = `/api/agentos/api/namespaces/${namespaceId}`
  const tree: FakeEntry[] = [
    { path: 'docs', directory: true },
    { path: 'docs/guide.md', directory: false },
    { path: 'root.md', directory: false },
  ]
  const writes: { method: string; path: string; body: unknown }[] = []

  await page.route('**/api/agentos/**', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const json = (status: number, body: unknown) => route.fulfill({ status, json: body })

    // A super-admin: the settings pages are open to every role this spec needs (`capability` is mocked on its own).
    if (url.pathname === '/api/agentos/api/users/me') {
      return json(200, { id: 'me', externalId: 'me', email: 'me@example.com', isAdmin: true })
    }
    if (url.pathname === '/api/agentos/api/git-workspaces-configuration') return json(200, { enabled: false })
    if (url.pathname === '/api/agentos/api/usage-configuration') return json(200, { enabled: false })
    if (url.pathname === '/api/agentos/api/integration-types') return json(200, [])
    if (!url.pathname.startsWith(namespaceBase)) return json(404, { message: 'Not provided by TC-012 mock' })
    const rest = url.pathname.slice(namespaceBase.length)

    if (method === 'GET') {
      if (rest === '') return json(200, { id: namespaceId, name: 'Docs NS' })
      if (rest === '/files/directory') {
        const path = url.searchParams.get('path') ?? ''
        if (path !== '' && !tree.some((e) => e.directory && e.path === path)) {
          return json(404, { message: 'Unknown synthetic directory' })
        }
        const entries = tree
          .filter((e) => parentOf(e.path) === path)
          .sort((a, b) => Number(b.directory) - Number(a.directory) || a.path.localeCompare(b.path))
          .map(entryOf)
        return json(200, {
          path,
          entries,
          totalEntries: entries.length,
          page: 0,
          pageSize: 200,
          hasMore: false,
          capability,
        })
      }
      if (rest === '/files/manifest') return json(200, { capability, files: [] })
      if (rest === '/files/content') return json(200, { content: '# Guide\n\nHello', etag: 'e1' })
      return json(404, { message: 'Not provided by TC-012 mock' })
    }

    if (!(method === 'POST' && rest === '/folders')) {
      return json(405, { message: `Unexpected ${method} ${url.pathname} in TC-012` })
    }
    const body = request.postDataJSON() as { path: string }
    writes.push({ method, path: rest, body })
    if (tree.some((e) => e.path === body.path)) return json(409, { message: 'File already exists' })
    tree.push({ path: body.path, directory: true })
    return json(200, entryOf({ path: body.path, directory: true }))
  })
  await page.route('**/api/setup/status', (route) =>
    route.fulfill({
      json: { mode: 'managed', setupEnabled: false, setupDone: true, steps: { agentos: { state: 'done' } } },
    })
  )
  return { writes }
}

test('TC-012 - a writer reaches the Files page from the settings, creates a folder and reads a file next to the list', async ({
  page,
}) => {
  const namespaceId = randomUUID()
  const { writes } = await mockApi(page, namespaceId, 'READ_WRITE')
  await page.goto(`/${namespaceId}/edit`)

  const link = page.getByRole('link', { name: 'Files', exact: true })
  await link.click()
  await expect(page).toHaveURL(new RegExp(`/${namespaceId}/files$`))
  await expect(link).toHaveAttribute('aria-current', 'page')

  // The namespace tree on the page, with no case section and no drawer header.
  const section = page.locator('[data-track="ExchangeDrawer-namespaceSection"]')
  await expect(section).toBeVisible()
  await expect(page.locator('[data-track="ExchangeDrawer-caseSection"]')).toHaveCount(0)
  await expect(page.locator('.ds-side-panel__header')).toHaveCount(0)

  // New folder, from the section menu: it shows in the list right away.
  await page.locator('[data-track="ExchangeDrawer-namespaceMenu"]').click()
  await page.locator('[data-track="ExchangeDrawer-namespaceNewFolder"]').click()
  const input = page.locator('[data-track="ExchangeDrawer-nameInput"]')
  await input.fill('drafts')
  await input.press('Enter')
  await expect(section.locator('[data-track="ExchangeDrawer-folder_NAMESPACE:drafts"]')).toBeVisible()
  expect(writes.find((w) => w.path === '/folders')?.body).toEqual({ path: 'drafts' })

  // Open a file: the viewer shows next to the list, which stays in place (split view).
  await section.locator('[data-track="ExchangeDrawer-folder_NAMESPACE:docs"]').click()
  await page.locator('[data-track="ExchangeItem-file_NAMESPACE:docs/guide.md"]').click()
  await expect(page.locator('agentos-exchange-content-viewer')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeItem-file_NAMESPACE:docs/guide.md"]')).toBeVisible()
  await expect(page.locator('.exchange-content-viewer__markdown')).toContainText('Hello')

  // The viewer's back button closes the preview pane, not the list.
  await page.locator('.exchange-content-viewer__header button[title="Back to files"]').click()
  await expect(page.locator('agentos-exchange-content-viewer')).toHaveCount(0)
  await expect(page.locator('[data-track="ExchangeItem-file_NAMESPACE:docs/guide.md"]')).toBeVisible()
})

test('TC-012 - a reader sees the Files page without any write action', async ({ page }) => {
  const namespaceId = randomUUID()
  await mockApi(page, namespaceId, 'READ')
  await page.goto(`/${namespaceId}/files`)

  const section = page.locator('[data-track="ExchangeDrawer-namespaceSection"]')
  await expect(section.locator('[data-track="ExchangeDrawer-folder_NAMESPACE:docs"]')).toBeVisible()
  await expect(section.locator('.exchange-drawer__readonly-badge')).toHaveText('read-only')
  await expect(section.locator('ds-icon-button[icon="upload_file"]')).toHaveCount(0)
  await expect(section.locator('[data-track^="ExchangeDrawer-folderMenu_"]')).toHaveCount(0)
  await expect(section.locator('[draggable="true"]')).toHaveCount(0)
})
