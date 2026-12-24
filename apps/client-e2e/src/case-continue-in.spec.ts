import { expect, type Page, test } from '@playwright/test'

// "Continue in a new case…" (#1887, #2021): from the case menu, a case ADMIN continues the conversation in a new case,
// in the namespace of the case or in another one. Browser test
// with synthetic API responses, not a real backend authorization test: every request that is not one of the expected
// ones is refused, so a stray mutation could never reach a real service. The server rules (authorization, transcript,
// idempotence) are covered by the AgentOS specs.

const SOURCE_NS = '11111111-1111-4111-8111-111111111111'
const PERSONAL_NS = '22222222-2222-4222-8222-222222222222'
const OTHER_NS = '33333333-3333-4333-8333-333333333333'
const SOURCE_CASE = '44444444-4444-4444-8444-444444444444'
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

const CASE = { id: SOURCE_CASE, namespaceId: SOURCE_NS, title: 'Billing migration', status: 'IDLE', role: 'ADMIN' }

/** The namespaces of the user: the source (listed first, it is the case namespace), another one, and the personal one. */
const NAMESPACES = [
  { id: SOURCE_NS, name: 'Finance', role: 'ADMIN', personal: false },
  { id: OTHER_NS, name: 'Alpha', role: 'MEMBER', personal: false },
  { id: PERSONAL_NS, name: 'Me', role: 'ADMIN', personal: true },
]

interface ContinueCall {
  path: string
  body: { targetNamespaceId: string; caseId: string; includeFiles: boolean }
}

/** The people of the target namespace, as the share panel lists them when the new case offers to be shared. */
const OTHER_NS_MEMBERS = [
  { id: 'user-1', externalId: 'user-1', email: 'e2e@example.test', firstname: 'Test', lastname: 'U', role: 'ADMIN' },
  { id: 'user-2', externalId: 'user-2', email: 'bob@example.test', firstname: 'Bob', lastname: 'B', role: 'MEMBER' },
]

/**
 * Mocks the AgentOS API. `continueAnswer` decides what the continue endpoint answers; the calls it received are
 * returned, so that the test can check what the dialog sent. The case the server created (when it answered 200) can then
 * be opened in its namespace, and every other mutation is refused and listed in `mutations`.
 */
async function mockApi(
  page: Page,
  continueAnswer: (call: ContinueCall, attempt: number) => { status: number; body: unknown } | 'abort'
): Promise<{ calls: ContinueCall[]; mutations: string[] }> {
  const calls: ContinueCall[] = []
  const mutations: string[] = []
  /** The case the continue endpoint created, once it answered 200: the user is its ADMIN. */
  let created: { id: string; namespaceId: string; title: string; status: string; role: string } | null = null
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
    const method = request.method()
    const json = (status: number, body: unknown) => route.fulfill({ status, json: body })

    if (method === 'POST' && path === `/api/cases/${SOURCE_CASE}/continue`) {
      const call = { path, body: request.postDataJSON() as ContinueCall['body'] }
      calls.push(call)
      const answer = continueAnswer(call, calls.length)
      // A network failure: the browser gets no answer at all (status 0).
      if (answer === 'abort') return route.abort('failed')
      if (answer.status === 200) {
        const body = answer.body as { id: string; namespaceId: string }
        created = { ...body, title: 'Continued: Billing migration', status: 'IDLE', role: 'ADMIN' }
      }
      return json(answer.status, answer.body)
    }
    if (method !== 'GET') {
      mutations.push(`${method} ${path}`)
      return json(405, { message: `Unexpected ${method} ${path}` })
    }

    if (path.endsWith('/users/me')) {
      return json(200, {
        id: 'user-1',
        externalId: 'user-1',
        email: 'e2e@example.test',
        firstname: 'Test',
        lastname: 'U',
      })
    }
    if (path.endsWith('/namespaces')) return json(200, NAMESPACES)
    if (path.endsWith(`/cases/by-parentId/${SOURCE_NS}/mine`)) {
      return json(200, created && created.namespaceId === SOURCE_NS ? [CASE, created] : [CASE])
    }
    if (created && path.endsWith(`/cases/by-parentId/${created.namespaceId}/mine`)) return json(200, [created])
    if (path.endsWith('/mine')) return json(200, [])
    if (path.endsWith(`/cases/${SOURCE_CASE}`)) return json(200, CASE)
    if (created && path.endsWith(`/cases/${created.id}`)) return json(200, created)
    if (created && path.endsWith(`/cases/${created.id}/members`)) return json(200, OTHER_NS_MEMBERS.slice(0, 1))
    if (path.endsWith(`/namespaces/${OTHER_NS}/members`)) return json(200, OTHER_NS_MEMBERS)
    if (path.endsWith('/directory')) {
      return json(200, { path: '', entries: [], totalEntries: 0, hasMore: false, page: 0, capability: 'READ_WRITE' })
    }
    if (path.endsWith('/voice-messages/capability')) return json(200, { available: false })
    if (path.endsWith('/usage-configuration') || path.endsWith('/git-workspaces-configuration')) {
      return json(200, { enabled: false })
    }
    if (path.endsWith('/workspaces') || path.endsWith('/integration-types') || path.endsWith('/members')) {
      return json(200, [])
    }
    return json(404, {})
  })
  return { calls, mutations }
}

