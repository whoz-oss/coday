import { fakeAsync, TestBed, tick } from '@angular/core/testing'
import { ActivatedRoute } from '@angular/router'
import { By } from '@angular/platform-browser'
import {
  ExchangeControllerService,
  ExchangeFileEntryScopeEnum,
  PROJECT_SCOPE,
  ProjectExchangeApiService,
} from '@whoz-oss/agentos-api-client'
import { BehaviorSubject, of, Subject, throwError } from 'rxjs'
import { CaseWorkspaceService } from '../../services/case-workspace.service'
import { ExchangeArchiveApiService } from '../../services/exchange-archive-api.service'
import { MAX_VIEWABLE_SIZE } from '../../services/exchange-content.utils'
import { ProjectStateService } from '../../services/project-state.service'
import {
  ExchangeStateService,
  MANIFEST_ERROR_COOLDOWN_MS,
  MANIFEST_TIMEOUT_COOLDOWN_MS,
  MANIFEST_TIMEOUT_MS,
} from '../../services/exchange-state.service'
import { ExchangeShellComponent, FILTER_REFRESH_INTERVAL_MS as POLL_MS } from './exchange-shell.component'
import { ExchangeDrawerComponent } from '../exchange-drawer/exchange-drawer.component'

const CASE = ExchangeFileEntryScopeEnum.CASE
const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE
const file = (path: string, size = 10) => ({
  path,
  filename: path.split('/').pop()!,
  size,
  scope: CASE,
  lastModified: '',
})
const listing = { path: '', entries: [], totalEntries: 0, page: 0, pageSize: 100, hasMore: false, capability: 'READ' }

