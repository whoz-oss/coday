import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { provideNoopAnimations } from '@angular/platform-browser/animations'
import { By } from '@angular/platform-browser'
import { computed, signal } from '@angular/core'
import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { BreakpointObserver } from '@angular/cdk/layout'
import { MatSidenav } from '@angular/material/sidenav'
import { DsThemeService } from '@whoz-oss/design-system'
import { of } from 'rxjs'
import { AGENTOS_API_ORIGIN } from '../core/case-event-state.service'
import { CurrentUser } from '../core/agentos-api.service'
import { FactoryStore } from '../core/factory.store'
import { ShellState } from '../core/shell-state'
import { routes } from '../app.routes'
import { HANDSET_QUERY, ShellComponent } from './shell.component'

// Deterministic avatar: no Web Crypto in jsdom, so the initials are always shown (never a Gravatar image).
jest.mock('../core/gravatar', () => ({ gravatarUrl: jest.fn().mockResolvedValue(null) }))

const ME_URL = '/api/agentos/api/users/me'
const ada: CurrentUser = { id: 'u-1', firstname: 'Ada', lastname: 'Lovelace', email: 'ada@example.com' }

/** Outcome of `GET /me`: a user, or an HTTP error status. */
type MeOutcome = CurrentUser | { errorStatus: number }

function breakpointObserverFake(matches: boolean) {
  return {
    provide: BreakpointObserver,
    useValue: { observe: () => of({ matches, breakpoints: { [HANDSET_QUERY]: matches } }) },
  }
}

let http: HttpTestingController | undefined

/** A store double whose workstream selection really scopes the pill, as the real FactoryStore does (AC3). */
function scopedStoreDouble() {
  const selected = signal<string | null>(null)
  const totals: Record<string, number> = { 'ns-a': 1.25, 'ns-b': 4 }
  const names: Record<string, string> = { 'ns-a': 'Alpha', 'ns-b': 'Beta' }
  return {
    selected,
    store: {
      costs: computed(() => {
        const scope = selected()
        const costUsd = scope ? totals[scope]! : Object.values(totals).reduce((sum, value) => sum + value, 0)
        return { inProgress: 1, costUsd, unknownCostCount: 0, totalTokens: 100, unknownTokenCount: 0 }
      }),
      costScopeLabel: computed(() => (selected() ? names[selected()!]! : 'All workstreams')),
      usageUnavailable: signal(false),
      showDestroyed: signal(false),
      setShowDestroyed: jest.fn(),
    },
  }
}

async function createShell(
  matches: boolean,
  me: MeOutcome = ada,
  storeDouble?: object
): Promise<ComponentFixture<ShellComponent>> {
  await TestBed.configureTestingModule({
    imports: [ShellComponent],
    providers: [
      provideRouter([{ path: '**', children: [] }]),
      provideNoopAnimations(),
      provideHttpClient(),
      provideHttpClientTesting(),
      { provide: AGENTOS_API_ORIGIN, useValue: '' },
      {
        provide: DsThemeService,
        useValue: {
          theme: signal({ variant: 'industry', mode: 'system' }),
          setMode: jest.fn(),
          setVariant: jest.fn(),
        },
      },
      breakpointObserverFake(matches),
      {
        provide: FactoryStore,
        useValue: storeDouble ?? {
          costs: signal({ inProgress: 1, costUsd: 2.5, unknownCostCount: 0, totalTokens: 100, unknownTokenCount: 0 }),
          costScopeLabel: signal('Alpha'),
          usageUnavailable: signal(false),
          showDestroyed: signal(false),
          setShowDestroyed: jest.fn(),
        },
      },
    ],
  }).compileComponents()
  const fixture = TestBed.createComponent(ShellComponent)
  const request = (http = TestBed.inject(HttpTestingController)).expectOne(ME_URL)
  if ('errorStatus' in me) {
    request.flush({ message: 'nope' }, { status: me.errorStatus, statusText: 'error' })
  } else {
    request.flush(me)
  }
  fixture.detectChanges()
  await fixture.whenStable()
  fixture.detectChanges()
  return fixture
}

