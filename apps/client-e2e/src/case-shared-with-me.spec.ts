import { expect, type Page, test } from '@playwright/test'

// "Shared with me" (#1888): the cases other people shared with the user, across namespaces, opened without access to
// their namespace. Browser test with synthetic API responses, not a real backend authorization test: every request
// that is not one of the expected ones is refused. The server rules (who sees which case, the creator rule, the
// isolation between users) are covered by the AgentOS specs.

const PERSONAL_NS = '22222222-2222-4222-8222-222222222222'
const WORK_NS = '33333333-3333-4333-8333-333333333333'
/** A namespace the user has no role on: only a guest's case lives there. */
const HIDDEN_NS = '55555555-5555-4555-8555-555555555555'
const SHARED_CASE = '66666666-6666-4666-8666-666666666666'
const GONE_CASE = '77777777-7777-4777-8777-777777777777'

const NAMESPACES = [
  { id: WORK_NS, name: 'Work', role: 'MEMBER', personal: false },
  { id: PERSONAL_NS, name: 'Me', role: 'ADMIN', personal: true },
]

const SHARED = {
  id: SHARED_CASE,
  namespaceId: HIDDEN_NS,
  title: 'Quarterly review',
  status: 'IDLE',
  role: 'MEMBER',
  guest: true,
  sharedBy: 'Alice Smith',
}

interface Requests {
  /** Every path the app asked of the API (without the `/api/agentos` prefix), as sent: nothing is parsed or filtered. */
  paths: string[]
  sharedListCalls: number
}

/** The requests of [requests] that carry [fragment] in their path. */
const pathsWith = (requests: Requests, fragment: string): string[] =>
  requests.paths.filter((path) => path.includes(fragment))

/** The pseudo-namespace never reaches the server as a namespace: no `/shared` path segment, whatever the route. */
const expectNoSharedNamespaceRequest = (requests: Requests): void => {
  expect(requests.paths.filter((path) => /\/shared(\/|$)/.test(path))).toEqual([])
}

/** Mocks the AgentOS API. `sharedList` is what `GET /cases/shared-with-me` answers, read at each call. */
async function mockApi(page: Page, sharedList: () => unknown[]): Promise<Requests> {
  const requests: Requests = { paths: [], sharedListCalls: 0 }
  await page.addInitScript(() => {
    class FakeEventSource extends EventTarget {
      readonly readyState = 1
      close(): void {
        // Nothing to close.
      }
    }
    Object.defineProperty(window, 'EventSource', { value: FakeEventSource })
  })
  await page.route('**/api/setup/status', (route) =>
    route.fulfill({
      json: { mode: 'managed', setupEnabled: false, setupDone: true, steps: { agentos: { state: 'done' } } },
    })
  )
  await page.route('**/api/agentos/**', async (route) => {
    const request = route.request()
    const path = new URL(request.url()).pathname.replace('/api/agentos', '')
    const json = (status: number, body: unknown) => route.fulfill({ status, json: body })
    if (request.method() !== 'GET') return json(405, { message: `Unexpected ${request.method()} ${path}` })

    requests.paths.push(path)

    // The case list of a namespace the user has no role on is refused, as the server does for a guest.
    if (path.includes(`/by-parentId/${HIDDEN_NS}`)) return json(403, { message: 'Forbidden' })

    if (path.endsWith('/users/me')) {
      return json(200, {
        id: 'user-1',
        externalId: 'user-1',
        email: 'e2e@example.test',
        firstname: 'Test',
        lastname: 'U',
      })
    }
    if (path.endsWith('/cases/shared-with-me')) {
      requests.sharedListCalls++
      return json(200, sharedList())
    }
    if (path.endsWith('/namespaces')) return json(200, NAMESPACES)
    // Only the namespaces of the user have a case list: any other (`shared` included) is refused.
    if (path.endsWith('/mine')) {
      const known = [WORK_NS, PERSONAL_NS].some((id) => path.includes(`/by-parentId/${id}/`))
      return known ? json(200, []) : json(403, { message: 'Forbidden' })
    }
    if (path.endsWith(`/cases/${SHARED_CASE}`)) return json(200, SHARED)
    if (path.endsWith(`/cases/${GONE_CASE}`)) return json(404, { message: 'Case not found' })
    // The namespace of a guest answers 404 on everything: nothing of it may be asked, see the assertions below.
    if (path.includes(`/${HIDDEN_NS}`)) return json(404, {})
    if (path.endsWith('/directory')) {
      return json(200, { path: '', entries: [], totalEntries: 0, hasMore: false, page: 0, capability: 'READ_ONLY' })
    }
    if (path.endsWith('/voice-messages/capability')) return json(200, { available: false })
    if (path.endsWith('/usage-configuration') || path.endsWith('/git-workspaces-configuration')) {
      return json(200, { enabled: false })
    }
    if (path.endsWith('/members')) {
      return json(200, [{ id: 'user-1', externalId: 'user-1', email: 'e2e@example.test', role: 'MEMBER', guest: true }])
    }
    if (path.endsWith('/workspaces') || path.endsWith('/integration-types') || path.endsWith('/agents')) {
      return json(200, [])
    }
    return json(404, {})
  })
  return requests
}

