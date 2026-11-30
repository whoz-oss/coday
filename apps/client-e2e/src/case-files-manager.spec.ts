import { randomUUID } from 'node:crypto'
import { expect, type Page, test } from '@playwright/test'

// TC-011: file manager basics of the Files drawer. Browser test with synthetic API responses (a stateful fake
// folder tree), not a real backend permission test: every non-GET request that is not one of the expected writes
// is refused, so a stray mutation could never reach a real service.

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

/** Mocks the AgentOS API of one case and its namespace over a small mutable tree. Returns the writes seen. */
async function mockApi(page: Page, caseId: string, namespaceId: string, capability: Capability) {
  const caseBase = `/api/agentos/api/cases/${caseId}`
  const namespaceBase = `/api/agentos/api/namespaces/${namespaceId}`
  const tree: FakeEntry[] = [
    { path: 'docs', directory: true },
    { path: 'docs/guide.md', directory: false },
    { path: 'docs/old', directory: true },
    { path: 'docs/old/a.md', directory: false },
    { path: 'docs/old/b.md', directory: false },
    { path: 'b.md', directory: false },
    { path: 'root.md', directory: false },
  ]
  const writes: { method: string; path: string; search: string; body: unknown }[] = []

  await page.route('**/api/agentos/**', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const json = (status: number, body: unknown) => route.fulfill({ status, json: body })

    if (url.pathname === '/api/agentos/api/git-workspaces-configuration') return json(200, { enabled: false })
    if (url.pathname === '/api/agentos/api/usage-configuration') return json(200, { enabled: false })

    const isCase = url.pathname.startsWith(caseBase)
    const isNamespace = url.pathname.startsWith(namespaceBase)
    if (!isCase && !isNamespace) return json(404, { message: 'Not provided by TC-011 mock' })
    // Only the case scope is edited by this test: the namespace one is a plain, empty, read-only listing.
    const rest = url.pathname.slice((isCase ? caseBase : namespaceBase).length)

    if (method === 'GET') {
      if (rest === '/files/directory') {
        if (isNamespace) {
          return json(200, {
            path: '',
            entries: [],
            totalEntries: 0,
            page: 0,
            pageSize: 200,
            hasMore: false,
            capability: 'READ',
          })
        }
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
      if (rest === '/folders/summary') {
        const path = url.searchParams.get('path') ?? ''
        const below = tree.filter((e) => e.path.startsWith(`${path}/`))
        return json(200, {
          path,
          files: below.filter((e) => !e.directory).length,
          directories: below.filter((e) => e.directory).length,
        })
      }
      return json(404, { message: 'Not provided by TC-011 mock' })
    }

    const expectedPost = isCase && method === 'POST' && ['/files', '/folders', '/files/move'].includes(rest)
    const expectedDelete = isCase && method === 'DELETE' && rest === '/folders'
    if (!expectedPost && !expectedDelete) {
      return json(405, { message: `Unexpected ${method} ${url.pathname} in TC-011` })
    }
    // The upload is multipart: only the JSON bodies are read.
    let body: unknown = null
    if (rest !== '/files') {
      try {
        body = request.postDataJSON()
      } catch {
        body = null
      }
    }
    writes.push({ method, path: rest, search: url.search, body })

    if (rest === '/files') {
      const dir = url.searchParams.get('path') ?? ''
      const path = dir ? `${dir}/uploaded.md` : 'uploaded.md'
      tree.push({ path, directory: false })
      return json(200, { path, filename: 'uploaded.md', size: 8, scope: 'CASE', lastModified: '2026-01-01T00:00:00Z' })
    }
    if (rest === '/folders' && method === 'POST') {
      const { path } = body as { path: string }
      if (tree.some((e) => e.path === path)) return json(409, { message: 'File already exists' })
      tree.push({ path, directory: true })
      return json(200, entryOf({ path, directory: true }))
    }
    if (rest === '/files/move') {
      const { from, to } = body as { from: string; to: string }
      if (tree.some((e) => e.path === to)) return json(409, { message: `An item with this name already exists: ${to}` })
      for (const e of tree) {
        if (e.path === from) e.path = to
        else if (e.path.startsWith(`${from}/`)) e.path = `${to}${e.path.slice(from.length)}`
      }
      return json(200, entryOf({ path: to, directory: tree.find((e) => e.path === to)?.directory ?? false }))
    }
    // DELETE /folders
    const path = url.searchParams.get('path') ?? ''
    const removed = tree.filter((e) => e.path === path || e.path.startsWith(`${path}/`))
    for (const e of removed) tree.splice(tree.indexOf(e), 1)
    return json(200, { success: true, message: `Deleted ${removed.length - 1} items` })
  })
  await page.route('**/api/setup/status', (route) =>
    route.fulfill({
      json: { mode: 'managed', setupEnabled: false, setupDone: true, steps: { agentos: { state: 'done' } } },
    })
  )
  return { writes }
}