/** The menu panel renders in the CDK overlay (outside the shell), only once its trigger is opened. */
async function openUserMenu(fixture: ComponentFixture<ShellComponent>): Promise<void> {
  ;(fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('[data-user-menu]')!.click()
  fixture.detectChanges()
  await fixture.whenStable()
  fixture.detectChanges()
}

afterEach(() => {
  http?.verify()
  http = undefined
})

describe('Factory navigation simplification', () => {
  it('shows the scoped cost only once', async () => {
    const fixture = await createShell(false)
    const pill: HTMLElement = fixture.nativeElement.querySelector('.cost-pill')
    expect(pill.querySelector('[data-cost-scope]')?.textContent).toBe('Alpha')
    expect(pill.textContent).toContain('1 in progress')
    expect(pill.textContent?.match(/\$2\.50/g)).toHaveLength(1)
    TestBed.inject(ShellState).crumbs.set([
      { label: 'Alpha', link: '/workstreams', queryParams: { namespaceId: 'ns-a' } },
      { label: 'Run' },
    ])
    fixture.detectChanges()
    expect(fixture.nativeElement.querySelector('.crumbs a').getAttribute('href')).toBe('/workstreams?namespaceId=ns-a')
  })

  it('shows the label and total of the globally selected workstream, whatever the page (AC3)', async () => {
    const { selected, store } = scopedStoreDouble()
    const fixture = await createShell(false, ada, store)
    const pill = (): HTMLElement => fixture.nativeElement.querySelector('.cost-pill')
    expect(pill().querySelector('[data-cost-scope]')?.textContent).toBe('All workstreams')
    expect(pill().textContent).toContain('$5.25')

    selected.set('ns-a')
    fixture.detectChanges()

    expect(pill().querySelector('[data-cost-scope]')?.textContent).toBe('Alpha')
    expect(pill().textContent).toContain('$1.25')
    expect(pill().textContent).not.toContain('$5.25')
  })

  it('hints on the pill when a cost summary could not be loaded', async () => {
    const { store } = scopedStoreDouble()
    const fixture = await createShell(false, ada, store)
    const pill = (): HTMLElement => fixture.nativeElement.querySelector('.cost-pill')
    expect(pill().getAttribute('title')).toBeNull()

    store.usageUnavailable.set(true)
    fixture.detectChanges()
    expect(pill().getAttribute('title')).toBe('Cost summary unavailable for some workstreams')
  })

  it('redirects old Settings bookmarks to workflows without loading the obsolete import page', () => {
    expect(routes.find((route) => route.path === 'reglages')).toEqual({
      path: 'reglages',
      pathMatch: 'full',
      redirectTo: 'workflows',
    })
  })

  it('keeps workflow navigation and removes Settings', async () => {
    const fixture = await createShell(false)
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector('a[href="/workflows"]')).not.toBeNull()
    expect(host.querySelector('a[href="/admin"]')).not.toBeNull()
    expect(host.querySelector('a[href="/reglages"]')).toBeNull()
    expect(host.textContent).not.toContain('Settings')
  })
})

describe('responsive shell', () => {
  it.each([
    { handset: false, container: '.topbar' },
    { handset: true, container: '.rail' },
  ])('persists the destroyed toggle on handset=$handset', async ({ handset, container }) => {
    const fixture = await createShell(handset)
    const host = fixture.nativeElement as HTMLElement
    host.querySelector<HTMLButtonElement>(`${container} .destroyed-toggle button[role="switch"]`)!.click()
    expect(TestBed.inject(FactoryStore).setShowDestroyed).toHaveBeenCalledWith(true)
  })

  it('uses a closed overlay drawer opened by a menu button on handset', async () => {
    const fixture = await createShell(true)
    const host = fixture.nativeElement as HTMLElement
    const sidenav = fixture.debugElement.query(By.directive(MatSidenav)).componentInstance as MatSidenav

    expect(host.querySelector('[aria-label="Open navigation"]')).not.toBeNull()
    expect(sidenav.mode).toBe('over')
    expect(sidenav.opened).toBe(false)
    expect(host.querySelector('.rail .destroyed-toggle')).not.toBeNull()
    expect(host.querySelector('.topbar .destroyed-toggle')).toBeNull()
  })

  it('closes the drawer when a navigation entry is chosen on handset', async () => {
    const fixture = await createShell(true)
    const host = fixture.nativeElement as HTMLElement
    const sidenav = fixture.debugElement.query(By.directive(MatSidenav)).componentInstance as MatSidenav

    void sidenav.open()
    fixture.detectChanges()
    expect(sidenav.opened).toBe(true)

    host.querySelector<HTMLAnchorElement>('.rail-item')!.click()
    fixture.detectChanges()
    expect(sidenav.opened).toBe(false)
  })

  it('keeps the permanent rail and the top bar toggle on desktop', async () => {
    const fixture = await createShell(false)
    const host = fixture.nativeElement as HTMLElement
    const sidenav = fixture.debugElement.query(By.directive(MatSidenav)).componentInstance as MatSidenav

    expect(host.querySelector('[aria-label="Open navigation"]')).toBeNull()
    expect(sidenav.mode).toBe('side')
    expect(sidenav.opened).toBe(true)
    expect(host.querySelector('.topbar .destroyed-toggle')).not.toBeNull()
    expect(host.querySelector('.rail .destroyed-toggle')).toBeNull()
  })
})

