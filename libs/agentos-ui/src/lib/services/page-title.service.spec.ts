import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { Title } from '@angular/platform-browser'
import { provideRouter, Router } from '@angular/router'
import { Case, CaseControllerService, CaseStatusEnum } from '@whoz-oss/agentos-api-client'
import { NEVER } from 'rxjs'
import { CaseStateService } from './case-state.service'
import { PageTitleService } from './page-title.service'
import { ShellContextService } from './shell-context.service'

@Component({ template: '' })
class BlankComponent {}

describe('PageTitleService', () => {
  let cases: ReturnType<typeof signal<Case[]>>
  let names: ReturnType<typeof signal<Record<string, string>>>
  let visibility: 'visible' | 'hidden'
  let router: Router
  let title: Title
  let service: PageTitleService

  function setVisibility(state: 'visible' | 'hidden'): void {
    visibility = state
    document.dispatchEvent(new Event('visibilitychange'))
  }

  async function go(url: string): Promise<void> {
    await router.navigateByUrl(url)
    TestBed.tick()
  }

  function patchCase(id: string, patch: Partial<Case>): void {
    cases.update((list) => list.map((item) => (item.id === id ? { ...item, ...patch } : item)))
    TestBed.tick()
  }

  beforeEach(() => {
    visibility = 'visible'
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => visibility })
    cases = signal<Case[]>([
      { id: 'c1', title: 'Billing', status: CaseStatusEnum.IDLE } as Case,
      { id: 'c2', title: 'Support', status: CaseStatusEnum.CREATED } as Case,
      { id: 'c3', status: CaseStatusEnum.CREATED } as Case,
    ])
    names = signal<Record<string, string>>({ a: 'Alpha' })
    TestBed.configureTestingModule({
      providers: [
        provideRouter([{ path: '**', component: BlankComponent }]),
        { provide: CaseStateService, useValue: { cases } },
        { provide: CaseControllerService, useValue: { getByIdCase: jest.fn(() => NEVER) } },
        { provide: ShellContextService, useValue: { nameOf: (id: string) => names()[id] ?? null } },
      ],
    })
    router = TestBed.inject(Router)
    title = TestBed.inject(Title)
    title.setTitle('Coday')
    service = TestBed.inject(PageTitleService)
    service.start()
    TestBed.tick()
  })

  afterEach(() => {
    delete (document as unknown as Record<string, unknown>)['visibilityState']
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  it('is the application name before any navigation', () => {
    expect(title.getTitle()).toBe('Coday')
  })

  it('follows the navigation, without leaving a stale title behind', async () => {
    await go('/home?ns=a')
    expect(title.getTitle()).toBe('Alpha – Coday')

    await go('/home?ns=a&case=c1')
    expect(title.getTitle()).toBe('Billing – Alpha – Coday')

    await go('/home?ns=a&case=c2')
    expect(title.getTitle()).toBe('Support – Alpha – Coday')

    await go('/a/edit')
    expect(title.getTitle()).toBe('Settings – Alpha – Coday')

    await go('/admin/users')
    expect(title.getTitle()).toBe('Administration – Coday')

    await go('/namespaces')
    expect(title.getTitle()).toBe('Coday')
  })

  it('shows New case for a case listed without a title', async () => {
    await go('/home?ns=a&case=c3')

    expect(title.getTitle()).toBe('New case – Alpha – Coday')
  })

  it('picks up a generated title, then a rename, without any navigation', async () => {
    await go('/home?ns=a&case=c3')

    patchCase('c3', { title: 'Generated' })
    expect(title.getTitle()).toBe('Generated – Alpha – Coday')

    patchCase('c3', { title: 'Renamed' })
    expect(title.getTitle()).toBe('Renamed – Alpha – Coday')
  })

  it('picks up the namespace name once it is known', async () => {
    await go('/b/edit')
    expect(title.getTitle()).toBe('Settings – Coday')

    names.set({ a: 'Alpha', b: 'Beta' })
    TestBed.tick()

    expect(title.getTitle()).toBe('Settings – Beta – Coday')
  })

  it('shows the live status of the open case', async () => {
    await go('/home?ns=a&case=c1')

    patchCase('c1', { status: CaseStatusEnum.RUNNING })
    expect(title.getTitle()).toBe('⏳ Billing – Alpha – Coday')

    patchCase('c1', { status: CaseStatusEnum.ERROR })
    expect(title.getTitle()).toBe('❌ Billing – Alpha – Coday')
  })

  describe('attention flag', () => {
    beforeEach(async () => {
      await go('/home?ns=a&case=c1')
      patchCase('c1', { status: CaseStatusEnum.RUNNING })
    })

    it('is shown when the case finishes while the tab is hidden, and cleared when the tab is visible again', () => {
      setVisibility('hidden')
      patchCase('c1', { status: CaseStatusEnum.IDLE })
      expect(title.getTitle()).toBe('🔵 Billing – Alpha – Coday')

      setVisibility('visible')
      TestBed.tick()
      expect(title.getTitle()).toBe('Billing – Alpha – Coday')
    })

    it('is not shown when the case finishes while the tab is visible', () => {
      patchCase('c1', { status: CaseStatusEnum.IDLE })

      expect(title.getTitle()).toBe('Billing – Alpha – Coday')
    })

    it('gives way to the error emoji when the case fails while the tab is hidden', () => {
      setVisibility('hidden')
      patchCase('c1', { status: CaseStatusEnum.ERROR })

      expect(title.getTitle()).toBe('❌ Billing – Alpha – Coday')
    })

    it('is reset when another case is opened', async () => {
      setVisibility('hidden')
      patchCase('c1', { status: CaseStatusEnum.IDLE })

      await go('/home?ns=a&case=c2')
      expect(title.getTitle()).toBe('Support – Alpha – Coday')

      await go('/home?ns=a&case=c1')
      expect(title.getTitle()).toBe('Billing – Alpha – Coday')
    })
  })

  it('starts only once', () => {
    const listen = jest.spyOn(document, 'addEventListener')

    service.start()

    expect(listen).not.toHaveBeenCalledWith('visibilitychange', expect.any(Function))
  })
})