async function openFiles(page: Page, caseId: string, namespaceId: string) {
  await page.goto(`/home?ns=${namespaceId}&case=${caseId}`)
  await page.locator('[data-track="CaseChat-openFiles"]').click()
}

/** Opens a kebab menu, then picks one item. The panel lives in the overlay, outside the section: look in the page. */
async function chooseFromMenu(page: Page, trigger: string, item: string) {
  await page.locator(`[data-track="${trigger}"]`).click()
  await page.locator(`[data-track="${item}"]`).click()
}

test('TC-011 - a writer uploads into the current folder, creates, renames and deletes', async ({ page }) => {
  const caseId = randomUUID()
  const namespaceId = randomUUID()
  const { writes } = await mockApi(page, caseId, namespaceId, 'READ_WRITE')
  await openFiles(page, caseId, namespaceId)
  const section = page.locator('[data-track="ExchangeDrawer-caseSection"]')

  // Browse into docs, then upload: the file goes to docs, not to the root.
  await section.locator('[data-track="ExchangeDrawer-folder_CASE:docs"]').click()
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:docs/guide.md"]')).toBeVisible()
  const chooser = page.waitForEvent('filechooser')
  await section.locator('ds-icon-button[icon="upload_file"] button').click()
  await (await chooser).setFiles({ name: 'uploaded.md', mimeType: 'text/markdown', buffer: Buffer.from('uploaded') })
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:docs/uploaded.md"]')).toBeVisible()
  expect(writes.find((w) => w.path === '/files')?.search).toBe('?path=docs')

  // New folder, from the section menu: the form says where it goes, and the folder shows in the list right away.
  await chooseFromMenu(page, 'ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
  await expect(page.locator('[data-track="ExchangeDrawer-nameInput"]')).toHaveAttribute(
    'placeholder',
    'New folder in docs'
  )
  await expect(page.locator('[data-track="ExchangeDrawer-nameInput"]')).toBeFocused()
  await page.locator('[data-track="ExchangeDrawer-nameInput"]').fill('drafts')
  await page.locator('[data-track="ExchangeDrawer-nameInput"]').press('Enter')
  await expect(section.locator('[data-track="ExchangeDrawer-folder_CASE:docs/drafts"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeDrawer-nameInput"]')).toHaveCount(0)
  expect(writes.find((w) => w.path === '/folders')?.body).toEqual({ path: 'docs/drafts' })

  // Rename a file: a name that already exists gives a clear error and keeps the form open.
  await chooseFromMenu(page, 'ExchangeItem-menu_CASE:docs/guide.md', 'ExchangeItem-rename_CASE:docs/guide.md')
  const input = page.locator('[data-track="ExchangeDrawer-nameInput"]')
  await expect(input).toHaveValue('guide.md')
  await input.fill('uploaded.md')
  await input.press('Enter')
  await expect(page.locator('.exchange-drawer__name-error')).toContainText('already exists')
  await expect(input).toBeVisible()
  await input.fill('handbook.md')
  await input.press('Enter')
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:docs/handbook.md"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:docs/guide.md"]')).toHaveCount(0)
  expect(writes.filter((w) => w.path === '/files/move').at(-1)?.body).toEqual({
    from: 'docs/guide.md',
    to: 'docs/handbook.md',
  })

  // Delete a non-empty folder: the dialog says how many items go, and Cancel changes nothing.
  const dialog = page.locator('[role="dialog"]')
  await chooseFromMenu(page, 'ExchangeDrawer-folderMenu_CASE:docs/old', 'ExchangeDrawer-folderDelete_CASE:docs/old')
  await expect(dialog).toContainText('Delete folder "old" and the 2 items it contains?')
  await dialog.getByRole('button', { name: 'Cancel', exact: true }).click()
  await expect(section.locator('[data-track="ExchangeDrawer-folder_CASE:docs/old"]')).toBeVisible()
  expect(writes.some((w) => w.method === 'DELETE')).toBe(false)

  await chooseFromMenu(page, 'ExchangeDrawer-folderMenu_CASE:docs/old', 'ExchangeDrawer-folderDelete_CASE:docs/old')
  await dialog.getByRole('button', { name: 'Delete', exact: true }).click()
  await expect(section.locator('[data-track="ExchangeDrawer-folder_CASE:docs/old"]')).toHaveCount(0)
  expect(writes.find((w) => w.method === 'DELETE')?.search).toBe('?path=docs%2Fold')
})