describe('user menu', () => {
  function menuItems(): HTMLElement[] {
    return Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-item'))
  }
  function item(selector: string): HTMLElement {
    return document.querySelector<HTMLElement>(selector)!
  }
  function triggerAvatarText(host: HTMLElement): string {
    return host.querySelector('[data-user-menu] .avatar')?.textContent?.trim() ?? ''
  }

  it('no longer shows the hardcoded identity nor the inline theme picker', async () => {
    const fixture = await createShell(false)
    const host = fixture.nativeElement as HTMLElement
    expect(triggerAvatarText(host)).not.toBe('BV')
    expect(host.textContent).not.toContain('Benjamin Valdes')
    expect(host.querySelector('ds-theme-picker')).toBeNull()
  })

  it('shows the signed-in user on the trigger and in the menu on desktop', async () => {
    const fixture = await createShell(false)
    const host = fixture.nativeElement as HTMLElement
    expect(triggerAvatarText(host)).toBe('AL')
    expect(host.querySelector('[data-user-first-name]')?.textContent?.trim()).toBe('Ada')
    expect(host.querySelector('[data-user-menu]')?.getAttribute('aria-label')).toBe('User menu, Ada Lovelace')

    await openUserMenu(fixture)
    expect(item('[data-user-name]').textContent?.trim()).toBe('Ada Lovelace')
    expect(item('[data-user-email]').textContent?.trim()).toBe('ada@example.com')
  })

  it('keeps the avatar and hides the first name on handset', async () => {
    const fixture = await createShell(true)
    const host = fixture.nativeElement as HTMLElement
    expect(triggerAvatarText(host)).toBe('AL')
    expect(host.querySelector('[data-user-first-name]')).toBeNull()
  })

  it('falls back to the email as title when the user has no name', async () => {
    const fixture = await createShell(false, { email: 'ada@example.com' })
    const host = fixture.nativeElement as HTMLElement
    expect(triggerAvatarText(host)).toBe('A')
    expect(host.querySelector('[data-user-first-name]')).toBeNull()

    await openUserMenu(fixture)
    expect(item('[data-user-name]').textContent?.trim()).toBe('ada@example.com')
    expect(document.querySelector('[data-user-email]')).toBeNull()
  })

  it.each<MeOutcome>([{ errorStatus: 500 }, { errorStatus: 401 }, {}])(
    'shows a neutral icon, no identity and still the mode and theme items for %j',
    async (me) => {
      const fixture = await createShell(false, me)
      const host = fixture.nativeElement as HTMLElement
      expect(host.querySelector('[data-user-neutral] mat-icon')?.textContent?.trim()).toBe('person')
      expect(host.querySelector('[data-user-first-name]')).toBeNull()
      expect(host.querySelector('[data-user-menu] ds-avatar')).toBeNull()

      await openUserMenu(fixture)
      expect(document.querySelector('[data-user-identity]')).toBeNull()
      expect(menuItems()).toHaveLength(6)
      expect(document.querySelector('[data-mode="dark"]')).not.toBeNull()
      expect(document.querySelector('[data-variant="terminal"]')).not.toBeNull()
    }
  )

  it('drives DsThemeService from the menu and reflects the current state', async () => {
    const fixture = await createShell(false)
    const themes = TestBed.inject(DsThemeService) as jest.Mocked<DsThemeService>
    await openUserMenu(fixture)

    expect(item('[data-mode="system"]').getAttribute('aria-checked')).toBe('true')
    expect(item('[data-mode="light"]').getAttribute('aria-checked')).toBe('false')
    expect(item('[data-mode="dark"]').getAttribute('aria-checked')).toBe('false')
    expect(item('[data-variant="industry"]').getAttribute('aria-checked')).toBe('true')
    expect(item('[data-variant="terminal"]').getAttribute('aria-checked')).toBe('false')
    expect(item('[data-variant="whoz-oss"]').getAttribute('aria-checked')).toBe('false')

    item('[data-mode="dark"]').click()
    expect(themes.setMode).toHaveBeenCalledWith('dark')

    await openUserMenu(fixture)
    item('[data-variant="terminal"]').click()
    expect(themes.setVariant).toHaveBeenCalledWith('terminal')
  })

  it('drives DsThemeService from the menu when /me failed', async () => {
    const fixture = await createShell(false, { errorStatus: 500 })
    const themes = TestBed.inject(DsThemeService) as jest.Mocked<DsThemeService>
    await openUserMenu(fixture)

    item('[data-mode="light"]').click()
    expect(themes.setMode).toHaveBeenCalledWith('light')
  })

  it('requests /me only once', async () => {
    const fixture = await createShell(false)
    fixture.detectChanges()
    await openUserMenu(fixture)
    // createShell consumed the single expected request; the afterEach verify() fails on any other.
    http!.expectNone(ME_URL)
  })
})
