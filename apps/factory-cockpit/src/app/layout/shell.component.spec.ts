import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { provideNoopAnimations } from '@angular/platform-browser/animations'
import { By } from '@angular/platform-browser'
import { signal } from '@angular/core'
import { BreakpointObserver } from '@angular/cdk/layout'
import { MatSidenav } from '@angular/material/sidenav'
import { of } from 'rxjs'
import { FactoryStore } from '../core/factory.store'
import { routes } from '../app.routes'
import { HANDSET_QUERY, ShellComponent } from './shell.component'

function breakpointObserverFake(matches: boolean) {
  return {
    provide: BreakpointObserver,
    useValue: { observe: () => of({ matches, breakpoints: { [HANDSET_QUERY]: matches } }) },
  }
}

async function createShell(matches: boolean): Promise<ComponentFixture<ShellComponent>> {
  await TestBed.configureTestingModule({
    imports: [ShellComponent],
    providers: [
      provideRouter([{ path: '**', children: [] }]),
      provideNoopAnimations(),
      breakpointObserverFake(matches),
      {
        provide: FactoryStore,
        useValue: {
          costs: signal({ active: 0, totalUsd: 0, workflowsUsd: 0 }),
          showDestroyed: signal(false),
          setShowDestroyed: jest.fn(),
        },
      },
    ],
  }).compileComponents()
  const fixture = TestBed.createComponent(ShellComponent)
  fixture.detectChanges()
  await fixture.whenStable()
  fixture.detectChanges()
  return fixture
}

describe('Factory navigation simplification', () => {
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
  ])(
    'persists the destroyed toggle on handset=$handset',
    async ({ handset, container }) => {
      const fixture = await createShell(handset)
      const host = fixture.nativeElement as HTMLElement
      host.querySelector<HTMLButtonElement>(`${container} .destroyed-toggle button[role="switch"]`)!.click()
      expect(TestBed.inject(FactoryStore).setShowDestroyed).toHaveBeenCalledWith(true)
    }
  )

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