test('TC-011 - a folder is renamed from its parent and keeps its content', async ({ page }) => {
  const caseId = randomUUID()
  const namespaceId = randomUUID()
  await mockApi(page, caseId, namespaceId, 'READ_WRITE')
  await openFiles(page, caseId, namespaceId)
  const section = page.locator('[data-track="ExchangeDrawer-caseSection"]')

  await chooseFromMenu(page, 'ExchangeDrawer-folderMenu_CASE:docs', 'ExchangeDrawer-folderRename_CASE:docs')
  const input = page.locator('[data-track="ExchangeDrawer-nameInput"]')
  await input.fill('a/b')
  await input.press('Enter')
  await expect(page.locator('.exchange-drawer__name-error')).toContainText('cannot contain')
  await input.fill('papers')
  await input.press('Enter')
  await expect(section.locator('[data-track="ExchangeDrawer-folder_CASE:papers"]')).toBeVisible()
  await section.locator('[data-track="ExchangeDrawer-folder_CASE:papers"]').click()
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:papers/guide.md"]')).toBeVisible()
})

test('TC-011 - a file is dragged onto a folder, onto a crumb, and a collision moves nothing', async ({ page }) => {
  const caseId = randomUUID()
  const namespaceId = randomUUID()
  const { writes } = await mockApi(page, caseId, namespaceId, 'READ_WRITE')
  await openFiles(page, caseId, namespaceId)
  const section = page.locator('[data-track="ExchangeDrawer-caseSection"]')
  const row = (path: string) => page.locator(`.exchange-item:has([data-track="ExchangeItem-file_CASE:${path}"])`)
  const moves = () => writes.filter((w) => w.path === '/files/move')

  // Drop on a folder row: the file moves there and leaves the listing.
  await expect(row('root.md')).toHaveAttribute('draggable', 'true')
  await row('root.md').dragTo(section.locator('[data-track="ExchangeDrawer-folder_CASE:docs"]'))
  await expect(row('root.md')).toHaveCount(0)
  expect(moves().at(-1)?.body).toEqual({ from: 'root.md', to: 'docs/root.md' })

  // Drop on the root crumb: the file moves up, from a folder two levels down.
  await section.locator('[data-track="ExchangeDrawer-folder_CASE:docs"]').click()
  await section.locator('[data-track="ExchangeDrawer-folder_CASE:docs/old"]').click()
  await expect(row('docs/old/a.md')).toBeVisible()
  await row('docs/old/a.md').dragTo(section.locator('[data-track="ExchangeFolderNav-root"]'))
  await expect(row('docs/old/a.md')).toHaveCount(0)
  expect(moves().at(-1)?.body).toEqual({ from: 'docs/old/a.md', to: 'a.md' })

  // The root already holds a b.md: the server refuses, the alert says so, and the file stays where it is.
  const writesBefore = moves().length
  await row('docs/old/b.md').dragTo(section.locator('[data-track="ExchangeFolderNav-root"]'))
  await expect(page.locator('.exchange-shell__upload-error')).toContainText('already exists')
  await expect(row('docs/old/b.md')).toBeVisible()
  expect(moves()).toHaveLength(writesBefore + 1)
})

