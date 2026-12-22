import { expect, Page, test } from '@playwright/test'

// Scope contract of the skins (apps/client/src/app/styles/colors.scss): the tokens are declared on the root, so the AgentOS
// shell, the pages outside it (/welcome) and the CDK overlay container (a child of <body>) all read the palette of the
// active skin and mode. Checked on `--color-bg` for the six skin x mode combinations. The Angular Material adapter
// (libs/design-system/src/styles/_material-adapter.scss) is emitted on the root too: its `--mat-*` tokens must resolve to
// the contract tokens of the skin in the overlay container and in the shell.

interface Combination {
  variant: 'industry' | 'terminal' | 'whoz-oss'
  mode: 'light' | 'dark'
  /** `<html data-theme>`: none for Industry light. */
  dataTheme: string | null
  /** Computed `--color-bg` of the skin. */
  background: string
}

const COMBINATIONS: Combination[] = [
  { variant: 'industry', mode: 'light', dataTheme: null, background: '#f2f2f3' },
  { variant: 'industry', mode: 'dark', dataTheme: 'industry-dark', background: '#191b1d' },
  { variant: 'terminal', mode: 'light', dataTheme: 'terminal-light', background: '#f4f1e8' },
  { variant: 'terminal', mode: 'dark', dataTheme: 'terminal-dark', background: '#0b0d0a' },
  { variant: 'whoz-oss', mode: 'light', dataTheme: 'whoz-oss-light', background: '#f6f7fa' },
  { variant: 'whoz-oss', mode: 'dark', dataTheme: 'whoz-oss-dark', background: '#12141a' },
]

const NAMESPACE_ID = '00000000-0000-4000-8000-000000000001'

/** Isolate the UI from all real APIs, and store the skin and mode as a user who chose them would have. */
async function prepare(page: Page, combination: Combination): Promise<void> {
  await page.addInitScript(
    ({ variant, mode }) => {
      class FakeEventSource extends EventTarget {
        readonly readyState = 1
        close(): void {}
      }
      Object.defineProperty(window, 'EventSource', { value: FakeEventSource })
      localStorage.setItem('agentos.theme.variant', variant)
      localStorage.setItem('agentos.theme.mode', mode)
    },
    { variant: combination.variant, mode: combination.mode }
  )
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
      body = [{ id: NAMESPACE_ID, name: 'Namespace 01', role: 'ADMIN' }]
    } else if (path.includes('/cases/by-parentId/')) {
      body = []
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

/** Computed `--color-bg` of the first element matching the selector, trimmed and lower-cased. */
async function backgroundToken(page: Page, selector: string): Promise<string> {
  return page
    .locator(selector)
    .first()
    .evaluate((element) => {
      return getComputedStyle(element).getPropertyValue('--color-bg').trim().toLowerCase()
    })
}

/** Material tokens of the adapter and the contract token they must resolve to (compared as values, not as hex). */
const MATERIAL_PAIRS: ReadonlyArray<readonly [material: string, token: string]> = [
  ['--mat-sys-primary', '--color-accent'],
  ['--mat-dialog-container-color', '--color-modal-bg'],
  ['--mat-snack-bar-supporting-text-color', '--color-text'],
  ['--mat-menu-container-color', '--color-surface'],
  ['--mat-form-field-outlined-focus-outline-color', '--color-accent'],
]

/** Computed value of each Material token and of its contract token, on the first element matching the selector. */
async function materialTokens(page: Page, selector: string, pairs: ReadonlyArray<readonly [string, string]>) {
  return page
    .locator(selector)
    .first()
    .evaluate((element, names) => {
      const style = getComputedStyle(element)
      return names.map(([material, token]) => ({
        material,
        token,
        materialValue: style.getPropertyValue(material).trim().toLowerCase(),
        tokenValue: style.getPropertyValue(token).trim().toLowerCase(),
      }))
    }, pairs)
}

for (const combination of COMBINATIONS) {
  test.describe(`${combination.variant} ${combination.mode}`, () => {
    test.beforeEach(async ({ page }) => {
      await prepare(page, combination)
    })

    test('the Welcome page and the overlay container inherit the skin from the root', async ({ page }) => {
      await page.goto('/welcome?preview=fresh')
      await expect(page.locator('app-welcome')).toBeVisible()

      const html = page.locator('html')
      if (combination.dataTheme) await expect(html).toHaveAttribute('data-theme', combination.dataTheme)
      else await expect(html).not.toHaveAttribute('data-theme', /.*/)

      expect(await backgroundToken(page, 'app-welcome')).toBe(combination.background)

      // The CDK creates its container lazily, under <body>: use a probe of the same shape when it does not exist yet.
      await page.evaluate(() => {
        if (!document.querySelector('.cdk-overlay-container')) {
          const probe = document.createElement('div')
          probe.className = 'cdk-overlay-container'
          document.body.appendChild(probe)
        }
      })
      expect(await backgroundToken(page, '.cdk-overlay-container')).toBe(combination.background)

      // The Material adapter is on the root: a node of the overlay container reads the Material tokens of the skin.
      await page.evaluate(() => {
        const probe = document.createElement('div')
        probe.className = 'material-probe'
        document.querySelector('.cdk-overlay-container')?.appendChild(probe)
      })
      for (const pair of await materialTokens(page, '.cdk-overlay-container .material-probe', MATERIAL_PAIRS)) {
        expect(pair.tokenValue, `${pair.token} is defined`).not.toBe('')
        expect(pair.materialValue, `${pair.material} follows ${pair.token}`).toBe(pair.tokenValue)
      }

      // Glass snackbar (client decoration until DS 06): the container makes the Material surface transparent and the glass
      // background paints the surface, as the reference element below does.
      const snackbar = await page.evaluate(() => {
        const overlay = document.querySelector('.cdk-overlay-container')
        const container = document.createElement('div')
        container.className = 'mat-mdc-snack-bar-container'
        const surface = document.createElement('div')
        surface.className = 'mat-mdc-snackbar-surface'
        container.appendChild(surface)
        const reference = document.createElement('div')
        reference.style.background = 'var(--glass-bg)'
        overlay?.append(container, reference)
        return {
          containerColor: getComputedStyle(container).getPropertyValue('--mat-snack-bar-container-color').trim(),
          surfaceBackground: getComputedStyle(surface).backgroundColor,
          referenceBackground: getComputedStyle(reference).backgroundColor,
        }
      })
      expect(snackbar.containerColor).toBe('transparent')
      expect(snackbar.surfaceBackground).not.toBe('rgba(0, 0, 0, 0)')
      expect(snackbar.surfaceBackground).toBe(snackbar.referenceBackground)
    })

    test('the AgentOS shell reads the skin', async ({ page }) => {
      await page.goto(`/home?ns=${NAMESPACE_ID}`)
      await expect(page.locator('agentos-shell')).toBeVisible()

      expect(await backgroundToken(page, 'agentos-shell')).toBe(combination.background)

      const [dialog] = await materialTokens(page, 'agentos-shell', [
        ['--mat-dialog-container-color', '--color-modal-bg'],
      ])
      expect(dialog?.tokenValue).not.toBe('')
      expect(dialog?.materialValue).toBe(dialog?.tokenValue)
    })
  })
}
