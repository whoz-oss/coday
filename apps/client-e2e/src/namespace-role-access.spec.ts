import { expect, type Page, test } from '@playwright/test'

// WZ-36659: a namespace user sees only the pages and actions their role allows. Browser test with synthetic API
// responses (the user and its role on the namespace); the server stays the authority, this only checks what the UI hides.

const NS_ID = '11111111-1111-1111-1111-111111111111'
const SKILL_ID = '22222222-2222-2222-2222-222222222222'

type Role = 'MEMBER' | 'MAINTAINER' | 'ADMIN'

const MAINTAINER_NAV = [
  'Files',
  'Auth settings',
  'Integrations',
  'Agent configs',
  'Prompts',
  'Skills',
  'Schedulers',
  'Tool invoke',
]

const LANDING: Record<Role, string> = { MEMBER: 'agent-configs', MAINTAINER: 'agent-configs', ADMIN: 'edit' }

async function mockApi(page: Page, role: Role): Promise<void> {
  const me = { id: 'me', externalId: 'me', email: 'me@example.com', isAdmin: false }
  await page.route('**/api/setup/status', (route) =>
    route.fulfill({
      json: { mode: 'managed', setupEnabled: false, setupDone: true, steps: { agentos: { state: 'done' } } },
    })
  )
  await page.route('**/api/agentos/**', (route) => {
    const path = new URL(route.request().url()).pathname.replace('/api/agentos', '')
    const json = (status: number, body: unknown) => route.fulfill({ status, json: body })

    if (path === '/api/users/me') return json(200, me)
    if (path === `/api/namespaces/${NS_ID}/members`) return json(200, [{ ...me, role }])
    if (path === `/api/namespaces/${NS_ID}`) return json(200, { id: NS_ID, name: 'Alpha' })
    if (path === `/api/agent-configs/by-parentId/${NS_ID}` || path === '/api/agent-configs/platform') {
      return json(200, [])
    }
    if (path === '/api/integration-types') return json(200, [])
    if (path === `/api/skills/${SKILL_ID}`)
      return json(200, { id: SKILL_ID, name: 'Shared skill', description: 'Platform skill' })
    return json(404, { message: 'Not provided by the role access mock' })
  })
}

const navItems = (page: Page) => page.locator('nav.settings-nav a.settings-nav__item')

for (const role of ['MEMBER', 'MAINTAINER', 'ADMIN'] as const) {
  test.describe(`namespace settings as ${role}`, () => {
    test.beforeEach(async ({ page }) => mockApi(page, role))

    test('lands on the first page the role may open', async ({ page }) => {
      await page.goto(`/${NS_ID}`)

      await expect(page).toHaveURL(new RegExp(`/${NS_ID}/${LANDING[role]}$`))
    })
  })
}

test('a Maintainer lists only the pages its role may open', async ({ page }) => {
  await mockApi(page, 'MAINTAINER')
  await page.goto(`/${NS_ID}/agent-configs`)

  await expect(navItems(page)).toHaveText(MAINTAINER_NAV)
})

test('a Member typing a hidden page in the URL lands on agent-configs', async ({ page }) => {
  await mockApi(page, 'MEMBER')
  await page.goto(`/${NS_ID}/members`)

  await expect(page).toHaveURL(new RegExp(`/${NS_ID}/agent-configs$`))
})

test('a Member gets no "New agent config" button, a Maintainer does', async ({ page }) => {
  await mockApi(page, 'MEMBER')
  await page.goto(`/${NS_ID}/agent-configs`)
  await expect(page.getByText('No agent configs available.')).toBeVisible()
  await expect(page.getByRole('button', { name: 'New agent config' })).toHaveCount(0)

  await mockApi(page, 'MAINTAINER')
  await page.goto(`/${NS_ID}/agent-configs`)
  await expect(page.getByRole('button', { name: 'New agent config' })).toBeVisible()
})

test('a Member opens a platform skill Inspect page under /admin, but not another /admin page', async ({ page }) => {
  await mockApi(page, 'MEMBER')
  await page.goto(`/admin/skills/${SKILL_ID}/inspect`)
  await expect(page).toHaveURL(new RegExp(`/admin/skills/${SKILL_ID}/inspect$`))
  await expect(page.getByText('Shared skill').first()).toBeVisible()

  await page.goto('/admin/users')
  await expect(page).toHaveURL(/\/home$/)
})