describe('ExchangeShellComponent filters', () => {
  const originalCreate = URL.createObjectURL
  const originalRevoke = URL.revokeObjectURL

  function mockObjectUrls() {
    const create = jest.fn().mockReturnValue('blob:preview')
    const revoke = jest.fn()
    URL.createObjectURL = create
    URL.revokeObjectURL = revoke
    return { create, revoke }
  }

  function restoreObjectUrls() {
    URL.createObjectURL = originalCreate
    URL.revokeObjectURL = originalRevoke
  }

  function setup() {
    const route = new BehaviorSubject<Record<string, string>>({ ns: 'ns-1', case: 'c-1' })
    const api = {
      browseCaseFilesExchange: jest.fn().mockReturnValue(of(listing)),
      browseNamespaceFilesExchange: jest.fn().mockReturnValue(of(listing)),
      getCaseFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getNamespaceFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getCaseFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body' })),
      getNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body' })),
    }
    TestBed.configureTestingModule({
      imports: [ExchangeShellComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { queryParams: route } },
        { provide: ExchangeControllerService, useValue: api },
        { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
      ],
    })
    const fixture = TestBed.createComponent(ExchangeShellComponent)
    // Both hosts render the shell with the drawer open; tests that close it set the input themselves.
    fixture.componentRef.setInput('active', true)
    fixture.detectChanges()
    const shell = fixture.componentInstance
    const state = TestBed.inject(ExchangeStateService)
    return { fixture, shell, state, api, route }
  }

  it('reveals the namespace filter after an external file is reported by the existing refresh', () => {
    const { fixture, api, state } = setup()
    const host = fixture.nativeElement as HTMLElement
    const namespaceInput = () => host.querySelector('[data-track="ExchangeDrawer-namespaceFilterInput"]')
    expect(namespaceInput()).toBeNull()
    api.browseNamespaceFilesExchange.mockReturnValue(
      of({ ...listing, totalEntries: 1, entries: [{ path: 'new.txt', name: 'new.txt', directory: false }] })
    )
    state.refreshNamespace()
    fixture.detectChanges()
    expect(namespaceInput()).not.toBeNull()
    fixture.destroy()
  })

  it('shows both sections and owns the case state until destruction', () => {
    const { fixture, state, api } = setup()
    const clear = jest.spyOn(state, 'clear')
    const host = fixture.nativeElement as HTMLElement
    expect(api.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', '', 0, undefined, 'NAME')
    expect(api.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
    expect(host.querySelector('[data-track="ExchangeDrawer-caseSection"]')).not.toBeNull()
    expect(host.querySelector('[data-track="ExchangeDrawer-namespaceSection"]')).not.toBeNull()
    fixture.destroy()
    expect(clear).toHaveBeenCalledTimes(1)
  })

  it('relays the sort of the drawer to the state, which reloads the listing in that order', () => {
    const { fixture, state, api } = setup()
    api.browseCaseFilesExchange.mockReturnValue(
      of({ ...listing, totalEntries: 1, entries: [{ path: 'a.txt', name: 'a.txt', directory: false }] })
    )
    state.refreshCase()
    fixture.detectChanges()
    const setSort = jest.spyOn(state, 'setSort')

    fixture.debugElement
      .query(By.directive(ExchangeDrawerComponent))
      .componentInstance.sortChanged.emit({ scope: CASE, sort: 'MODIFIED' })

    expect(setSort).toHaveBeenCalledWith(CASE, 'MODIFIED')
    expect(api.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', '', 0, undefined, 'MODIFIED')
    fixture.destroy()
  })

  it('clears its case state once when leaving the case route', () => {
    const { fixture, state, route } = setup()
    const clear = jest.spyOn(state, 'clear')
    route.next({ ns: 'ns-1' })
    expect(clear).toHaveBeenCalledTimes(1)
    fixture.destroy()
    expect(clear).toHaveBeenCalledTimes(1)
  })

  it('relays normal namespace row selection in home mode, including unchecking', () => {
    const { fixture, state, api, route } = setup()
    route.next({ ns: 'ns-1' })
    api.browseNamespaceFilesExchange.mockReturnValue(
      of({
        ...listing,
        totalEntries: 1,
        entries: [{ path: 'docs/readme.md', name: 'readme.md', directory: false, size: 1 }],
      })
    )
    state.initializeForNamespace('ns-1')
    fixture.componentRef.setInput('selectable', true)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    const toggle = jest.fn()
    fixture.componentInstance.referenceToggled.subscribe(toggle)
    const ref = { scope: NAMESPACE, path: 'docs/readme.md' }
    const checkbox = host.querySelector<HTMLInputElement>('input[aria-label="Select readme.md"]')!
    checkbox.click()
    expect(toggle).toHaveBeenLastCalledWith({ ref, referenced: true })
    expect(checkbox.checked).toBe(false)
    fixture.componentRef.setInput('referenced', [ref])
    fixture.detectChanges()
    expect(checkbox.checked).toBe(true)
    expect(host.querySelector('.exchange-drawer__selection-bar')?.textContent).toContain('1 in message')
    checkbox.click()
    expect(toggle).toHaveBeenLastCalledWith({ ref, referenced: false })
    fixture.destroy()
  })

  it('keeps namespace-only state and relays checked filtered files in the home composer', fakeAsync(() => {
    const { fixture, state, api, route } = setup()
    route.next({ ns: 'ns-1' })
    api.browseNamespaceFilesExchange.mockReturnValue(
      of({ ...listing, totalEntries: 1, entries: [{ path: 'docs', name: 'docs', directory: true }] })
    )
    state.initializeForNamespace('ns-1')
    api.getNamespaceFilesManifestExchange.mockReturnValue(of({ files: [file('docs/guide.md')] }))
    fixture.componentRef.setInput('active', true)
    fixture.componentRef.setInput('selectable', true)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector('[data-track="ExchangeDrawer-caseSection"]')).toBeNull()
    const input = host.querySelector<HTMLInputElement>('[data-track="ExchangeDrawer-namespaceFilterInput"]')!
    input.value = 'guide'
    input.dispatchEvent(new Event('input'))
    tick(150)
    fixture.detectChanges()
    const event = jest.fn()
    fixture.componentInstance.referenceToggled.subscribe(event)
    const checkbox = host.querySelector<HTMLInputElement>('input[aria-label="Select guide.md"]')!
    checkbox.click()
    expect(event).toHaveBeenCalledWith({ ref: { scope: NAMESPACE, path: 'docs/guide.md' }, referenced: true })
    fixture.componentRef.setInput('referenced', [{ scope: NAMESPACE, path: 'docs/guide.md' }])
    fixture.detectChanges()
    expect(checkbox.checked).toBe(true)
    fixture.destroy()
    expect(state.namespaceStatus()).toBe('ready')
  }))

  it.each([CASE, NAMESPACE])(
    'allows a slow %s access revalidation to complete across successive polls',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const oldListing = {
        ...listing,
        capability: 'READ_WRITE',
        totalEntries: 1,
        entries: [{ path: 'old.txt', name: 'old.txt', directory: false }],
      }
      browse.mockReturnValue(of(oldListing))
      if (scope === CASE) state.refreshCase()
      else state.refreshNamespace()
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
        .mockReturnValue(of({ files: [file('new.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      const count = scope === CASE ? state.caseFileCount : state.namespaceFileCount
      const write = scope === CASE ? state.canWriteCase : state.canWriteNamespace
      const otherCount = scope === CASE ? state.namespaceFileCount : state.caseFileCount
      expect(count()).toBe(1)
      expect(write()).toBe(true)
      tick(POLL_MS)
      fixture.detectChanges()
      expect(count()).toBe(0)
      expect(write()).toBe(false)
      expect(state.fileCount()).toBe(otherCount())
      const pending = new Subject<typeof oldListing>()
      browse.mockReturnValue(pending)
      tick(POLL_MS)
      fixture.detectChanges()
      const calls = browse.mock.calls.length
      expect(pending.observed).toBe(true)
      for (let i = 0; i < 3; i++) {
        tick(POLL_MS)
        fixture.detectChanges()
      }
      expect(browse).toHaveBeenCalledTimes(calls)
      expect(pending.observed).toBe(true)
      expect(count()).toBe(0)
      pending.next({ ...oldListing, entries: [{ path: 'new.txt', name: 'new.txt', directory: false }] })
      pending.complete()
      fixture.detectChanges()
      expect(count()).toBe(1)
      expect(write()).toBe(true)
      expect(state.fileCount()).toBe(1 + otherCount())
      expect((scope === CASE ? state.caseFiles() : state.namespaceFiles())[0]?.name).toBe('new.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'does not unmask %s on an obsolete successful browse after a renewed manifest denial',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const pending = new Subject<typeof listing>()
      get
        .mockReturnValueOnce(of({ files: [] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
        .mockReturnValueOnce(of({ files: [] }))
        .mockReturnValueOnce(throwError(() => ({ status: 403 })))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'x' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      browse.mockReturnValue(pending)
      tick(POLL_MS)
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      pending.next({ ...listing, capability: 'READ_WRITE', totalEntries: 1 })
      pending.complete()
      fixture.detectChanges()
      expect(scope === CASE ? state.caseBrowseUnavailable() : state.namespaceBrowseUnavailable()).toBe(true)
      expect(scope === CASE ? state.caseFileCount() : state.namespaceFileCount()).toBe(0)
      expect(scope === CASE ? state.canWriteCase() : state.canWriteNamespace()).toBe(false)
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'does not expose a stale %s recovery after changing context',
    fakeAsync((scope) => {
      const { fixture, shell, state, api, route } = setup()
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const pending = new Subject<typeof listing>()
      get
        .mockReturnValueOnce(of({ files: [] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
        .mockReturnValue(of({ files: [] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'x' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      browse.mockReturnValueOnce(pending).mockReturnValue(of({ ...listing, totalEntries: 2 }))
      tick(POLL_MS)
      fixture.detectChanges()
      route.next({ ns: 'ns-2', case: 'c-2' })
      fixture.detectChanges()
      pending.next({ ...listing, capability: 'READ_WRITE', totalEntries: 99 })
      pending.complete()
      fixture.detectChanges()
      expect(scope === CASE ? state.caseFileCount() : state.namespaceFileCount()).toBe(2)
      expect(scope === CASE ? state.canWriteCase() : state.canWriteNamespace()).toBe(false)
      fixture.destroy()
    })
  )

  it('does not expose the old case listing when namespace changes with the same case id', fakeAsync(() => {
    const { fixture, state, api, route } = setup()
    const pending = new Subject<typeof listing>()
    api.browseCaseFilesExchange.mockReturnValue(of({ ...listing, capability: 'READ_WRITE', totalEntries: 7 }))
    state.refreshCase()
    expect(state.caseFileCount()).toBe(7)
    api.browseCaseFilesExchange.mockReturnValue(pending)
    route.next({ ns: 'ns-2', case: 'c-1' })
    fixture.detectChanges()
    expect(state.caseFileCount()).toBe(0)
    expect(state.canWriteCase()).toBe(false)
    pending.next({ ...listing, totalEntries: 2 })
    fixture.detectChanges()
    expect(state.caseFileCount()).toBe(2)
    fixture.destroy()
  }))

  it.each([CASE, NAMESPACE])(
    'does not clear shared %s counts or rights for a manifest network error',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      browse.mockReturnValue(of({ ...listing, capability: 'READ_WRITE', totalEntries: 4 }))
      if (scope === CASE) state.refreshCase()
      else state.refreshNamespace()
      get.mockReturnValueOnce(of({ files: [] })).mockReturnValueOnce(throwError(() => ({ status: 500 })))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'x' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      expect(scope === CASE ? state.caseBrowseUnavailable() : state.namespaceBrowseUnavailable()).toBe(false)
      expect(scope === CASE ? state.caseFileCount() : state.namespaceFileCount()).toBe(4)
      expect(scope === CASE ? state.canWriteCase() : state.canWriteNamespace()).toBe(true)
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'times out blocked %s scans, throttles repeated invalidations, and recovers in a new context',
    fakeAsync((scope) => {
      const { fixture, shell, state, api, route } = setup()
      const stuck = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(stuck).mockReturnValue(of({ files: [file('fresh.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      for (let i = 0; i < 5; i++) {
        state.invalidateSearchManifest(scope)
        fixture.detectChanges()
        tick(2000)
      }
      route.next({ ns: 'ns-2', case: 'c-2' })
      fixture.detectChanges()
      tick(MANIFEST_TIMEOUT_MS - 5 * 2000)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(1)
      expect(stuck.observed).toBe(false)
      stuck.next({ files: [file('stale.txt')] })
      tick(MANIFEST_TIMEOUT_COOLDOWN_MS - 1)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(1)
      tick(1)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      expect(get).toHaveBeenLastCalledWith(scope === CASE ? 'c-2' : 'ns-2')
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      expect(result()?.[0]?.path).toBe('fresh.txt')
      stuck.next({ files: [file('stale.txt')] })
      expect(result()?.[0]?.path).toBe('fresh.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'recovers an active %s search after a timeout without an invalidation',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const stuck = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(stuck).mockReturnValue(of({ files: [file('recovered.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(MANIFEST_TIMEOUT_MS)
      fixture.detectChanges()
      const status = scope === CASE ? shell['caseManifestStatus'] : shell['namespaceManifestStatus']
      // A poll at the timeout boundary may already queue the throttled retry; the error stays on screen meanwhile.
      expect(status()).toBe('error')
      tick(MANIFEST_TIMEOUT_COOLDOWN_MS - 1)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(1)
      tick(1)
      fixture.detectChanges()
      expect(get.mock.calls.length).toBeGreaterThanOrEqual(2)
      expect(get.mock.calls.length).toBeLessThanOrEqual(3)
      expect(status()).toBe('ready')
      stuck.next({ files: [file('late.txt')] })
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      expect(result()?.[0]?.path).toBe('recovered.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'hides old %s listing and actions on 404 and reloads it after access returns',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      browse.mockReturnValue(
        of({
          ...listing,
          capability: 'READ_WRITE',
          entries: [{ path: 'old.txt', name: 'old.txt', directory: false }],
          totalEntries: 1,
        })
      )
      if (scope === CASE) TestBed.inject(ExchangeStateService).refreshCase()
      else TestBed.inject(ExchangeStateService).refreshNamespace()
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
        .mockReturnValue(of({ files: [file('new.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      const host = fixture.nativeElement as HTMLElement
      const section = host.querySelector(
        `[data-track="ExchangeDrawer-${scope === CASE ? 'case' : 'namespace'}Section"]`
      )!
      expect(section.textContent).not.toContain('old.txt')
      expect(section.querySelector('agentos-exchange-file-list')).toBeNull()
      expect(section.querySelector('ds-icon-button[icon="upload_file"]')).toBeNull()
      expect(section.querySelector('[data-track$="Menu"]')).toBeNull()
      browse.mockReturnValue(
        of({
          ...listing,
          capability: 'READ',
          entries: [{ path: 'new.txt', name: 'new.txt', directory: false }],
          totalEntries: 1,
        })
      )
      tick(POLL_MS)
      fixture.detectChanges()
      shell['onFilterChanged']({ scope, query: '' })
      fixture.detectChanges()
      expect(section.textContent).toContain('new.txt')
      expect(section.textContent).not.toContain('old.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'keeps %s hidden if the manifest succeeds but browse revalidation fails',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status: 403 })))
        .mockReturnValue(of({ files: [file('new.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      browse.mockReturnValue(throwError(() => ({ status: 500 })))
      tick(POLL_MS)
      fixture.detectChanges()
      expect(scope === CASE ? shell['caseBrowseUnavailable']() : shell['namespaceBrowseUnavailable']()).toBe(true)
      shell['onFilterChanged']({ scope, query: '' })
      fixture.detectChanges()
      shell['onFileSelected']({ scope, path: 'old.txt' })
      expect(shell['selectedFile']()).toBeNull()
      browse.mockReturnValue(
        of({ ...listing, entries: [{ path: 'new.txt', name: 'new.txt', directory: false }], totalEntries: 1 })
      )
      shell['onRetry']()
      fixture.detectChanges()
      expect(scope === CASE ? shell['caseBrowseUnavailable']() : shell['namespaceBrowseUnavailable']()).toBe(false)
      expect((fixture.nativeElement as HTMLElement).textContent).toContain('new.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'retains a recovery control after %s browse returns 404 and resumes polling',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
        .mockReturnValue(of({ files: [file('new.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      browse.mockReturnValue(throwError(() => ({ status: 404 })))
      tick(POLL_MS)
      fixture.detectChanges()
      const host = fixture.nativeElement as HTMLElement
      const section = host.querySelector(
        `[data-track="ExchangeDrawer-${scope === CASE ? 'case' : 'namespace'}Section"]`
      )
      expect(section?.querySelector('[role=alert] button')).not.toBeNull()
      expect(section?.textContent).not.toContain('old.txt')
      browse.mockReturnValue(
        of({ ...listing, entries: [{ path: 'new.txt', name: 'new.txt', directory: false }], totalEntries: 1 })
      )
      tick(POLL_MS)
      fixture.detectChanges()
      expect(scope === CASE ? shell['caseBrowseUnavailable']() : shell['namespaceBrowseUnavailable']()).toBe(false)
      fixture.destroy()
    })
  )

  it('polls both visible active filters for external additions and deletions without reloading browse pages', fakeAsync(() => {
    const { fixture, shell, api } = setup()
    let caseFiles = [file('case/old.txt')]
    let namespaceFiles = [file('shared/old.txt')]
    api.getCaseFilesManifestExchange.mockImplementation(() => of({ files: caseFiles }))
    api.getNamespaceFilesManifestExchange.mockImplementation(() => of({ files: namespaceFiles }))
    fixture.componentRef.setInput('active', true)
    shell['onFilterChanged']({ scope: CASE, query: 'txt' })
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'txt' })
    fixture.detectChanges()
    const caseBrowseCalls = api.browseCaseFilesExchange.mock.calls.length
    const namespaceBrowseCalls = api.browseNamespaceFilesExchange.mock.calls.length
    caseFiles = [file('case/new.txt')]
    namespaceFiles = [file('shared/new.txt')]
    tick(POLL_MS - 1)
    expect(api.getCaseFilesManifestExchange).toHaveBeenCalledTimes(1)
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    tick(1)
    fixture.detectChanges()
    expect(shell['caseManifest']()?.map((item) => item.path)).toEqual(['case/new.txt'])
    expect(shell['namespaceManifest']()?.map((item) => item.path)).toEqual(['shared/new.txt'])
    expect(api.browseCaseFilesExchange).toHaveBeenCalledTimes(caseBrowseCalls)
    expect(api.browseNamespaceFilesExchange).toHaveBeenCalledTimes(namespaceBrowseCalls)
    fixture.destroy()
  }))

  it.each([CASE, NAMESPACE])(
    'does not overlap slow %s polls and retries after a network error',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(pending)
        .mockReturnValueOnce(throwError(() => new Error('network')))
        .mockReturnValue(of({ files: [file('new.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      expect(result()?.[0]?.path).toBe('old.txt')
      // The next poll falls while the slow scan is still under its deadline: it must be skipped.
      tick(POLL_MS)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      pending.next({ files: [file('changed.txt')] })
      tick(POLL_MS)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      pending.complete()
      fixture.detectChanges()
      expect(result()?.[0]?.path).toBe('changed.txt')
      tick(POLL_MS)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(3)
      tick(POLL_MS)
      fixture.detectChanges()
      expect(result()?.[0]?.path).toBe('new.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'rejects an obsolete %s scan after immediate invalidation',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(pending)
        .mockReturnValue(of({ files: [file('fresh.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      expect(pending.observed).toBe(true)
      if (scope === CASE) state.refreshCase()
      else state.refreshNamespace()
      pending.next({ files: [file('stale.txt')] })
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      pending.complete()
      fixture.detectChanges()
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      expect(result()?.[0]?.path).toBe('fresh.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'ignores an old %s poll after context changes before the effect runs',
    fakeAsync((scope) => {
      const { fixture, shell, api, route } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get
        .mockReturnValueOnce(of({ files: [file('old.txt')] }))
        .mockReturnValueOnce(pending)
        .mockReturnValue(of({ files: [file('fresh.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      route.next({ ns: 'ns-2', case: 'c-2' })
      pending.next({ files: [file('stale.txt')] })
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      pending.complete()
      fixture.detectChanges()
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      expect(result()?.[0]?.path).toBe('fresh.txt')
      fixture.destroy()
    })
  )

  it('stops polling on clear, close, revoked access, context change and destruction', fakeAsync(() => {
    const { fixture, shell, api, route } = setup()
    fixture.componentRef.setInput('active', true)
    shell['onFilterChanged']({ scope: CASE, query: 'x' })
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'x' })
    fixture.detectChanges()
    shell['onFilterChanged']({ scope: CASE, query: '' })
    fixture.detectChanges()
    tick(POLL_MS)
    fixture.detectChanges()
    expect(api.getCaseFilesManifestExchange).toHaveBeenCalledTimes(1)
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(2)
    fixture.componentRef.setInput('active', false)
    fixture.detectChanges()
    tick(3 * POLL_MS)
    fixture.detectChanges()
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(2)
    fixture.componentRef.setInput('active', true)
    fixture.detectChanges()
    route.next({})
    tick(POLL_MS)
    fixture.detectChanges()
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(2)
    route.next({ ns: 'ns-2', case: 'c-2' })
    fixture.detectChanges()
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenLastCalledWith('ns-2')
    api.browseNamespaceFilesExchange.mockReturnValue(throwError(() => ({ status: 403 })))
    TestBed.inject(ExchangeStateService).refreshNamespace()
    fixture.detectChanges()
    const calls = api.getNamespaceFilesManifestExchange.mock.calls.length
    tick(2 * POLL_MS)
    fixture.detectChanges()
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(calls)
    fixture.destroy()
    tick(2 * POLL_MS)
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(calls)
  }))

  it.each([CASE, NAMESPACE])(
    'coalesces repeated invalidations during a blocked %s scan',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(pending).mockReturnValue(of({ files: [file('fresh.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      for (let i = 0; i < 10; i++) {
        state.invalidateSearchManifest(scope)
        fixture.detectChanges()
        tick(1000)
      }
      expect(get).toHaveBeenCalledTimes(1)
      pending.next({ files: [file('stale.txt')] })
      pending.complete()
      fixture.detectChanges()
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      expect(get).toHaveBeenCalledTimes(2)
      expect(result()?.[0]?.path).toBe('fresh.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'does not launch a queued %s scan after destruction',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(pending).mockReturnValue(of({ files: [] }))
      shell['onFilterChanged']({ scope, query: 'x' })
      fixture.detectChanges()
      state.invalidateSearchManifest(scope)
      fixture.detectChanges()
      fixture.destroy()
      pending.next({ files: [] })
      pending.complete()
      tick(6000)
      expect(get).toHaveBeenCalledTimes(1)
    })
  )

  it.each([CASE, NAMESPACE])(
    'drops queued %s work when the search is cleared before the scan completes',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(pending).mockReturnValue(of({ files: [] }))
      shell['onFilterChanged']({ scope, query: 'x' })
      fixture.detectChanges()
      state.invalidateSearchManifest(scope)
      fixture.detectChanges()
      shell['onFilterChanged']({ scope, query: '' })
      fixture.detectChanges()
      pending.next({ files: [] })
      pending.complete()
      expect(get).toHaveBeenCalledTimes(1)
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'retains the other scope preview on a polled %s access failure',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const other = scope === CASE ? NAMESPACE : CASE
      const otherGet = other === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(of({ files: [] })).mockReturnValueOnce(throwError(() => ({ status: 403 })))
      otherGet.mockReturnValue(of({ files: [file('other.txt')] }))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'x' })
      shell['onFilterChanged']({ scope: other, query: 'other' })
      fixture.detectChanges()
      shell['onFileSelected']({ scope: other, path: 'other.txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      expect(shell['selectedContent']()).toBe('body')
      expect(shell['selectedFile']()?.scope).toBe(other)
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'ignores a late content response after a polled %s access failure',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const getContent = scope === CASE ? api.getCaseFileContentExchange : api.getNamespaceFileContentExchange
      const content = new Subject<{ content: string }>()
      get
        .mockReturnValueOnce(of({ files: [file('private.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
      getContent.mockReturnValue(content)
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'private' })
      fixture.detectChanges()
      shell['onFileSelected']({ scope, path: 'private.txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      content.next({ content: 'late private content' })
      expect(shell['selectedContent']()).toBeNull()
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'closes only the affected preview on a polled %s access failure',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      const other = scope === CASE ? NAMESPACE : CASE
      get
        .mockReturnValueOnce(of({ files: [file('private.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status: 404 })))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope, query: 'private' })
      fixture.detectChanges()
      shell['onFileSelected']({ scope, path: 'private.txt' })
      fixture.detectChanges()
      expect(shell['selectedContent']()).toBe('body')
      tick(POLL_MS)
      fixture.detectChanges()
      expect(shell['selectedFile']()).toBeNull()
      expect(shell['selectedContent']()).toBeNull()
      shell['onFileSelected']({ scope, path: 'private.txt' })
      expect(shell['selectedFile']()).toBeNull()
      shell['onFileSelected']({ scope: other, path: 'other.txt' })
      expect(shell['selectedFile']()?.scope).toBe(other)
      fixture.destroy()
    })
  )

  it.each([403, 404, 500, 0])(
    'handles polled manifest status %i without misclassifying network errors',
    fakeAsync((status) => {
      const { fixture, shell, api } = setup()
      api.getCaseFilesManifestExchange
        .mockReturnValueOnce(of({ files: [file('private.txt')] }))
        .mockReturnValueOnce(throwError(() => ({ status })))
      fixture.componentRef.setInput('active', true)
      shell['onFilterChanged']({ scope: CASE, query: 'private' })
      fixture.detectChanges()
      shell['onFileSelected']({ scope: CASE, path: 'private.txt' })
      fixture.detectChanges()
      tick(POLL_MS)
      fixture.detectChanges()
      expect(shell['selectedContent']()).toBe(status === 403 || status === 404 ? null : 'body')
      fixture.destroy()
    })
  )

  it('loads only active scopes, caches independently and retries errors', fakeAsync(() => {
    const { fixture, shell, state, api } = setup()
    expect(api.getCaseFilesManifestExchange).not.toHaveBeenCalled()
    expect(api.getNamespaceFilesManifestExchange).not.toHaveBeenCalled()
    api.getCaseFilesManifestExchange
      .mockReturnValueOnce(throwError(() => new Error('network')))
      .mockReturnValue(of({ files: [file('deep/a.md')] }))
    shell['onFilterChanged']({ scope: CASE, query: 'a' })
    fixture.detectChanges()
    expect(shell['caseManifestStatus']()).toBe('error')
    shell['onFilterRetry'](CASE)
    fixture.detectChanges()
    tick(MANIFEST_ERROR_COOLDOWN_MS)
    fixture.detectChanges()
    expect(shell['caseManifestStatus']()).toBe('ready')
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'shared' })
    fixture.detectChanges()
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    state.refreshCase()
    fixture.detectChanges()
    expect(api.getCaseFilesManifestExchange).toHaveBeenCalledTimes(3)
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    shell['onFilterChanged']({ scope: CASE, query: '' })
    fixture.detectChanges()
    expect(shell['caseManifestStatus']()).toBe('idle')
    expect(shell['namespaceManifestStatus']()).toBe('ready')
    fixture.destroy()
  }))

  it('ignores old case responses even before the new effect runs and keeps namespace data', () => {
    const { fixture, shell, api, route } = setup()
    const old = new Subject<{ files: ReturnType<typeof file>[] }>()
    const current = new Subject<{ files: ReturnType<typeof file>[] }>()
    api.getCaseFilesManifestExchange.mockImplementation((id: string) => (id === 'c-1' ? old : current))
    api.getNamespaceFilesManifestExchange.mockReturnValue(of({ files: [file('shared.md')] }))
    shell['onFilterChanged']({ scope: CASE, query: 'md' })
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'md' })
    fixture.detectChanges()
    route.next({ ns: 'ns-1', case: 'c-2' })
    old.next({ files: [file('old.md')] })
    expect(shell['caseManifest']()).toBeNull()
    fixture.detectChanges()
    old.complete()
    current.next({ files: [file('new.md')] })
    fixture.detectChanges()
    expect(shell['caseManifest']()?.map((item) => item.path)).toEqual(['new.md'])
    expect(shell['namespaceManifest']()?.map((item) => item.path)).toEqual(['shared.md'])
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
  })

  it('keeps the new case results when the old case answers last', () => {
    const { fixture, shell, api, route } = setup()
    const old = new Subject<{ files: ReturnType<typeof file>[] }>()
    const current = new Subject<{ files: ReturnType<typeof file>[] }>()
    api.getCaseFilesManifestExchange.mockImplementation((id: string) => (id === 'c-1' ? old : current))
    shell['onFilterChanged']({ scope: CASE, query: 'private' })
    fixture.detectChanges()
    route.next({ ns: 'ns-1', case: 'c-2' })
    fixture.detectChanges()
    old.next({ files: [file('private-a.txt')] })
    old.complete()
    current.next({ files: [file('private-b.txt')] })
    fixture.detectChanges()
    old.next({ files: [file('private-a.txt')] })
    fixture.detectChanges()
    expect(shell['caseManifest']()?.map((item) => item.path)).toEqual(['private-b.txt'])
    expect((fixture.nativeElement as HTMLElement).textContent).not.toContain('private-a.txt')
    fixture.destroy()
  })

  it.each([CASE, NAMESPACE])(
    'keeps %s results while an event refresh is in flight',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(of({ files: [file('old.txt')] })).mockReturnValueOnce(pending)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      if (scope === CASE) state.refreshCase()
      else state.refreshNamespace()
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      const result = scope === CASE ? shell['caseManifest'] : shell['namespaceManifest']
      const status = scope === CASE ? shell['caseManifestStatus'] : shell['namespaceManifestStatus']
      expect(status()).toBe('ready')
      expect(result()?.[0]?.path).toBe('old.txt')
      pending.next({ files: [file('new.txt')] })
      pending.complete()
      fixture.detectChanges()
      expect(result()?.[0]?.path).toBe('new.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'keeps the %s error and Retry in place while a poll retries',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      if (scope === NAMESPACE) {
        const entries = [{ path: 'root.txt', name: 'root.txt', directory: false }]
        api.browseNamespaceFilesExchange.mockReturnValue(of({ ...listing, entries, totalEntries: 1 }))
        state.refreshNamespace()
        fixture.detectChanges()
      }
      const retry = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(throwError(() => ({ status: 500 }))).mockReturnValueOnce(retry)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      const host = fixture.nativeElement as HTMLElement
      const section = `[data-track="ExchangeDrawer-${scope === CASE ? 'case' : 'namespace'}Section"]`
      const alert = () => host.querySelector(`${section} [role=alert]`)
      const shown = alert()
      expect(shown?.querySelector('button')).not.toBeNull()
      tick(POLL_MS)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      expect(scope === CASE ? shell['caseManifestStatus']() : shell['namespaceManifestStatus']()).toBe('error')
      expect(alert()).toBe(shown)
      retry.next({ files: [file('found.txt')] })
      retry.complete()
      fixture.detectChanges()
      expect(alert()).toBeNull()
      expect((scope === CASE ? shell['caseManifest'] : shell['namespaceManifest'])()?.[0]?.path).toBe('found.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'does not fetch the %s manifest while the drawer is closed',
    fakeAsync((scope) => {
      const { fixture, shell, state, api } = setup()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(of({ files: [file('old.txt')] })).mockReturnValue(of({ files: [file('new.txt')] }))
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      fixture.componentRef.setInput('active', false)
      fixture.detectChanges()
      for (let i = 0; i < 3; i++) {
        if (scope === CASE) state.refreshCase()
        else state.refreshNamespace()
        fixture.detectChanges()
      }
      tick(2 * POLL_MS)
      expect(get).toHaveBeenCalledTimes(1)
      fixture.componentRef.setInput('active', true)
      fixture.detectChanges()
      expect(get).toHaveBeenCalledTimes(2)
      expect((scope === CASE ? shell['caseManifest'] : shell['namespaceManifest'])()?.[0]?.path).toBe('new.txt')
      fixture.destroy()
    })
  )

  it.each([CASE, NAMESPACE])(
    'waits for a slow %s scan that answers before the deadline',
    fakeAsync((scope) => {
      const { fixture, shell, api } = setup()
      const slow = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(slow)
      shell['onFilterChanged']({ scope, query: 'txt' })
      fixture.detectChanges()
      tick(20000)
      slow.next({ files: [file('large.txt')] })
      slow.complete()
      fixture.detectChanges()
      expect(scope === CASE ? shell['caseManifestStatus']() : shell['namespaceManifestStatus']()).toBe('ready')
      expect((scope === CASE ? shell['caseManifest'] : shell['namespaceManifest'])()?.[0]?.path).toBe('large.txt')
      expect(get).toHaveBeenCalledTimes(1)
      fixture.destroy()
    })
  )

  it('drops a pending delete confirmation when the case changes', async () => {
    const { fixture, shell, api, route } = setup()
    const remove = jest.fn().mockReturnValue(of({}))
    Object.assign(api, { deleteCaseFileExchange: remove })
    shell['onDeleteRequest']({ scope: CASE, path: 'notes.md' })
    expect(shell['confirmOpen']()).toBe(true)
    route.next({ ns: 'ns-1', case: 'c-2' })
    fixture.detectChanges()
    expect(shell['confirmOpen']()).toBe(false)
    await shell['onConfirmDelete']()
    expect(remove).not.toHaveBeenCalled()
    fixture.destroy()
  })

  it.each([CASE, NAMESPACE])(
    'routes %s search failure and retry through the drawer',
    fakeAsync((scope) => {
      const { fixture, api, state } = setup()
      if (scope === NAMESPACE) {
        api.browseNamespaceFilesExchange.mockReturnValue(
          of({ ...listing, entries: [{ path: 'root.txt', name: 'root.txt', directory: false }], totalEntries: 1 })
        )
        state.refreshNamespace()
        fixture.detectChanges()
      }
      const request = new Subject<{ files: ReturnType<typeof file>[] }>()
      const get = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
      get.mockReturnValueOnce(request).mockReturnValue(of({ files: [file('deep/result.txt')] }))
      const el = fixture.nativeElement as HTMLElement
      const label = scope === CASE ? 'Filter case files by name or path' : 'Filter namespace files by name or path'
      const input = el.querySelector<HTMLInputElement>(`input[aria-label="${label}"]`)!
      input.value = 'result'
      input.dispatchEvent(new Event('input'))
      tick(150)
      fixture.detectChanges()
      expect(el.querySelector('ds-spinner')).not.toBeNull()
      expect(el.textContent).not.toContain('No files match')
      request.error({ status: 500 })
      fixture.detectChanges()
      expect(el.querySelector('[role=alert]')?.textContent).toContain("Couldn't search")
      expect(el.textContent).not.toContain('No files match')
      el.querySelector<HTMLButtonElement>('[role=alert] button')!.click()
      fixture.detectChanges()
      tick(MANIFEST_ERROR_COOLDOWN_MS)
      fixture.detectChanges()
      expect(el.textContent).toContain('result.txt')
      expect(get).toHaveBeenCalledTimes(2)
      fixture.destroy()
    })
  )

  it('refreshes active results after a case upload and delete without refetching namespace', fakeAsync(() => {
    const { fixture, state, shell, api } = setup()
    let present = false
    Object.assign(api, {
      uploadCaseFileExchange: jest.fn().mockImplementation(() => {
        present = true
        return of({})
      }),
      deleteCaseFileExchange: jest.fn().mockImplementation(() => {
        present = false
        return of({})
      }),
    })
    api.getCaseFilesManifestExchange.mockImplementation(() =>
      of({
        files: present ? [file('deep/new.txt')] : [],
      })
    )
    api.getNamespaceFilesManifestExchange.mockReturnValue(of({ files: [file('shared.txt')] }))
    shell['onFilterChanged']({ scope: CASE, query: 'new' })
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'shared' })
    fixture.detectChanges()
    expect(shell['caseManifest']()).toEqual([])
    void state.uploadFile(CASE, new File(['x'], 'new.txt'))
    fixture.detectChanges()
    expect(shell['caseManifest']()?.map((item) => item.path)).toEqual(['deep/new.txt'])
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    void state.deleteFile(CASE, 'deep/new.txt')
    fixture.detectChanges()
    expect(shell['caseManifest']()).toEqual([])
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    expect(shell['namespaceManifest']()?.map((item) => item.path)).toEqual(['shared.txt'])
    tick()
    fixture.destroy()
  }))

  it('refreshes a filtered namespace after mutations without invalidating the case cache', fakeAsync(() => {
    const { fixture, state, shell, api } = setup()
    let present = false
    Object.assign(api, {
      uploadNamespaceFileExchange: jest.fn().mockImplementation(() => {
        present = true
        return of({})
      }),
      deleteNamespaceFileExchange: jest.fn().mockImplementation(() => {
        present = false
        return of({})
      }),
    })
    api.getCaseFilesManifestExchange.mockReturnValue(of({ files: [file('case/kept.txt')] }))
    api.getNamespaceFilesManifestExchange.mockImplementation(() =>
      of({
        files: present ? [file('shared/added.txt')] : [],
      })
    )
    shell['onFilterChanged']({ scope: CASE, query: 'kept' })
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'added' })
    fixture.detectChanges()
    void state.uploadFile(NAMESPACE, new File(['x'], 'added.txt'))
    fixture.detectChanges()
    expect(shell['namespaceManifest']()?.map((item) => item.path)).toEqual(['shared/added.txt'])
    expect(api.getCaseFilesManifestExchange).toHaveBeenCalledTimes(1)
    void state.deleteFile(NAMESPACE, 'shared/added.txt')
    fixture.detectChanges()
    expect(shell['namespaceManifest']()).toEqual([])
    expect(shell['caseManifest']()?.map((item) => item.path)).toEqual(['case/kept.txt'])
    expect(api.getCaseFilesManifestExchange).toHaveBeenCalledTimes(1)
    tick()
    fixture.destroy()
  }))

  it('routes filtered deep-file actions through the shell and returns to the same search', fakeAsync(() => {
    const { fixture, state, api } = setup()
    api.browseCaseFilesExchange.mockReturnValue(of({ ...listing, capability: 'READ_WRITE' }))
    api.getCaseFilesManifestExchange.mockReturnValue(of({ files: [file('deep/report.md')] }))
    state.refreshCase()
    const download = jest.spyOn(state, 'downloadFile').mockResolvedValue({ success: true })
    const remove = jest.spyOn(state, 'deleteFile').mockResolvedValue({ success: true })
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const input = el.querySelector<HTMLInputElement>('input[aria-label="Filter case files by name or path"]')!
    input.value = 'report'
    input.dispatchEvent(new Event('input'))
    tick(150)
    fixture.detectChanges()
    el.querySelector<HTMLButtonElement>('agentos-exchange-item .exchange-item__main')!.click()
    fixture.detectChanges()
    expect(api.getCaseFileContentExchange).toHaveBeenCalledWith('c-1', 'deep/report.md')
    // The case is writable: the markdown file opens straight in place, in its rendered document.
    const document_ = el.querySelector<HTMLElement>('.exchange-content-viewer__markdown')
    expect(document_?.getAttribute('contenteditable')).toBe('true')
    expect(document_?.textContent).toContain('body')
    expect(el.querySelector('.exchange-content-viewer__toggle')).toBeNull()
    el.querySelector<HTMLButtonElement>('ds-icon-button[title="Back to files"] button')!.click()
    fixture.detectChanges()
    expect(el.querySelector<HTMLInputElement>('input[aria-label="Filter case files by name or path"]')?.value).toBe(
      'report'
    )
    const chooseItem = (action: string) => {
      el.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-menu_CASE:deep/report.md"]')!.click()
      fixture.detectChanges()
      document.querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-${action}_CASE:deep/report.md"]`)!.click()
      fixture.detectChanges()
    }
    chooseItem('download')
    tick()
    expect(download).toHaveBeenCalledWith(CASE, 'deep/report.md')
    chooseItem('delete')
    fixture.detectChanges()
    expect(el.querySelector('[role=dialog]')?.textContent).toContain('report.md')
    el.querySelector<HTMLButtonElement>('.ds-confirm-dialog__button--confirm')!.click()
    tick()
    expect(remove).toHaveBeenCalledWith(CASE, 'deep/report.md')
    fixture.destroy()
  }))

  it('ignores a late namespace manifest when changing namespace, including before effects run', () => {
    const { fixture, shell, api, route } = setup()
    const old = new Subject<{ files: ReturnType<typeof file>[] }>()
    const current = new Subject<{ files: ReturnType<typeof file>[] }>()
    api.getNamespaceFilesManifestExchange.mockImplementation((id: string) => (id === 'ns-1' ? old : current))
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'secret' })
    fixture.detectChanges()
    route.next({ ns: 'ns-2', case: 'c-1' })
    old.next({ files: [file('old-secret.md')] })
    expect(shell['namespaceManifest']()).toBeNull()
    fixture.detectChanges()
    old.complete()
    current.next({ files: [file('new-secret.md')] })
    fixture.detectChanges()
    expect(shell['namespaceManifest']()?.map((item) => item.path)).toEqual(['new-secret.md'])
    expect(api.getNamespaceFilesManifestExchange).toHaveBeenLastCalledWith('ns-2')
  })

  it('ignores a late namespace preview at the same path after switching namespace', () => {
    const { fixture, shell, api, route } = setup()
    const old = new Subject<{ content: string }>()
    api.getNamespaceFilesManifestExchange.mockReturnValue(of({ files: [file('deep/shared.md')] }))
    api.getNamespaceFileContentExchange.mockReturnValueOnce(old).mockReturnValue(of({ content: 'new namespace' }))
    shell['onFilterChanged']({ scope: NAMESPACE, query: 'shared' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope: NAMESPACE, path: 'deep/shared.md' })
    route.next({ ns: 'ns-2', case: 'c-1' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope: NAMESPACE, path: 'deep/shared.md' })
    old.next({ content: 'old namespace' })
    expect(shell['selectedContent']()).toBe('new namespace')
    expect(api.getNamespaceFileContentExchange).toHaveBeenLastCalledWith('ns-2', 'deep/shared.md')
  })

  it('keeps two loaded browse pages and the current folder through actual filter and Escape events', fakeAsync(() => {
    const { fixture, state, api } = setup()
    api.browseCaseFilesExchange.mockImplementation((_id: string, path: string, page: number) =>
      of({
        ...listing,
        path,
        page,
        hasMore: page === 0,
        totalEntries: 2,
        entries: [{ path: `${path}/page-${page}.txt`, name: `page-${page}.txt`, directory: false, size: 1 }],
      })
    )
    api.getCaseFilesManifestExchange.mockReturnValue(of({ files: [file('elsewhere/needle.txt')] }))
    state.browseCase('docs')
    state.loadMore(CASE)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const input = el.querySelector<HTMLInputElement>('input[aria-label="Filter case files by name or path"]')!
    input.value = 'needle'
    input.dispatchEvent(new Event('input'))
    tick(150)
    fixture.detectChanges()
    expect(el.textContent).toContain('needle.txt')
    expect(el.textContent).not.toContain('page-0.txt')
    const escape = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
    input.dispatchEvent(escape)
    fixture.detectChanges()
    expect(escape.defaultPrevented).toBe(true)
    expect(state.caseBrowsePath()).toBe('docs')
    expect(el.textContent).toContain('page-0.txt')
    expect(el.textContent).toContain('page-1.txt')
    expect(el.textContent).toContain('docs')
    fixture.destroy()
  }))

  it.each([CASE, NAMESPACE])('hides a revoked %s scope while its recursive request remains in flight', (scope) => {
    const { fixture, state, shell, api } = setup()
    const pending = new Subject<{ files: ReturnType<typeof file>[] }>()
    const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
    const manifest = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
    manifest.mockReturnValue(pending)
    shell['onFilterChanged']({ scope, query: 'private' })
    fixture.detectChanges()
    browse.mockReturnValue(throwError(() => ({ status: 403 })))
    if (scope === CASE) state.refreshCase()
    else state.refreshNamespace()
    pending.next({ files: [file('private-sentinel.md')] })
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const label = scope === CASE ? 'Filter case files by name or path' : 'Filter namespace files by name or path'
    expect(el.querySelector(`input[aria-label="${label}"]`)).toBeNull()
    expect(el.textContent).not.toContain('private-sentinel.md')
    fixture.destroy()
  })

  it.each([CASE, NAMESPACE])('closes the %s preview when browse access is revoked', (scope) => {
    const { fixture, state, shell, api } = setup()
    const getManifest = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
    const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
    getManifest.mockReturnValue(of({ files: [file('deep/private.md')] }))
    shell['onFilterChanged']({ scope, query: 'private' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope, path: 'deep/private.md' })
    fixture.detectChanges()
    expect(shell['selectedContent']()).toBe('body')
    browse.mockReturnValue(throwError(() => ({ status: 403 })))
    if (scope === CASE) state.refreshCase()
    else state.refreshNamespace()
    fixture.detectChanges()
    expect(shell['selectedFile']()).toBeNull()
    expect((fixture.nativeElement as HTMLElement).textContent).not.toContain('body')
    fixture.destroy()
  })

  it.each([CASE, NAMESPACE])('ignores a late %s preview response after access is revoked', (scope) => {
    const { fixture, state, shell, api } = setup()
    const pending = new Subject<{ content: string }>()
    const getManifest = scope === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
    const getContent = scope === CASE ? api.getCaseFileContentExchange : api.getNamespaceFileContentExchange
    const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
    getManifest.mockReturnValue(of({ files: [file('deep/private.md')] }))
    getContent.mockReturnValue(pending)
    shell['onFilterChanged']({ scope, query: 'private' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope, path: 'deep/private.md' })
    fixture.detectChanges()
    browse.mockReturnValue(throwError(() => ({ status: 403 })))
    if (scope === CASE) state.refreshCase()
    else state.refreshNamespace()
    // The response can arrive before Angular has run the revocation effect.
    pending.next({ content: 'private-sentinel' })
    expect(shell['selectedContent']()).toBeNull()
    fixture.detectChanges()
    expect(shell['selectedFile']()).toBeNull()
    expect(shell['selectedContent']()).toBeNull()
    pending.next({ content: 'private-sentinel' })
    fixture.detectChanges()
    expect((fixture.nativeElement as HTMLElement).textContent).not.toContain('private-sentinel')
    fixture.destroy()
  })

  it.each([CASE, NAMESPACE])('preserves the other scope preview and filter when %s access is revoked', (scope) => {
    const { fixture, state, shell, api } = setup()
    const other = scope === CASE ? NAMESPACE : CASE
    const browse = scope === CASE ? api.browseCaseFilesExchange : api.browseNamespaceFilesExchange
    const getOtherManifest = other === CASE ? api.getCaseFilesManifestExchange : api.getNamespaceFilesManifestExchange
    getOtherManifest.mockReturnValue(of({ files: [file('deep/allowed.md')] }))
    shell['onFilterChanged']({ scope: other, query: 'allowed' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope: other, path: 'deep/allowed.md' })
    fixture.detectChanges()
    browse.mockReturnValue(throwError(() => ({ status: 403 })))
    if (scope === CASE) state.refreshCase()
    else state.refreshNamespace()
    fixture.detectChanges()
    expect(shell['selectedFile']()).toEqual({ scope: other, path: 'deep/allowed.md' })
    expect(shell['selectedContent']()).toBe('body')
    expect(other === CASE ? shell['caseQuery']() : shell['namespaceQuery']()).toBe('allowed')
    fixture.destroy()
  })

  it('uses deep case manifest metadata for preview and enforces size and format limits', () => {
    const { fixture, shell, api } = setup()
    api.getCaseFilesManifestExchange.mockReturnValue(
      of({ files: [file('deep/readme.md'), file('deep/large.md', MAX_VIEWABLE_SIZE + 1), file('deep/image.png')] })
    )
    shell['onFilterChanged']({ scope: CASE, query: 'deep' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope: CASE, path: 'deep/readme.md' })
    expect(api.getCaseFileContentExchange).toHaveBeenCalledWith('c-1', 'deep/readme.md')
    expect(shell['canViewSelected']()).toBe(true)
    shell['onFileSelected']({ scope: CASE, path: 'deep/large.md' })
    expect(api.getCaseFileContentExchange).toHaveBeenCalledTimes(1)
  })

  it.each([CASE, NAMESPACE])('previews and revokes an image URL for %s', (scope) => {
    const { fixture, shell, state } = setup()
    const { create, revoke } = mockObjectUrls()
    jest.spyOn(state, 'getBlob').mockReturnValue(of(new Blob(['image'], { type: 'image/png' })))
    const ref = { scope, path: 'deep/image.png' }
    if (scope === CASE) shell['caseManifest'].set([file(ref.path)])
    else shell['namespaceManifest'].set([{ ...file(ref.path), scope: NAMESPACE }])
    shell['onFileSelected'](ref)
    expect(state.getBlob).toHaveBeenCalledWith(scope, ref.path)
    expect(shell['selectedBlobUrl']()).toBe('blob:preview')
    shell['onViewerClosed']()
    expect(revoke).toHaveBeenCalledWith('blob:preview')
    fixture.destroy()
    restoreObjectUrls()
  })

  it.each([CASE, NAMESPACE])('previews a PDF for %s from its bytes, typed application/pdf, never as text', (scope) => {
    const { fixture, shell, state, api } = setup()
    const { create, revoke } = mockObjectUrls()
    // The server answers with a generic type: the browser would download the file instead of rendering it.
    jest.spyOn(state, 'getBlob').mockReturnValue(of(new Blob(['%PDF-1.4'], { type: 'application/octet-stream' })))
    const ref = { scope, path: 'deep/report.pdf' }
    if (scope === CASE) shell['caseManifest'].set([file(ref.path)])
    else shell['namespaceManifest'].set([{ ...file(ref.path), scope: NAMESPACE }])
    shell['onFileSelected'](ref)
    expect(shell['canViewSelected']()).toBe(true)
    expect(state.getBlob).toHaveBeenCalledWith(scope, ref.path)
    expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
    expect(api.getNamespaceFileContentExchange).not.toHaveBeenCalled()
    expect((create.mock.calls[0]![0] as Blob).type).toBe('application/pdf')
    expect(shell['selectedBlob']()?.type).toBe('application/pdf')
    expect(shell['selectedBlobUrl']()).toBe('blob:preview')
    expect(shell['contentStatus']()).toBe('ready')
    shell['onViewerClosed']()
    expect(revoke).toHaveBeenCalledWith('blob:preview')
    expect(shell['selectedBlobUrl']()).toBeNull()
    expect(shell['selectedBlob']()).toBeNull()
    fixture.destroy()
    restoreObjectUrls()
  })

  it('judges a PDF reached without a manifest entry by its name, in the namespace only, and revokes it on a new selection', () => {
    const { fixture, shell, state } = setup()
    const { revoke } = mockObjectUrls()
    jest.spyOn(state, 'getBlob').mockReturnValue(of(new Blob(['%PDF'], { type: 'application/pdf' })))
    shell['onFileSelected']({ scope: NAMESPACE, path: 'unlisted.pdf' })
    expect(shell['canViewSelected']()).toBe(true)
    expect(shell['selectedBlobUrl']()).toBe('blob:preview')
    shell['onFileSelected']({ scope: NAMESPACE, path: 'unlisted-too.pdf' })
    expect(revoke).toHaveBeenCalledWith('blob:preview')
    fixture.destroy()
    restoreObjectUrls()
  })

  it('does not preview a PDF over the size limit', () => {
    const { fixture, shell, state } = setup()
    const getBlob = jest.spyOn(state, 'getBlob')
    shell['caseManifest'].set([file('big.pdf', MAX_VIEWABLE_SIZE + 1)])
    shell['onFileSelected']({ scope: CASE, path: 'big.pdf' })
    expect(shell['canViewSelected']()).toBe(false)
    expect(getBlob).not.toHaveBeenCalled()
    fixture.destroy()
  })

  it('shows the error state when the PDF cannot be fetched', () => {
    const { fixture, shell, state } = setup()
    jest.spyOn(state, 'getBlob').mockReturnValue(throwError(() => ({ status: 500 })))
    shell['caseManifest'].set([file('a.pdf')])
    shell['onFileSelected']({ scope: CASE, path: 'a.pdf' })
    expect(shell['contentStatus']()).toBe('error')
    expect(shell['selectedBlobUrl']()).toBeNull()
    fixture.destroy()
  })

  it.each([CASE, NAMESPACE])('ignores stale %s image responses after a newer selection of the same path', (scope) => {
    const { fixture, shell, state } = setup()
    const old = new Subject<Blob>()
    const { create, revoke } = mockObjectUrls()
    create.mockReturnValue('blob:new')
    jest
      .spyOn(state, 'getBlob')
      .mockReturnValueOnce(old)
      .mockReturnValue(of(new Blob(['new'], { type: 'image/png' })))
    const ref = { scope, path: 'image.png' }
    if (scope === CASE) shell['caseManifest'].set([file(ref.path)])
    else shell['namespaceManifest'].set([{ ...file(ref.path), scope: NAMESPACE }])
    shell['onFileSelected'](ref)
    shell['onFileSelected'](ref)
    old.next(new Blob(['old'], { type: 'image/png' }))
    expect(create).toHaveBeenCalledTimes(1)
    expect(shell['selectedBlobUrl']()).toBe('blob:new')
    fixture.destroy()
    expect(revoke).toHaveBeenCalledWith('blob:new')
    restoreObjectUrls()
  })

  it('ignores a late preview for the same path after switching cases', () => {
    const { fixture, shell, api, route } = setup()
    const old = new Subject<{ content: string }>()
    api.getCaseFilesManifestExchange.mockReturnValue(of({ files: [file('deep/readme.md')] }))
    api.getCaseFileContentExchange.mockReturnValueOnce(old).mockReturnValue(of({ content: 'new' }))
    shell['onFilterChanged']({ scope: CASE, query: 'readme' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope: CASE, path: 'deep/readme.md' })
    route.next({ ns: 'ns-1', case: 'c-2' })
    fixture.detectChanges()
    shell['onFileSelected']({ scope: CASE, path: 'deep/readme.md' })
    old.next({ content: 'old' })
    expect(shell['selectedContent']()).toBe('new')
  })
})

describe('ExchangeShellComponent file manager', () => {
  const browseListing = (path: string, capability = 'READ_WRITE') => ({
    ...listing,
    path,
    capability,
    entries: [{ path: `${path ? `${path}/` : ''}a.md`, name: 'a.md', directory: false, size: 1, lastModified: '' }],
    totalEntries: 1,
  })

  function setup(capability = 'READ_WRITE') {
    const route = new BehaviorSubject<Record<string, string>>({ ns: 'ns-1', case: 'c-1' })
    const api = {
      browseCaseFilesExchange: jest
        .fn()
        .mockImplementation((_id: string, path: string) => of(browseListing(path, capability))),
      browseNamespaceFilesExchange: jest
        .fn()
        .mockImplementation((_id: string, path: string) => of(browseListing(path, capability))),
      getCaseFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getNamespaceFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getCaseFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body', etag: 'e' })),
      getNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body', etag: 'e' })),
      uploadCaseFileExchange: jest.fn().mockReturnValue(of({})),
      uploadNamespaceFileExchange: jest.fn().mockReturnValue(of({})),
      createCaseFolderExchange: jest.fn().mockReturnValue(of({})),
      createNamespaceFolderExchange: jest.fn().mockReturnValue(of({})),
      moveCaseFileExchange: jest.fn().mockReturnValue(of({})),
      moveNamespaceFileExchange: jest.fn().mockReturnValue(of({})),
      getCaseFolderSummaryExchange: jest.fn().mockReturnValue(of({ path: 'docs', files: 3, directories: 2 })),
      getNamespaceFolderSummaryExchange: jest.fn().mockReturnValue(of({ path: 'docs', files: 1, directories: 0 })),
      deleteCaseFolderExchange: jest.fn().mockReturnValue(of({ success: true })),
      deleteNamespaceFolderExchange: jest.fn().mockReturnValue(of({ success: true })),
    }
    TestBed.configureTestingModule({
      imports: [ExchangeShellComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { queryParams: route } },
        { provide: ExchangeControllerService, useValue: api },
        { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
      ],
    })
    const fixture = TestBed.createComponent(ExchangeShellComponent)
    fixture.componentRef.setInput('active', true)
    fixture.detectChanges()
    const state = TestBed.inject(ExchangeStateService)
    const shell = fixture.componentInstance
    const dialog = () => (fixture.nativeElement as HTMLElement).querySelector('[role=dialog]')
    return { fixture, shell, state, api, dialog, route }
  }

  describe('delete a folder', () => {
    it.each([
      [CASE, 3 + 2, 'Delete folder "docs" and the 5 items it contains? This action cannot be undone.'],
      [NAMESPACE, 1, 'Delete folder "docs" and the 1 item it contains? This action cannot be undone.'],
    ])('counts the items of a %s folder, asks, then deletes and reloads', async (scope, items, message) => {
      const { fixture, shell, api, dialog } = setup()
      const remove = scope === CASE ? api.deleteCaseFolderExchange : api.deleteNamespaceFolderExchange

      await shell['onFolderDeleteRequest']({ scope, path: 'docs' })
      fixture.detectChanges()

      expect(shell['deleteMessage']()).toBe(message)
      expect(dialog()?.textContent).toContain(`${items === 1 ? '1 item' : `${items} items`}`)
      expect(remove).not.toHaveBeenCalled()

      await shell['onConfirmDelete']()

      expect(remove).toHaveBeenCalledWith(scope === CASE ? 'c-1' : 'ns-1', 'docs')
      expect(shell['confirmOpen']()).toBe(false)
    })

    it('says so for an empty folder', async () => {
      const { shell, api } = setup()
      api.getCaseFolderSummaryExchange.mockReturnValue(of({ path: 'empty', files: 0, directories: 0 }))

      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'empty' })

      expect(shell['deleteMessage']()).toBe('Delete empty folder "empty"?')
    })

    it('closes the viewer when the open file is inside the deleted folder, not when it only looks alike', async () => {
      const { shell } = setup()
      shell['selectedFile'].set({ scope: CASE, path: 'docs/deep/a.md' })
      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'docs' })
      await shell['onConfirmDelete']()
      expect(shell['selectedFile']()).toBeNull()

      shell['selectedFile'].set({ scope: CASE, path: 'docs-old/a.md' })
      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'docs' })
      await shell['onConfirmDelete']()
      expect(shell['selectedFile']()).toEqual({ scope: CASE, path: 'docs-old/a.md' })
    })

    it('shows the error and opens no dialog when the folder cannot be inspected', async () => {
      const { fixture, shell, api, dialog } = setup()
      api.getCaseFolderSummaryExchange.mockReturnValue(
        throwError(() => ({
          status: 400,
          error: { message: 'Folder contains protected entries and cannot be deleted' },
        }))
      )

      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'repo' })
      fixture.detectChanges()

      expect(shell['actionError']()).toBe('Folder contains protected entries and cannot be deleted')
      expect(shell['confirmOpen']()).toBe(false)
      expect(dialog()).toBeNull()
    })

    it('deletes nothing when the user cancels', async () => {
      const { shell, api } = setup()
      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'docs' })

      shell['onCancelDelete']()

      expect(shell['confirmOpen']()).toBe(false)
      expect(api.deleteCaseFolderExchange).not.toHaveBeenCalled()
    })

    it('reports a refused delete', async () => {
      const { shell, api } = setup()
      api.deleteCaseFolderExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'docs' })

      await shell['onConfirmDelete']()

      expect(shell['actionError']()).toBe('You do not have permission to change these files.')
    })

    it('drops a pending folder confirmation when the case changes', async () => {
      const { fixture, shell, api, route } = setup()
      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'docs' })
      expect(shell['confirmOpen']()).toBe(true)

      route.next({ ns: 'ns-1', case: 'c-2' })
      fixture.detectChanges()

      expect(shell['confirmOpen']()).toBe(false)
      await shell['onConfirmDelete']()
      expect(api.deleteCaseFolderExchange).not.toHaveBeenCalled()
    })

    it('does not delete a folder of a scope that became forbidden while the dialog was open', async () => {
      const { fixture, shell, api, state } = setup()
      await shell['onFolderDeleteRequest']({ scope: CASE, path: 'docs' })
      api.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      state.refreshCase()
      fixture.detectChanges()

      expect(shell['confirmOpen']()).toBe(false)
      await shell['onConfirmDelete']()
      expect(api.deleteCaseFolderExchange).not.toHaveBeenCalled()
    })
  })

  describe('rename', () => {
    it('renames and closes the name form, reloading the scope', async () => {
      const { shell, api } = setup()
      const closed = shell['nameFormClosedSeq']()

      await shell['onRename']({ ref: { scope: CASE, path: 'docs/a.md' }, newName: 'b.md' })

      expect(api.moveCaseFileExchange).toHaveBeenCalledWith('c-1', { from: 'docs/a.md', to: 'docs/b.md' })
      expect(shell['nameFormClosedSeq']()).toBe(closed + 1)
      expect(shell['nameFormError']()).toBeNull()
    })

    it('gives a 409 back to the form and never closes it', async () => {
      const { shell, api } = setup()
      api.moveCaseFileExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      const closed = shell['nameFormClosedSeq']()

      await shell['onRename']({ ref: { scope: CASE, path: 'a.md' }, newName: 'b.md' })

      expect(shell['nameFormError']()).toBe('An item with this name already exists.')
      expect(shell['nameFormClosedSeq']()).toBe(closed)
    })

    it('closes the viewer when the open file is renamed, or lies under the renamed folder', async () => {
      const { shell } = setup()
      shell['selectedFile'].set({ scope: CASE, path: 'docs/a.md' })
      await shell['onRename']({ ref: { scope: CASE, path: 'docs/a.md' }, newName: 'b.md' })
      expect(shell['selectedFile']()).toBeNull()

      shell['selectedFile'].set({ scope: CASE, path: 'docs/deep/a.md' })
      await shell['onRename']({ ref: { scope: CASE, path: 'docs' }, newName: 'papers' })
      expect(shell['selectedFile']()).toBeNull()
    })

    it('keeps the viewer on another file, and on the same path of the other scope', async () => {
      const { shell } = setup()
      shell['selectedFile'].set({ scope: NAMESPACE, path: 'docs/a.md' })

      await shell['onRename']({ ref: { scope: CASE, path: 'docs/a.md' }, newName: 'b.md' })
      await shell['onRename']({ ref: { scope: CASE, path: 'docs/c.md' }, newName: 'd.md' })

      expect(shell['selectedFile']()).toEqual({ scope: NAMESPACE, path: 'docs/a.md' })
    })

    it('keeps the viewer when the rename is refused', async () => {
      const { shell, api } = setup()
      api.moveCaseFileExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      shell['selectedFile'].set({ scope: CASE, path: 'a.md' })

      await shell['onRename']({ ref: { scope: CASE, path: 'a.md' }, newName: 'b.md' })

      expect(shell['selectedFile']()).toEqual({ scope: CASE, path: 'a.md' })
    })
  })

  describe('new folder', () => {
    it('creates it in the folder being browsed and closes the form', async () => {
      const { shell, state, api } = setup()
      state.browseCase('docs')
      const closed = shell['nameFormClosedSeq']()

      await shell['onFolderCreate']({ scope: CASE, name: 'new' })

      expect(api.createCaseFolderExchange).toHaveBeenCalledWith('c-1', { path: 'docs/new' })
      expect(shell['nameFormClosedSeq']()).toBe(closed + 1)
    })

    it('keeps the form open and shows the reason when the folder exists', async () => {
      const { shell, api } = setup()
      api.createNamespaceFolderExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      const closed = shell['nameFormClosedSeq']()

      await shell['onFolderCreate']({ scope: NAMESPACE, name: 'docs' })

      expect(shell['nameFormError']()).toBe('An item with this name already exists.')
      expect(shell['nameFormClosedSeq']()).toBe(closed)
    })
  })

  describe('upload', () => {
    it('puts every file of a batch in the folder where it started, even after browsing on', async () => {
      const { shell, state, api } = setup()
      state.browseCase('docs')
      let calls = 0
      api.uploadCaseFileExchange.mockImplementation(() => {
        // The user moves on while the first file is being sent.
        if (calls++ === 0) state.browseCase('elsewhere')
        return of({})
      })

      await shell['onUpload']({ scope: CASE, files: [new File(['1'], 'one.txt'), new File(['2'], 'two.txt')] })

      expect(api.uploadCaseFileExchange).toHaveBeenCalledTimes(2)
      expect(api.uploadCaseFileExchange.mock.calls.map((call) => call[2])).toEqual(['docs', 'docs'])
    })

    it('uploads to the namespace folder being browsed', async () => {
      const { shell, state, api } = setup()
      state.browseNamespace('shared/sub')

      await shell['onUpload']({ scope: NAMESPACE, files: [new File(['1'], 'one.txt')] })

      expect(api.uploadNamespaceFileExchange).toHaveBeenCalledWith('ns-1', expect.any(File), 'shared/sub')
    })

    it('uses the folder the files were dropped on, not the one being browsed', async () => {
      const { shell, state, api } = setup()
      state.browseCase('docs')

      await shell['onUpload']({ scope: CASE, files: [new File(['1'], 'one.txt')], directory: 'docs/old' })

      expect(api.uploadCaseFileExchange).toHaveBeenCalledWith('c-1', expect.any(File), 'docs/old')
    })

    it('uploads to the root when files are dropped on the root crumb', async () => {
      const { shell, state, api } = setup()
      state.browseCase('docs')

      await shell['onUpload']({ scope: CASE, files: [new File(['1'], 'one.txt')], directory: '' })

      expect(api.uploadCaseFileExchange).toHaveBeenCalledWith('c-1', expect.any(File), undefined)
    })
  })

  describe('move', () => {
    it.each([
      [CASE, 'c-1', () => 'moveCaseFileExchange' as const],
      [NAMESPACE, 'ns-1', () => 'moveNamespaceFileExchange' as const],
    ])('moves a %s item into the folder, keeping its name', async (scope, id, method) => {
      const { shell, api } = setup()

      await shell['onMove']({ ref: { scope, path: 'docs/a.md' }, toDirectory: 'archive', source: 'drag' })

      expect(api[method()]).toHaveBeenCalledWith(id, { from: 'docs/a.md', to: 'archive/a.md' })
      expect(shell['actionError']()).toBeNull()
    })

    it('closes the name form when the move came from it', async () => {
      const { shell } = setup()
      const closed = shell['nameFormClosedSeq']()

      await shell['onMove']({ ref: { scope: CASE, path: 'a.md' }, toDirectory: 'docs', source: 'form' })

      expect(shell['nameFormClosedSeq']()).toBe(closed + 1)
    })

    it('does not touch the name form for a drop', async () => {
      const { shell } = setup()
      const closed = shell['nameFormClosedSeq']()

      await shell['onMove']({ ref: { scope: CASE, path: 'a.md' }, toDirectory: 'docs', source: 'drag' })

      expect(shell['nameFormClosedSeq']()).toBe(closed)
    })

    it('closes the viewer when the open file is moved, or lies under the moved folder', async () => {
      const { shell } = setup()
      shell['selectedFile'].set({ scope: CASE, path: 'docs/a.md' })
      await shell['onMove']({ ref: { scope: CASE, path: 'docs/a.md' }, toDirectory: '', source: 'drag' })
      expect(shell['selectedFile']()).toBeNull()

      shell['selectedFile'].set({ scope: CASE, path: 'docs/deep/a.md' })
      await shell['onMove']({ ref: { scope: CASE, path: 'docs' }, toDirectory: 'archive', source: 'drag' })
      expect(shell['selectedFile']()).toBeNull()
    })

    it('keeps the viewer on another file', async () => {
      const { shell } = setup()
      shell['selectedFile'].set({ scope: CASE, path: 'docs-old/a.md' })

      await shell['onMove']({ ref: { scope: CASE, path: 'docs' }, toDirectory: 'archive', source: 'drag' })

      expect(shell['selectedFile']()).toEqual({ scope: CASE, path: 'docs-old/a.md' })
    })

    it('shows a collision of a drop in the alert of the drawer, and keeps the viewer', async () => {
      const { shell, api } = setup()
      api.moveCaseFileExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      shell['selectedFile'].set({ scope: CASE, path: 'a.md' })

      await shell['onMove']({ ref: { scope: CASE, path: 'a.md' }, toDirectory: 'docs', source: 'drag' })

      expect(shell['actionError']()).toBe('An item with this name already exists.')
      expect(shell['nameFormError']()).toBeNull()
      expect(shell['selectedFile']()).toEqual({ scope: CASE, path: 'a.md' })
    })

    it('gives the refusal of the form back to the form, and never closes it', async () => {
      const { shell, api } = setup()
      api.moveCaseFileExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      const closed = shell['nameFormClosedSeq']()

      await shell['onMove']({ ref: { scope: CASE, path: 'a.md' }, toDirectory: 'docs', source: 'form' })

      expect(shell['nameFormError']()).toBe('An item with this name already exists.')
      expect(shell['actionError']()).toBeNull()
      expect(shell['nameFormClosedSeq']()).toBe(closed)
    })

    it('shows the reason of a drag that ended on a refused target', () => {
      const { shell } = setup()

      shell['onDragRefused']('Files cannot be moved between case files and namespace files.')

      expect(shell['actionError']()).toBe('Files cannot be moved between case files and namespace files.')
    })

    it('sends nothing for a scope that is forbidden', async () => {
      const { fixture, shell, api, state } = setup()
      api.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      state.refreshCase()
      fixture.detectChanges()

      await shell['onMove']({ ref: { scope: CASE, path: 'a.md' }, toDirectory: 'docs', source: 'drag' })

      expect(api.moveCaseFileExchange).not.toHaveBeenCalled()
    })
  })

  describe('read-only', () => {
    it('shows no file manager action, in either scope', () => {
      const { fixture } = setup('READ')
      const el = fixture.nativeElement as HTMLElement
      expect(el.querySelector('ds-icon-button[title="New folder"]')).toBeNull()
      expect(el.querySelector('[data-track^="ExchangeDrawer-folderMenu_"]')).toBeNull()
      expect(el.querySelector('ds-icon-button[icon="upload_file"]')).toBeNull()
      // The row menu of a reader holds no rename, move or delete.
      el.querySelector<HTMLButtonElement>('[data-track^="ExchangeItem-menu_"]')!.click()
      fixture.detectChanges()
      expect(document.querySelector('[data-track^="ExchangeItem-copyPath_"]')).not.toBeNull()
      expect(document.querySelector('[data-track^="ExchangeItem-rename_"]')).toBeNull()
      expect(document.querySelector('[data-track^="ExchangeItem-move_"]')).toBeNull()
      expect(document.querySelector('[data-track^="ExchangeItem-delete_"]')).toBeNull()
      // And the section menu has no "Create folder".
      el.querySelector<HTMLButtonElement>('[data-track="ExchangeDrawer-caseMenu"]')!.click()
      fixture.detectChanges()
      expect(document.querySelector('[data-track="ExchangeDrawer-caseNewFolder"]')).toBeNull()
    })
  })
})

describe('ExchangeShellComponent namespace-only input', () => {
  const nsListing = {
    ...listing,
    capability: 'READ_WRITE',
    entries: [{ path: 'a.md', name: 'a.md', directory: false, size: 1, lastModified: '' }],
    totalEntries: 1,
  }

  function setup() {
    const route = new BehaviorSubject<Record<string, string>>({})
    const api = {
      browseCaseFilesExchange: jest.fn().mockReturnValue(of(listing)),
      browseNamespaceFilesExchange: jest.fn().mockReturnValue(of(nsListing)),
      getCaseFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getNamespaceFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body', etag: 'e' })),
      createNamespaceFolderExchange: jest.fn().mockReturnValue(of({})),
      getNamespaceFolderSummaryExchange: jest.fn().mockReturnValue(of({ path: 'docs', files: 1, directories: 0 })),
    }
    TestBed.configureTestingModule({
      imports: [ExchangeShellComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { queryParams: route } },
        { provide: ExchangeControllerService, useValue: api },
        { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
      ],
    })
    const fixture = TestBed.createComponent(ExchangeShellComponent)
    fixture.componentRef.setInput('namespaceId', 'ns-1')
    fixture.componentRef.setInput('mode', 'page')
    fixture.componentRef.setInput('active', true)
    fixture.detectChanges()
    return { fixture, shell: fixture.componentInstance, api, route, state: TestBed.inject(ExchangeStateService) }
  }

  it('browses the namespace only, with the page layout and no case section', () => {
    const { fixture, api } = setup()
    const host = fixture.nativeElement as HTMLElement
    expect(api.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
    expect(api.browseCaseFilesExchange).not.toHaveBeenCalled()
    expect(host.querySelector('[data-track="ExchangeDrawer-namespaceSection"]')).not.toBeNull()
    expect(host.querySelector('[data-track="ExchangeDrawer-caseSection"]')).toBeNull()
    expect(host.classList.contains('exchange-shell--page')).toBe(true)
    fixture.destroy()
  })

  it('ignores the query params', () => {
    const { fixture, api, route, state } = setup()
    const init = jest.spyOn(state, 'initializeForCase')
    api.browseNamespaceFilesExchange.mockClear()

    route.next({ ns: 'other', case: 'c-9' })
    fixture.detectChanges()

    expect(init).not.toHaveBeenCalled()
    expect(api.browseCaseFilesExchange).not.toHaveBeenCalled()
    expect(api.browseNamespaceFilesExchange).not.toHaveBeenCalled()
    fixture.destroy()
  })

  it('re-initialises on a namespace change, dropping the open file and a pending folder confirmation', async () => {
    const { fixture, shell, api } = setup()
    shell['onFileSelected']({ scope: NAMESPACE, path: 'a.md' })
    await shell['onFolderDeleteRequest']({ scope: NAMESPACE, path: 'docs' })
    expect(shell['selectedFile']()).not.toBeNull()
    expect(shell['confirmOpen']()).toBe(true)

    fixture.componentRef.setInput('namespaceId', 'ns-2')
    fixture.detectChanges()

    expect(api.browseNamespaceFilesExchange).toHaveBeenLastCalledWith('ns-2', '', 0, undefined, 'NAME')
    expect(shell['selectedFile']()).toBeNull()
    expect(shell['confirmOpen']()).toBe(false)
    fixture.destroy()
  })

  it('writes to the namespace', async () => {
    const { fixture, shell, api } = setup()

    await shell['onFolderCreate']({ scope: NAMESPACE, name: 'docs' })

    expect(api.createNamespaceFolderExchange).toHaveBeenCalledWith('ns-1', { path: 'docs' })
    fixture.destroy()
  })

  it('does not clear the state it was given when it is destroyed', () => {
    const { fixture, state } = setup()
    const clear = jest.spyOn(state, 'clear')
    fixture.destroy()
    expect(clear).not.toHaveBeenCalled()
  })
})

describe('ExchangeShellComponent editing', () => {
  const ref = { scope: CASE, path: 'notes/todo.md' }
  const entry = (lastModified: string, path = 'notes/todo.md') => ({
    path,
    name: path.split('/').pop()!,
    filename: path.split('/').pop()!,
    size: 10,
    lastModified,
    directory: false,
  })
  const browse = (entries: ReturnType<typeof entry>[], capability = 'READ_WRITE') => ({
    ...listing,
    capability,
    entries,
    totalEntries: entries.length,
  })

  function setup(capability = 'READ_WRITE', entries = [entry('t1')]) {
    const api = {
      browseCaseFilesExchange: jest.fn().mockReturnValue(of(browse(entries, capability))),
      browseNamespaceFilesExchange: jest.fn().mockReturnValue(of(listing)),
      getCaseFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getNamespaceFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getCaseFileContentExchange: jest.fn().mockReturnValue(of({ content: 'hello', etag: 'e1' })),
      getNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ content: 'hello', etag: 'n1' })),
      updateCaseFileContentExchange: jest.fn().mockReturnValue(of({ etag: 'e2' })),
      updateNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ etag: 'n2' })),
    }
    TestBed.configureTestingModule({
      imports: [ExchangeShellComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { queryParams: new BehaviorSubject({ ns: 'ns-1', case: 'c-1' }) } },
        { provide: ExchangeControllerService, useValue: api },
        { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
      ],
    })
    const fixture = TestBed.createComponent(ExchangeShellComponent)
    fixture.componentRef.setInput('active', true)
    fixture.detectChanges()
    return { fixture, shell: fixture.componentInstance, api, state: TestBed.inject(ExchangeStateService) }
  }

  describe('canEditSelected', () => {
    it('is true for a text file of a writable, ready scope', () => {
      const { shell } = setup()
      shell['onFileSelected'](ref)
      expect(shell['canEditSelected']()).toBe(true)
    })

    it('is false when the scope is read-only', () => {
      const { shell } = setup('READ')
      shell['onFileSelected'](ref)
      expect(shell['canEditSelected']()).toBe(false)
    })

    it('is false for a binary file', () => {
      const { shell } = setup('READ_WRITE', [entry('t1', 'archive.zip')])
      shell['onFileSelected']({ scope: CASE, path: 'archive.zip' })
      expect(shell['canEditSelected']()).toBe(false)
    })

    it('is false while the content is loading', () => {
      const { shell, api } = setup()
      api.getCaseFileContentExchange.mockReturnValue(new Subject())
      shell['onFileSelected'](ref)
      expect(shell['canEditSelected']()).toBe(false)
    })

    it('is false for the namespace scope when only the case scope is writable', () => {
      const { shell } = setup()
      shell['onFileSelected']({ scope: NAMESPACE, path: 'shared.md' })
      expect(shell['canEditSelected']()).toBe(false)
    })
  })

  describe('save', () => {
    it('saves with the etag of the loaded content, then shows the saved text and its new etag', async () => {
      const { shell, api } = setup()
      shell['onFileSelected'](ref)

      await shell['onSaveRequested']({ ref, content: 'edited' })

      expect(api.updateCaseFileContentExchange).toHaveBeenCalledWith('c-1', {
        path: 'notes/todo.md',
        content: 'edited',
        etag: 'e1',
      })
      expect(shell['selectedContent']()).toBe('edited')
      expect(shell['selectedEtag']()).toBe('e2')
      expect(shell['saveStatus']()).toBe('idle')
    })

    it('surfaces a conflict, keeping the loaded content for the viewer to offer a reload', async () => {
      const { shell, api } = setup()
      api.updateCaseFileContentExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      shell['onFileSelected'](ref)

      await shell['onSaveRequested']({ ref, content: 'edited' })

      expect(shell['saveStatus']()).toBe('conflict')
      expect(shell['saveError']()).toBe('The file was modified since it was opened.')
      expect(shell['selectedContent']()).toBe('hello')
    })

    it('reports another failure as an error', async () => {
      const { shell, api } = setup()
      api.updateCaseFileContentExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      shell['onFileSelected'](ref)

      await shell['onSaveRequested']({ ref, content: 'edited' })

      expect(shell['saveStatus']()).toBe('error')
      expect(shell['saveError']()).toBe('You do not have permission to edit this file.')
    })

    it('reloads the latest version after a conflict', async () => {
      const { shell, api } = setup()
      api.updateCaseFileContentExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      shell['onFileSelected'](ref)
      await shell['onSaveRequested']({ ref, content: 'edited' })
      api.getCaseFileContentExchange.mockReturnValue(of({ content: 'agent version', etag: 'e9' }))

      shell['onReloadRequested']()

      expect(shell['selectedContent']()).toBe('agent version')
      expect(shell['selectedEtag']()).toBe('e9')
      expect(shell['saveStatus']()).toBe('idle')
    })

    it('ignores the answer of a save for a file that is no longer selected', async () => {
      const { shell, api } = setup()
      const answer = new Subject<{ etag: string }>()
      api.updateCaseFileContentExchange.mockReturnValue(answer)
      shell['onFileSelected'](ref)
      const saving = shell['onSaveRequested']({ ref, content: 'edited' })
      shell['onViewerClosed']()
      answer.next({ etag: 'e2' })
      await saving
      expect(shell['selectedContent']()).toBeNull()
    })
  })

  describe('content follows the agent edits', () => {
    it('reloads the previewed file when its version changes in the listing', () => {
      const { fixture, shell, api, state } = setup()
      shell['onFileSelected'](ref)
      fixture.detectChanges()
      api.getCaseFileContentExchange.mockClear()
      api.getCaseFileContentExchange.mockReturnValue(of({ content: 'agent edit', etag: 'e5' }))

      api.browseCaseFilesExchange.mockReturnValue(of(browse([entry('t2')])))
      state.refreshCase()
      fixture.detectChanges()

      expect(api.getCaseFileContentExchange).toHaveBeenCalledTimes(1)
      expect(shell['selectedContent']()).toBe('agent edit')
    })

    it('does not reload when the listing reports the same version', () => {
      const { fixture, shell, api, state } = setup()
      shell['onFileSelected'](ref)
      fixture.detectChanges()
      api.getCaseFileContentExchange.mockClear()

      state.refreshCase()
      fixture.detectChanges()

      expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
    })

    it('does not replace the content under unsaved edits, and picks the change up once they end', () => {
      const { fixture, shell, api, state } = setup()
      shell['onFileSelected'](ref)
      fixture.detectChanges()
      shell['onDirtyChanged'](true)
      api.getCaseFileContentExchange.mockClear()
      api.getCaseFileContentExchange.mockReturnValue(of({ content: 'agent edit', etag: 'e5' }))

      api.browseCaseFilesExchange.mockReturnValue(of(browse([entry('t2')])))
      state.refreshCase()
      fixture.detectChanges()
      expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
      expect(shell['selectedContent']()).toBe('hello')

      shell['onDirtyChanged'](false)
      fixture.detectChanges()
      expect(shell['selectedContent']()).toBe('agent edit')
    })

    it('drops a late answer for a file that was closed meanwhile', () => {
      const { shell, api } = setup()
      const late = new Subject<{ content: string; etag: string }>()
      api.getCaseFileContentExchange.mockReturnValue(late)
      shell['onFileSelected'](ref)
      shell['onViewerClosed']()

      late.next({ content: 'late', etag: 'e3' })

      expect(shell['selectedContent']()).toBeNull()
      expect(shell['selectedFile']()).toBeNull()
    })

    it('keeps what is shown when a background reload fails', () => {
      const { fixture, shell, api, state } = setup()
      shell['onFileSelected'](ref)
      fixture.detectChanges()
      api.getCaseFileContentExchange.mockReturnValue(throwError(() => ({ status: 500 })))

      api.browseCaseFilesExchange.mockReturnValue(of(browse([entry('t2')])))
      state.refreshCase()
      fixture.detectChanges()

      expect(shell['selectedContent']()).toBe('hello')
      expect(shell['contentStatus']()).toBe('ready')
    })
  })

  describe('open request from the host', () => {
    const deep = { scope: CASE, path: 'deep/new.md' }

    it('opens a file that is not in the listing, ready to edit on a writable scope', () => {
      const { fixture, shell, api } = setup()

      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()

      expect(api.getCaseFileContentExchange).toHaveBeenCalledWith('c-1', 'deep/new.md')
      expect(shell['selectedFile']()).toEqual(deep)
      expect(shell['canViewSelected']()).toBe(true)
      expect(shell['canEditSelected']()).toBe(true)
    })

    it('opens an unlisted namespace image or PDF by its name too', () => {
      const { fixture, shell, state } = setup()
      const getBlob = jest.spyOn(state, 'getBlob').mockReturnValue(of(new Blob(['%PDF'], { type: 'application/pdf' })))
      const created = URL.createObjectURL
      URL.createObjectURL = jest.fn().mockReturnValue('blob:x')
      URL.revokeObjectURL = jest.fn()

      fixture.componentRef.setInput('openRequest', { ref: { scope: NAMESPACE, path: 'docs/a.pdf' }, seq: 1 })
      fixture.detectChanges()

      expect(getBlob).toHaveBeenCalledWith(NAMESPACE, 'docs/a.pdf')
      expect(shell['canViewSelected']()).toBe(true)
      URL.createObjectURL = created
    })

    it('handles a request once: the same seq set again does not reload', () => {
      const { fixture, shell, api } = setup()
      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()
      shell['onViewerClosed']()
      api.getCaseFileContentExchange.mockClear()

      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()

      expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
      expect(shell['selectedFile']()).toBeNull()
    })

    it('does not reload the file that is already open, whatever the seq', () => {
      const { fixture, api } = setup()
      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()
      api.getCaseFileContentExchange.mockClear()

      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 2 })
      fixture.detectChanges()

      expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
    })

    it('opens a file again with a new seq once it was closed', () => {
      const { fixture, shell, api } = setup()
      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()
      shell['onViewerClosed']()
      api.getCaseFileContentExchange.mockClear()

      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 2 })
      fixture.detectChanges()

      expect(api.getCaseFileContentExchange).toHaveBeenCalledWith('c-1', 'deep/new.md')
      expect(shell['selectedFile']()).toEqual(deep)
    })

    it('refuses to leave a file with unsaved edits, and says why', () => {
      const { fixture, shell } = setup()
      shell['onFileSelected'](ref)
      shell['onDirtyChanged'](true)

      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()

      expect(shell['selectedFile']()).toEqual(ref)
      expect(shell['actionError']()).toBe('Save or discard your changes before opening another file.')
    })

    it('selects nothing on a forbidden scope', () => {
      const { fixture, shell, api, state } = setup()
      api.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      state.refreshCase()
      fixture.detectChanges()
      api.getCaseFileContentExchange.mockClear()

      fixture.componentRef.setInput('openRequest', { ref: deep, seq: 1 })
      fixture.detectChanges()

      expect(shell['selectedFile']()).toBeNull()
      expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
    })

    it('keeps the list click rule: an unlisted case file is not viewable', () => {
      const { shell, api } = setup()

      shell['onFileSelected'](deep)

      expect(shell['canViewSelected']()).toBe(false)
      expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
    })
  })

  it('relays the selection action of the viewer through the drawer', () => {
    const { fixture } = setup()
    const received = jest.fn()
    fixture.componentInstance.selectionActionRequested.subscribe(received)
    const action = { ref, selection: 'x', instruction: 'do', unsavedChanges: false }

    fixture.debugElement
      .query(By.directive(ExchangeDrawerComponent))
      .componentInstance.selectionActionRequested.emit(action)

    expect(received).toHaveBeenCalledWith(action)
  })

  describe('project files section (#2121)', () => {
    const projectListing = {
      ...listing,
      capability: 'READ_WRITE',
      totalEntries: 1,
      entries: [{ path: 'MEMORY.md', name: 'MEMORY.md', directory: false, size: 3, lastModified: '' }],
    }

    function setupWithProject() {
      const projectApi = {
        browse: jest.fn().mockReturnValue(of(projectListing)),
        manifest: jest.fn().mockReturnValue(of({ files: [] })),
        content: jest.fn().mockReturnValue(of({ content: 'memory' })),
        download: jest.fn(),
        upload: jest.fn().mockReturnValue(of({})),
        createFolder: jest.fn(),
        move: jest.fn(),
        folderSummary: jest.fn(),
        deleteFolder: jest.fn(),
        deleteFile: jest.fn(),
        updateContent: jest.fn(),
      }
      const route = new BehaviorSubject<Record<string, string>>({ ns: 'ns-1', case: 'c-1', project: 'p-1' })
      const api = {
        browseCaseFilesExchange: jest.fn().mockReturnValue(of(listing)),
        browseNamespaceFilesExchange: jest.fn().mockReturnValue(of(listing)),
        getCaseFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
        getNamespaceFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
        getCaseFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body' })),
        getNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ content: 'body' })),
      }
      TestBed.configureTestingModule({
        imports: [ExchangeShellComponent],
        providers: [
          { provide: ActivatedRoute, useValue: { queryParams: route } },
          { provide: ExchangeControllerService, useValue: api },
          { provide: ProjectExchangeApiService, useValue: projectApi },
          { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
        ],
      })
      const fixture = TestBed.createComponent(ExchangeShellComponent)
      fixture.componentRef.setInput('active', true)
      fixture.detectChanges()
      const state = TestBed.inject(ExchangeStateService)
      return { fixture, state, projectApi, api }
    }

    it('shows no project section without a project in view', () => {
      const { fixture } = setup()

      expect(
        (fixture.nativeElement as HTMLElement).querySelector('[data-track="ExchangeDrawer-projectSection"]')
      ).toBeNull()
      fixture.destroy()
    })

    it('shows the files of the project in view, next to the case and namespace ones', () => {
      const { fixture, state, projectApi } = setupWithProject()
      state.selectProject('p-1')
      fixture.detectChanges()
      const host = fixture.nativeElement as HTMLElement

      expect(projectApi.browse).toHaveBeenCalledWith('p-1', '', 0, undefined, 'NAME')
      expect(host.querySelector('[data-track="ExchangeDrawer-projectSection"]')).not.toBeNull()
      expect(host.querySelector('[data-track="ExchangeDrawer-caseSection"]')).not.toBeNull()
      expect(host.querySelector('[data-track="ExchangeDrawer-namespaceSection"]')).not.toBeNull()
      expect(host.textContent).toContain('MEMORY.md')
      fixture.destroy()
    })

    it('lists the sections in the order case, project, namespace', () => {
      const { fixture, state } = setupWithProject()
      state.selectProject('p-1')
      fixture.detectChanges()
      const tracks = Array.from(
        (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLElement>('[data-track$="Section"]')
      ).map((section) => section.getAttribute('data-track'))

      expect(tracks).toEqual([
        'ExchangeDrawer-caseSection',
        'ExchangeDrawer-projectSection',
        'ExchangeDrawer-namespaceSection',
      ])
      fixture.destroy()
    })

    describe('move a file to another place', () => {
      const open = () => {
        const ctx = setupWithProject()
        const projects = TestBed.inject(ProjectStateService)
        projects.projects.set([
          { id: 'p-1', namespaceId: 'ns-1', name: 'Alpha', accessible: true, role: 'ADMIN' },
          { id: 'p-2', namespaceId: 'ns-1', name: 'Beta', accessible: true, role: 'MEMBER' },
        ])
        projects.namespaceName.set('Acme')
        ctx.state.selectProject('p-1')
        ctx.fixture.detectChanges()
        return { ...ctx, projects, shell: ctx.fixture.componentInstance as unknown as Record<string, any> }
      }

      it('is offered on the namespace files to a namespace admin only', () => {
        const { projects, shell } = open()
        expect(shell['canTransferNamespaceFiles']()).toBe(false)

        projects.isNamespaceAdmin.set(true)

        expect(shell['canTransferNamespaceFiles']()).toBe(true)
      })

      it('is offered on the project files to a namespace admin, or to an admin of that project', () => {
        const { projects, shell } = open()
        expect(shell['canTransferProjectFiles']()).toBe(true) // ADMIN of p-1

        projects.projects.set([
          { id: 'p-1', namespaceId: 'ns-1', name: 'Alpha', accessible: true, role: 'MEMBER' },
        ] as never)
        expect(shell['canTransferProjectFiles']()).toBe(false)

        projects.isNamespaceAdmin.set(true)
        expect(shell['canTransferProjectFiles']()).toBe(true)
      })

      it('opens the dialog on a project file, naming the project it is in', () => {
        const { shell } = open()

        shell['onTransferRequested']({ scope: PROJECT_SCOPE, path: 'MEMORY.md' })

        expect(shell['fileToMove']()).toEqual({
          from: { scope: 'PROJECT', ownerId: 'p-1', label: 'Project files · Alpha' },
          path: 'MEMORY.md',
        })
      })

      it('opens the dialog on a namespace file, naming the namespace', () => {
        const { shell } = open()

        shell['onTransferRequested']({ scope: NAMESPACE, path: 'docs/a.md' })

        expect(shell['fileToMove']()).toEqual({
          from: { scope: 'NAMESPACE', ownerId: 'ns-1', label: 'Namespace files · Acme' },
          path: 'docs/a.md',
        })
      })

      it('never opens it on a case file', () => {
        const { shell } = open()

        shell['onTransferRequested']({ scope: CASE, path: 'a.md' })

        expect(shell['fileToMove']()).toBeNull()
      })

      it('offers a namespace admin the namespace files and the other projects, from a project file', () => {
        const { projects, shell } = open()
        projects.isNamespaceAdmin.set(true)
        shell['onTransferRequested']({ scope: PROJECT_SCOPE, path: 'MEMORY.md' })

        expect(
          shell['moveFilePlaces']().map(
            (place: { scope: string; ownerId: string }) => `${place.scope}:${place.ownerId}`
          )
        ).toEqual(['NAMESPACE:ns-1', 'PROJECT:p-2'])
      })

      it('reloads both places after a move, and closes the viewer on the file that moved', () => {
        const { state, shell } = open()
        const refreshProject = jest.spyOn(state, 'refreshProject')
        const refreshNamespace = jest.spyOn(state, 'refreshNamespace')
        shell['onTransferRequested']({ scope: PROJECT_SCOPE, path: 'MEMORY.md' })
        shell['selectedFile'].set({ scope: PROJECT_SCOPE, path: 'MEMORY.md' })

        shell['onFileMoved']({
          from: shell['fileToMove']().from,
          to: { scope: 'NAMESPACE', ownerId: 'ns-1', label: 'Namespace files' },
          path: 'MEMORY.md',
        })

        expect(refreshProject).toHaveBeenCalled()
        expect(refreshNamespace).toHaveBeenCalled()
        expect(shell['fileToMove']()).toBeNull()
        expect(shell['selectedFile']()).toBeNull()
      })
    })

    it('hides the section when the server refuses the project', () => {
      const { fixture, state, projectApi } = setupWithProject()
      projectApi.browse.mockReturnValue(throwError(() => ({ status: 404 })))
      state.selectProject('p-1')
      fixture.detectChanges()

      expect(
        (fixture.nativeElement as HTMLElement).querySelector('[data-track="ExchangeDrawer-projectSection"]')
      ).toBeNull()
      fixture.destroy()
    })

    it('browses into a project folder through the project calls only', () => {
      const { fixture, state, projectApi, api } = setupWithProject()
      state.selectProject('p-1')
      fixture.detectChanges()
      api.browseNamespaceFilesExchange.mockClear()

      fixture.debugElement
        .query(By.directive(ExchangeDrawerComponent))
        .componentInstance.folderOpened.emit({ scope: PROJECT_SCOPE, path: 'docs' })

      expect(projectApi.browse).toHaveBeenLastCalledWith('p-1', 'docs', 0, undefined, 'NAME')
      expect(api.browseNamespaceFilesExchange).not.toHaveBeenCalled()
      fixture.destroy()
    })

    it('uploads to the project, not the namespace', async () => {
      const { fixture, state, projectApi } = setupWithProject()
      state.selectProject('p-1')
      fixture.detectChanges()

      await fixture.componentInstance['onUpload']({ scope: PROJECT_SCOPE, files: [new File(['x'], 'a.md')] })

      expect(projectApi.upload).toHaveBeenCalledWith('p-1', expect.any(File), undefined)
      fixture.destroy()
    })
  })
})

describe('ExchangeShellComponent zip archives', () => {
  // The chosen sort is persisted: an earlier test of this file may have left MODIFIED behind.
  beforeEach(() => localStorage.clear())

  const inArchive = (path: string, extra: object = {}) => ({
    path,
    name: path.split('/').pop()!,
    filename: path.split('/').pop()!,
    size: 10,
    lastModified: '2026-01-01T00:00:00Z',
    directory: false,
    ...extra,
  })
  const archiveListing = (entries: ReturnType<typeof inArchive>[], capability = 'READ_WRITE') => ({
    ...listing,
    capability,
    entries,
    totalEntries: entries.length,
  })
  const zip = { path: 'docs/report.zip', name: 'report.zip', filename: 'report.zip', directory: false, size: 5 }

  function setup(capability = 'READ_WRITE') {
    // The listings echo the requested folder, as the server does: the browsed path comes from the answer.
    const api = {
      browseCaseFilesExchange: jest
        .fn()
        .mockImplementation((_id: string, path: string) => of({ ...archiveListing([zip], capability), path })),
      browseNamespaceFilesExchange: jest.fn().mockReturnValue(of(listing)),
      getCaseFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getNamespaceFilesManifestExchange: jest.fn().mockReturnValue(of({ files: [] })),
      getCaseFileContentExchange: jest.fn().mockReturnValue(of({ content: 'real', etag: 'r1' })),
      getNamespaceFileContentExchange: jest.fn().mockReturnValue(of({ content: 'real', etag: 'r2' })),
      downloadCaseFileExchange: jest.fn().mockReturnValue(of(new Blob(['real']))),
      deleteCaseFileExchange: jest.fn().mockReturnValue(of({ success: true })),
      updateCaseFileContentExchange: jest.fn(),
    }
    const archiveApi = {
      browse: jest
        .fn()
        .mockImplementation((_scope: string, _id: string, _archive: string, path: string) =>
          of({ ...archiveListing([inArchive('sub/n.md')], capability), path })
        ),
      content: jest.fn().mockReturnValue(of({ content: 'inside', etag: 'a1', size: 6 })),
      download: jest.fn().mockReturnValue(of(new Blob(['png']))),
      extract: jest.fn().mockReturnValue(of({ path: 'docs/report', name: 'report', directory: true })),
    }
    TestBed.configureTestingModule({
      imports: [ExchangeShellComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { queryParams: new BehaviorSubject({ ns: 'ns-1', case: 'c-1' }) } },
        { provide: ExchangeControllerService, useValue: api },
        { provide: ExchangeArchiveApiService, useValue: archiveApi },
        { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
      ],
    })
    const fixture = TestBed.createComponent(ExchangeShellComponent)
    fixture.componentRef.setInput('active', true)
    fixture.detectChanges()
    const drawer = fixture.debugElement.query(By.directive(ExchangeDrawerComponent)).componentInstance
    return {
      fixture,
      shell: fixture.componentInstance,
      api,
      archiveApi,
      drawer,
      state: TestBed.inject(ExchangeStateService),
    }
  }

  it('opens a zip of the listing as a folder, browsing it through the archive service', () => {
    const { fixture, drawer, archiveApi, api } = setup()
    api.browseCaseFilesExchange.mockClear()

    drawer.folderOpened.emit({ scope: CASE, path: '', archive: 'docs/report.zip' })
    fixture.detectChanges()

    expect(archiveApi.browse).toHaveBeenCalledWith('cases', 'c-1', 'docs/report.zip', '', 0, 'NAME')
    expect(api.browseCaseFilesExchange).not.toHaveBeenCalled()
    expect(fixture.nativeElement.textContent).toContain('Archive · read-only')
  })

  it('reads an entry of the archive through the archive service, with the archive in the ref', () => {
    const { shell, archiveApi, api, state } = setup()
    state.browseCase('', 'docs/report.zip')
    const ref = { scope: CASE, path: 'sub/n.md', archive: 'docs/report.zip' }

    shell['onFileSelected'](ref)

    expect(archiveApi.content).toHaveBeenCalledWith('cases', 'c-1', 'docs/report.zip', 'sub/n.md')
    expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
    expect(shell['selectedContent']()).toBe('inside')
    expect(shell['selectedFile']()).toEqual(ref)
  })

  it('previews an image of the archive from the archive download', () => {
    // jsdom does not implement URL.createObjectURL / revokeObjectURL: assign them, then restore the originals.
    const originalCreate = URL.createObjectURL
    const originalRevoke = URL.revokeObjectURL
    const create = jest.fn().mockReturnValue('blob:preview')
    URL.createObjectURL = create
    URL.revokeObjectURL = jest.fn()
    try {
      const { shell, archiveApi, api, state } = setup()
      archiveApi.browse.mockReturnValue(of(archiveListing([inArchive('img/p.png')])))
      state.browseCase('img', 'docs/report.zip')

      shell['onFileSelected']({ scope: CASE, path: 'img/p.png', archive: 'docs/report.zip' })

      expect(archiveApi.download).toHaveBeenCalledWith('cases', 'c-1', 'docs/report.zip', 'img/p.png')
      expect(api.downloadCaseFileExchange).not.toHaveBeenCalled()
      expect(create).toHaveBeenCalled()
    } finally {
      URL.createObjectURL = originalCreate
      URL.revokeObjectURL = originalRevoke
    }
  })

  it('never makes an entry of an archive editable, whatever the rights', () => {
    const { shell, state } = setup('READ_WRITE')
    state.browseCase('', 'docs/report.zip')

    shell['onFileSelected']({ scope: CASE, path: 'sub/n.md', archive: 'docs/report.zip' })

    expect(shell['canEditSelected']()).toBe(false)
  })

  it('looks an entry of an archive up in the archive listing only', () => {
    const { shell, archiveApi, api } = setup()
    // Not browsing that archive: the entry is unlisted, so a list click rule refuses it and nothing is read.
    shell['onFileSelected']({ scope: CASE, path: 'sub/n.md', archive: 'other.zip' })

    expect(shell['canViewSelected']()).toBe(false)
    expect(archiveApi.content).not.toHaveBeenCalled()
    expect(api.getCaseFileContentExchange).not.toHaveBeenCalled()
  })

  it('downloads an entry of the archive with its archive', async () => {
    const { shell, archiveApi } = setup()
    jest
      .spyOn(TestBed.inject(ExchangeStateService) as unknown as { saveBlob: () => void }, 'saveBlob')
      .mockImplementation(() => undefined)

    await shell['onDownload']({ scope: CASE, path: 'img/p.png', archive: 'docs/report.zip' })

    expect(archiveApi.download).toHaveBeenCalledWith('cases', 'c-1', 'docs/report.zip', 'img/p.png')
  })

  it('extracts, then shows the new folder instead of the archive', async () => {
    const { fixture, shell, archiveApi, state } = setup()
    state.browseCase('', 'docs/report.zip')

    await shell['onExtract']({ scope: CASE, path: 'docs/report.zip' })
    fixture.detectChanges()

    expect(archiveApi.extract).toHaveBeenCalledWith('cases', 'c-1', 'docs/report.zip')
    expect(state.caseBrowseArchive()).toBeNull()
    expect(state.caseBrowsePath()).toBe('docs/report')
    expect(shell['actionError']()).toBeNull()
  })

  it('says why an extraction failed', async () => {
    const { shell, archiveApi } = setup()
    archiveApi.extract.mockReturnValue(throwError(() => ({ status: 409 })))

    await shell['onExtract']({ scope: CASE, path: 'docs/report.zip' })

    expect(shell['actionError']()).toBe('A folder named "report" already exists.')
  })

  it('does not extract on a forbidden scope', async () => {
    const { fixture, shell, api, archiveApi, state } = setup()
    api.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 403 })))
    state.refreshCase()
    fixture.detectChanges()

    await shell['onExtract']({ scope: CASE, path: 'docs/report.zip' })

    expect(archiveApi.extract).not.toHaveBeenCalled()
  })

  it('closes the viewer of an entry when its archive is deleted', async () => {
    const { shell, state } = setup()
    state.browseCase('', 'docs/report.zip')
    shell['onFileSelected']({ scope: CASE, path: 'sub/n.md', archive: 'docs/report.zip' })
    expect(shell['selectedFile']()).not.toBeNull()

    shell['onDeleteRequest']({ scope: CASE, path: 'docs/report.zip' })
    await shell['onConfirmDelete']()

    expect(shell['selectedFile']()).toBeNull()
  })

  it('does not treat the same path of another archive as the open file', () => {
    const { shell, state } = setup()
    state.browseCase('', 'docs/report.zip')
    shell['onFileSelected']({ scope: CASE, path: 'sub/n.md', archive: 'docs/report.zip' })

    shell['onFileSelected']({ scope: CASE, path: 'sub/n.md', archive: 'other.zip' })

    expect(shell['selectedFile']()).toEqual({ scope: CASE, path: 'sub/n.md', archive: 'other.zip' })
  })
})
