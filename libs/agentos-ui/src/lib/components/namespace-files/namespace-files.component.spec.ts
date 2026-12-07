import { Component, input } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ActivatedRoute, convertToParamMap } from '@angular/router'
import { By } from '@angular/platform-browser'
import { ExchangeControllerService } from '@whoz-oss/agentos-api-client'
import { BehaviorSubject, of } from 'rxjs'
import { CaseWorkspaceService } from '../../services/case-workspace.service'
import { ExchangeStateService } from '../../services/exchange-state.service'
import { ExchangeShellComponent } from '../exchange-shell/exchange-shell.component'
import { NamespaceFilesComponent } from './namespace-files.component'

@Component({ selector: 'agentos-exchange-shell', standalone: true, template: '' })
class StubExchangeShellComponent {
  readonly namespaceId = input<string | null>(null)
  readonly mode = input<'drawer' | 'page'>('drawer')
  readonly active = input(false)
}

const listingOf = (path: string) => ({
  path,
  entries: [],
  totalEntries: 0,
  page: 0,
  pageSize: 100,
  hasMore: false,
  capability: 'READ_WRITE',
})

describe('NamespaceFilesComponent', () => {
  const api = {
    browseCaseFilesExchange: jest.fn(),
    browseNamespaceFilesExchange: jest.fn(),
    getCaseFilesManifestExchange: jest.fn(),
    getNamespaceFilesManifestExchange: jest.fn(),
  }
  let params: BehaviorSubject<ReturnType<typeof convertToParamMap>>

  beforeEach(() => {
    api.browseCaseFilesExchange.mockReset().mockImplementation((_id: string, path: string) => of(listingOf(path)))
    api.browseNamespaceFilesExchange.mockReset().mockImplementation((_id: string, path: string) => of(listingOf(path)))
    params = new BehaviorSubject(convertToParamMap({ namespaceId: 'ns-1' }))
    TestBed.configureTestingModule({
      imports: [NamespaceFilesComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { paramMap: params, parent: null, queryParams: new BehaviorSubject({}) } },
        { provide: ExchangeControllerService, useValue: api },
        { provide: CaseWorkspaceService, useValue: { watch: jest.fn(), enabled$: of(false) } },
      ],
    })
  })

  describe('with the shell stubbed', () => {
    beforeEach(() =>
      TestBed.overrideComponent(NamespaceFilesComponent, {
        remove: { imports: [ExchangeShellComponent] },
        add: { imports: [StubExchangeShellComponent] },
      })
    )

    it('renders the shell on the namespace of the route, in page mode', () => {
      const fixture = TestBed.createComponent(NamespaceFilesComponent)
      fixture.detectChanges()

      const shell = fixture.debugElement.query(By.directive(StubExchangeShellComponent))
        .componentInstance as StubExchangeShellComponent
      expect(shell.namespaceId()).toBe('ns-1')
      expect(shell.mode()).toBe('page')
      expect(shell.active()).toBe(true)
      expect(fixture.nativeElement.textContent).toContain('Files')
    })

    it('follows a namespace switch on the reused page', () => {
      const fixture = TestBed.createComponent(NamespaceFilesComponent)
      fixture.detectChanges()

      params.next(convertToParamMap({ namespaceId: 'ns-2' }))
      fixture.detectChanges()

      const shell = fixture.debugElement.query(By.directive(StubExchangeShellComponent))
        .componentInstance as StubExchangeShellComponent
      expect(shell.namespaceId()).toBe('ns-2')
    })

    it('has its own exchange state, not the root one', () => {
      const fixture = TestBed.createComponent(NamespaceFilesComponent)
      fixture.detectChanges()

      const own = fixture.debugElement.injector.get(ExchangeStateService)
      expect(own).not.toBe(TestBed.inject(ExchangeStateService))
    })
  })

  it('keeps its folder apart from the one of a case drawer using the root state', () => {
    const root = TestBed.inject(ExchangeStateService)
    root.initializeForCase('ns-1', 'c-1')
    root.browseNamespace('case-side')

    const fixture = TestBed.createComponent(NamespaceFilesComponent)
    fixture.detectChanges()
    const shell = fixture.debugElement.query(By.directive(ExchangeShellComponent))
    const own = shell.injector.get(ExchangeStateService)
    expect(own).not.toBe(root)
    expect(api.browseCaseFilesExchange).toHaveBeenCalledTimes(1) // the root one only

    own.browseNamespace('page-side')
    fixture.detectChanges()

    expect(own.namespaceBrowsePath()).toBe('page-side')
    expect(root.namespaceBrowsePath()).toBe('case-side')
    fixture.destroy()
  })
})