/** The overflow menu of the case header: the one of the sidebar rows is not the one of the open case. */
async function openCaseMenu(page: Page): Promise<void> {
  await page.locator('.case-chat__header ds-kebab-menu button').click()
}

async function openDialog(page: Page): Promise<void> {
  await page.goto(`/home?ns=${SOURCE_NS}&case=${SOURCE_CASE}`)
  await openCaseMenu(page)
  await page.getByRole('menuitem', { name: 'Continue in a new case…' }).click()
}

const DIALOG_NAME = 'Continue in a new case'

/** The dialog starts on the namespace of the case: a test that goes elsewhere picks the target explicitly. */
async function pickNamespace(page: Page, namespaceId: string): Promise<void> {
  await page.getByRole('dialog', { name: DIALOG_NAME }).locator('select').selectOption(namespaceId)
}

test('continue in: the dialog lists the case namespace first, then the personal one, and opens the new case', async ({
  page,
}) => {
  const { calls } = await mockApi(page, (call) => ({
    status: 200,
    body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId, title: 'Continued: Billing migration' },
  }))
  await openDialog(page)

  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })
  await expect(dialog).toBeVisible()
  // The namespace of the case comes first and is preselected, then the personal one, then the others.
  const options = await dialog.locator('select option').allTextContents()
  expect(options.map((option) => option.trim())).toEqual(['Finance (this namespace)', 'Me (personal)', 'Alpha'])
  await expect(dialog.locator('select')).toHaveValue(SOURCE_NS)
  await expect(dialog).toContainText('Start a fresh conversation that picks up where this one left off.')
  await expect(dialog).toContainText('Only the messages are carried over, not the tool calls.')
  // No warning about admins on the namespace of the case.
  await expect(dialog).not.toContainText('Admins of')
  // The files are copied unless the user says otherwise.
  await expect(dialog.getByLabel('Copy the case files')).toBeChecked()

  await dialog.locator('select').selectOption(OTHER_NS)
  await expect(dialog).toContainText('Admins of Alpha will be able to see it.')
  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  // The request names the chosen namespace and carries the id of the case to create: the URL follows it.
  await expect.poll(() => calls.length).toBe(1)
  expect(calls[0]!.body.targetNamespaceId).toBe(OTHER_NS)
  expect(calls[0]!.body.caseId).toMatch(UUID)
  expect(calls[0]!.body.includeFiles).toBe(true)
  await expect(page).toHaveURL(new RegExp(`ns=${OTHER_NS}&case=${calls[0]!.body.caseId}`))
  await expect(dialog).toHaveCount(0)
})

test('continue in: continuing in the same namespace creates a new case there, and still offers to share it', async ({
  page,
}) => {
  const { calls, mutations } = await mockApi(page, (call) => ({
    status: 200,
    body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId },
  }))
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })

  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  await expect.poll(() => calls.length).toBe(1)
  expect(calls[0]!.body.targetNamespaceId).toBe(SOURCE_NS)
  await expect(page).toHaveURL(new RegExp(`ns=${SOURCE_NS}&case=${calls[0]!.body.caseId}`))
  await expect(dialog).toHaveCount(0)
  // The new case is in the list of the namespace, next to the source.
  await expect(page.getByText('Continued: Billing migration').first()).toBeVisible()
  await expect(page.locator('agentos-share-offer-banner')).toContainText('Share this case with people in Finance?')
  expect(mutations).toEqual([])
})