/** The namespace picker of the sidebar: its trigger opens the menu. */
async function openPicker(page: Page): Promise<void> {
  await page.locator('.shell-sidebar__ns-trigger').click()
}

test('shared with me: the entry sits under the personal namespace and above the separator', async ({ page }) => {
  await mockApi(page, () => [SHARED])
  await page.goto(`/home?ns=${PERSONAL_NS}`)

  await openPicker(page)

  const menu = page.locator('agentos-namespace-menu')
  const rows = menu.locator('.namespace-menu__row .namespace-menu__item-name, [role=separator]')
  const layout = await rows.evaluateAll((nodes) =>
    nodes.map((node) => (node.getAttribute('role') === 'separator' ? '---' : node.textContent?.trim()))
  )
  expect(layout.slice(0, 3)).toEqual(['Me', 'Shared with me', '---'])
})

test('shared with me: the entry lists the shared cases with who shared them', async ({ page }) => {
  const requests = await mockApi(page, () => [SHARED])
  await page.goto(`/home?ns=${PERSONAL_NS}`)

  await openPicker(page)
  await page.locator('agentos-namespace-menu .namespace-menu__item--shared').click()

  await expect(page).toHaveURL(/ns=shared/)
  await expect(page.locator('.shell-sidebar__ns-name')).toHaveText('Shared with me')
  const row = page.locator('.case-tree-node__row', { hasText: 'Quarterly review' })
  await expect(row).toBeVisible()
  await expect(row.locator('.case-tree-node__shared-by')).toHaveText('Shared by Alice Smith')
  // A namespace is not a place to create a case in: no new case from here.
  await expect(page.locator('button.shell-sidebar__new-case-btn')).toBeDisabled()
  await expect(page.locator('.case-shell__shared-empty')).toContainText('Pick one in the list')
  expect(requests.sharedListCalls).toBeGreaterThan(0)
  expectNoSharedNamespaceRequest(requests)
})

test('shared with me: a link to a shared case of an unseen namespace lands on it, under "Shared with me"', async ({
  page,
}) => {
  const requests = await mockApi(page, () => [SHARED])

  await page.goto(`/home?ns=${HIDDEN_NS}&case=${SHARED_CASE}`)

  await expect(page).toHaveURL(new RegExp(`ns=shared&case=${SHARED_CASE}`))
  await expect(page.locator('.shell-sidebar__ns-name')).toHaveText('Shared with me')
  await expect(page.locator('agentos-case-chat')).toBeVisible()
  await expect(page.locator('.case-chat__header-title')).toHaveText('Quarterly review')
  // Nothing of the hidden namespace is listed, whenever the namespace list answered: its case list would be refused.
  expect(pathsWith(requests, `/by-parentId/${HIDDEN_NS}`)).toEqual([])
  expectNoSharedNamespaceRequest(requests)
})

test('shared with me: a case that is gone shows the not-found message', async ({ page }) => {
  await mockApi(page, () => [])

  await page.goto(`/home?ns=shared&case=${GONE_CASE}`)

  await expect(page.locator('.case-shell__shared-empty')).toContainText(
    'This case does not exist or is no longer shared with you.'
  )
  await expect(page.locator('agentos-case-chat')).toHaveCount(0)
})

test('shared with me: a revoked share leaves the list when the window gets the focus back', async ({ page }) => {
  let shared: unknown[] = [SHARED]
  await mockApi(page, () => shared)
  await page.goto('/home?ns=shared')
  const row = page.locator('.case-tree-node__row', { hasText: 'Quarterly review' })
  await expect(row).toBeVisible()

  shared = []
  await page.evaluate(() => window.dispatchEvent(new Event('focus')))

  await expect(row).toHaveCount(0)
})