test('TC-011 - a file is moved with the "Move to…" action, without dragging', async ({ page }) => {
  const caseId = randomUUID()
  const namespaceId = randomUUID()
  const { writes } = await mockApi(page, caseId, namespaceId, 'READ_WRITE')
  await openFiles(page, caseId, namespaceId)
  const section = page.locator('[data-track="ExchangeDrawer-caseSection"]')

  await section.locator('[data-track="ExchangeDrawer-folder_CASE:docs"]').click()
  await chooseFromMenu(page, 'ExchangeItem-menu_CASE:docs/guide.md', 'ExchangeItem-move_CASE:docs/guide.md')
  const input = page.locator('[data-track="ExchangeDrawer-nameInput"]')
  await expect(page.getByText('Move guide.md to folder:')).toBeVisible()
  await expect(input).toHaveValue('docs')
  await input.fill('docs/old')
  await input.press('Enter')

  await expect(page.locator('[data-track="ExchangeItem-file_CASE:docs/guide.md"]')).toHaveCount(0)
  await expect(page.locator('[data-track="ExchangeDrawer-nameInput"]')).toHaveCount(0)
  expect(writes.filter((w) => w.path === '/files/move').at(-1)?.body).toEqual({
    from: 'docs/guide.md',
    to: 'docs/old/guide.md',
  })
})

test('TC-011 - opening an action menu does not open the folder, and the menu is reachable by keyboard', async ({
  page,
}) => {
  const caseId = randomUUID()
  const namespaceId = randomUUID()
  await mockApi(page, caseId, namespaceId, 'READ_WRITE')
  await openFiles(page, caseId, namespaceId)

  // The folder menu opens its items and leaves the listing at the root.
  await page.locator('[data-track="ExchangeDrawer-folderMenu_CASE:docs"]').click()
  await expect(page.locator('[data-track="ExchangeDrawer-folderRename_CASE:docs"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeDrawer-folderMove_CASE:docs"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeDrawer-folderDelete_CASE:docs"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:root.md"]')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(page.locator('[data-track="ExchangeDrawer-folderRename_CASE:docs"]')).toHaveCount(0)
  // Escape closes the menu only, not the Files drawer.
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:root.md"]')).toBeVisible()

  // Keyboard only: focus the trigger, open it, and reach an item.
  await page.locator('[data-track="ExchangeItem-menu_CASE:root.md"]').focus()
  await page.keyboard.press('Enter')
  const copy = page.locator('[data-track="ExchangeItem-copyPath_CASE:root.md"]')
  await expect(copy).toBeVisible()
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('Enter')
  await expect(page.locator('[data-track="ExchangeItem-copyPath_CASE:root.md"]')).toHaveCount(0)
})

test('TC-011 - a reader sees none of the file manager actions', async ({ page }) => {
  const caseId = randomUUID()
  const namespaceId = randomUUID()
  await mockApi(page, caseId, namespaceId, 'READ')
  await openFiles(page, caseId, namespaceId)
  const section = page.locator('[data-track="ExchangeDrawer-caseSection"]')

  await expect(section.locator('[data-track="ExchangeDrawer-folder_CASE:docs"]')).toBeVisible()
  await expect(section.locator('[data-track^="ExchangeDrawer-folderMenu_"]')).toHaveCount(0)
  await expect(section.locator('ds-icon-button[icon="upload_file"]')).toHaveCount(0)
  // Nothing is draggable either: a drop could not be refused any later than the drag.
  await expect(section.locator('[draggable="true"]')).toHaveCount(0)

  // The section menu offers Download all only, and a row menu Copy and Download only.
  await page.locator('[data-track="ExchangeDrawer-caseMenu"]').click()
  await expect(page.locator('[data-track="ExchangeDrawer-caseDownloadAll"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeDrawer-caseNewFolder"]')).toHaveCount(0)
  await page.keyboard.press('Escape')
  await page.locator('[data-track="ExchangeItem-menu_CASE:root.md"]').click()
  await expect(page.locator('[data-track="ExchangeItem-copyPath_CASE:root.md"]')).toBeVisible()
  await expect(page.locator('[data-track="ExchangeItem-download_CASE:root.md"]')).toBeVisible()
  await expect(page.locator('[data-track^="ExchangeItem-rename_"]')).toHaveCount(0)
  await expect(page.locator('[data-track^="ExchangeItem-move_"]')).toHaveCount(0)
  await expect(page.locator('[data-track^="ExchangeItem-delete_"]')).toHaveCount(0)
  await page.keyboard.press('Escape')

  await section.locator('[data-track="ExchangeDrawer-folder_CASE:docs"]').click()
  await expect(page.locator('[data-track="ExchangeItem-file_CASE:docs/guide.md"]')).toBeVisible()
})