test('continue in: a new case that the server puts in a project opens in that project', async ({ page }) => {
  const PROJECT_ID = '55555555-5555-4555-8555-555555555555'
  const { calls } = await mockApi(page, (call) => ({
    status: 200,
    body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId, projectId: PROJECT_ID },
  }))
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })

  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  await expect.poll(() => calls.length).toBe(1)
  expect(calls[0]!.body.targetNamespaceId).toBe(SOURCE_NS)
  await expect(page).toHaveURL(new RegExp(`ns=${SOURCE_NS}&project=${PROJECT_ID}&case=${calls[0]!.body.caseId}`))
})

test('continue in: unchecking the box continues without the files', async ({ page }) => {
  const { calls } = await mockApi(page, (call) => ({
    status: 200,
    body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId },
  }))
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })
  await pickNamespace(page, PERSONAL_NS)

  await dialog.getByLabel('Copy the case files').uncheck()
  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  await expect.poll(() => calls.length).toBe(1)
  expect(calls[0]!.body.includeFiles).toBe(false)
  await expect(page).toHaveURL(new RegExp(`ns=${PERSONAL_NS}&case=${calls[0]!.body.caseId}`))
})

test('continue in: files over the limit show the message of the server, create nothing, and can be retried without them', async ({
  page,
}) => {
  const message = 'The files of this case total 80 MB, above the 50 MB limit. Continue without copying the files.'
  const { calls } = await mockApi(page, (call) =>
    call.body.includeFiles
      ? { status: 422, body: { message } }
      : { status: 200, body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId } }
  )
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })
  await pickNamespace(page, PERSONAL_NS)

  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  await expect(dialog.getByRole('alert')).toContainText(message)
  await expect(page).toHaveURL(new RegExp(`ns=${SOURCE_NS}&case=${SOURCE_CASE}`))
  await expect(dialog).toBeVisible()

  // Unchecking the box is another request: another case id, without the files.
  await dialog.getByLabel('Copy the case files').uncheck()
  await expect(dialog.getByRole('alert')).toHaveCount(0)
  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()
  await expect.poll(() => calls.length).toBe(2)
  expect(calls[1]!.body.includeFiles).toBe(false)
  expect(calls[1]!.body.caseId).not.toBe(calls[0]!.body.caseId)
  await expect(page).toHaveURL(new RegExp(`ns=${PERSONAL_NS}&case=${calls[1]!.body.caseId}`))
})

test('continue in: after an answer of the server the retry asks for a new case, never for the id the server refused', async ({
  page,
}) => {
  const { calls } = await mockApi(page, (call, attempt) =>
    attempt === 1
      ? { status: 500, body: { message: 'Namespace not found: nope' } }
      : { status: 200, body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId } }
  )
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })
  await pickNamespace(page, PERSONAL_NS)

  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  await expect(dialog.getByRole('alert')).toContainText('The case could not be created')
  await expect(page).toHaveURL(new RegExp(`ns=${SOURCE_NS}&case=${SOURCE_CASE}`))
  await expect(dialog).toBeVisible()

  // The server answered: it created nothing, or deleted what it had created. The old id could only be refused as
  // already used, so the retry carries another one.
  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()
  await expect.poll(() => calls.length).toBe(2)
  expect(calls[1]!.body.caseId).not.toBe(calls[0]!.body.caseId)
  await expect(page).toHaveURL(new RegExp(`ns=${PERSONAL_NS}&case=${calls[1]!.body.caseId}`))
})

test('continue in: after a network failure the retry asks for the same case, which the server may already have created', async ({
  page,
}) => {
  const { calls } = await mockApi(page, (call, attempt) =>
    attempt === 1 ? 'abort' : { status: 200, body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId } }
  )
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })
  await pickNamespace(page, PERSONAL_NS)

  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()

  await expect(dialog.getByRole('alert')).toContainText('The case could not be created')
  await expect(dialog).toBeVisible()

  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()
  await expect.poll(() => calls.length).toBe(2)
  expect(calls[1]!.body.caseId).toBe(calls[0]!.body.caseId)
  await expect(page).toHaveURL(new RegExp(`ns=${PERSONAL_NS}&case=${calls[0]!.body.caseId}`))
})

test('continue in: cancelling creates nothing', async ({ page }) => {
  const { calls } = await mockApi(page, () => ({ status: 500, body: {} }))
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })

  await dialog.getByRole('button', { name: 'Cancel' }).click()

  await expect(dialog).toHaveCount(0)
  expect(calls).toHaveLength(0)
  await expect(page).toHaveURL(new RegExp(`ns=${SOURCE_NS}&case=${SOURCE_CASE}`))
})

// The offer to share the new case (#1902): right after "Continue in a new case…", a banner offers to share it with the people of the
// target namespace. It is held in memory by the page, so it is shown once and never after a reload.

const SHARE_QUESTION = 'Share this case with people in Alpha?'

/** Continues the source case in Alpha (a namespace the user is a plain member of) and waits for the new case. */
async function continueInAlpha(page: Page, calls: ContinueCall[]): Promise<void> {
  await openDialog(page)
  const dialog = page.getByRole('dialog', { name: DIALOG_NAME })
  await dialog.locator('select').selectOption(OTHER_NS)
  await dialog.getByRole('button', { name: 'Continue', exact: true }).click()
  await expect.poll(() => calls.length).toBe(1)
  await expect(page).toHaveURL(new RegExp(`ns=${OTHER_NS}&case=${calls[0]!.body.caseId}`))
}

const continuedOk = (call: ContinueCall) => ({
  status: 200,
  body: { id: call.body.caseId, namespaceId: call.body.targetNamespaceId },
})

test('continue in: the new case offers to share it with the people of the target namespace', async ({ page }) => {
  const { calls, mutations } = await mockApi(page, continuedOk)
  await continueInAlpha(page, calls)
  const banner = page.locator('agentos-share-offer-banner')
  const panel = page.locator('agentos-case-members')

  await expect(banner).toContainText(SHARE_QUESTION)
  await expect(panel).toHaveCount(0)

  await banner.getByRole('button', { name: 'Share...' }).click()

  // The share panel of the new case opens, with the people of the target namespace to pick from, and the banner is gone.
  await expect(panel.getByRole('heading', { name: 'Participants' })).toBeVisible()
  await expect(banner).toHaveCount(0)

  await panel.getByRole('button', { name: 'Cancel', exact: true }).click()
  await expect(panel).toHaveCount(0)
  await expect(banner).toHaveCount(0)
  expect(mutations).toEqual([])
})

test('continue in: Not now closes the banner and changes nothing', async ({ page }) => {
  const { calls, mutations } = await mockApi(page, continuedOk)
  await continueInAlpha(page, calls)
  const banner = page.locator('agentos-share-offer-banner')
  await expect(banner).toContainText(SHARE_QUESTION)
  const url = page.url()

  await banner.getByRole('button', { name: 'Not now' }).click()

  await expect(banner).toHaveCount(0)
  await expect(page.locator('agentos-case-members')).toHaveCount(0)
  expect(page.url()).toBe(url)
  // Nothing was written: no request other than the reads the page makes.
  expect(mutations).toEqual([])
  expect(calls).toHaveLength(1)
})

test('continue in: the banner is not shown again after a reload', async ({ page }) => {
  const { calls } = await mockApi(page, continuedOk)
  await continueInAlpha(page, calls)
  await expect(page.locator('agentos-share-offer-banner')).toContainText(SHARE_QUESTION)

  await page.reload()

  await expect(page).toHaveURL(new RegExp(`ns=${OTHER_NS}&case=${calls[0]!.body.caseId}`))
  await expect(page.locator('.case-chat__header')).toBeVisible()
  await expect(page.locator('agentos-share-offer-banner')).toHaveCount(0)
})

test('continue in: a case opened directly never shows the banner', async ({ page }) => {
  await mockApi(page, continuedOk)

  await page.goto(`/home?ns=${SOURCE_NS}&case=${SOURCE_CASE}`)

  await expect(page.locator('.case-chat__header')).toBeVisible()
  await expect(page.locator('agentos-share-offer-banner')).toHaveCount(0)
})
