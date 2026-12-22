import { TestBed } from '@angular/core/testing'
import { Router, provideRouter } from '@angular/router'
import { Observable, of } from 'rxjs'
import { DurableApiService } from '../../core/durable-api.service'
import { FALLBACK_SOURCE_KINDS } from '../../core/inspect'
import {
  InspectResult,
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_GITHUB_ACTIONS,
  KIND_GITHUB_ISSUES,
  KIND_JIRA,
  SourceKind,
  Watch,
  WatchInput,
  WatchSummary,
} from '../../core/models'
import { WatchFormComponent } from './watch-form.component'

const FACTORY_SOURCE = { id: 'fr-1', kind: KIND_FACTORY_RUNS, title: 'Factory executions', query: '', enabled: true }

function storedFactoryWatch(baseline: boolean | undefined): Watch {
  return {
    id: 'w-1',
    name: 'Factory failures',
    namespaceId: 'ns-1',
    origin: { kind: KIND_FACTORY_RUNS },
    sources: [FACTORY_SOURCE],
    schedule: { everyMinutes: 15, days: [] },
    rules: {
      minOccurrences: 1,
      criticalScore: 0.7,
      statuses: [],
      criticalServices: [],
      ignorePatterns: [],
      ...(baseline === undefined ? {} : { baseline }),
    },
    actions: {
      mode: 'ALERT',
      workflowType: 'bug-fix',
      maxWorkflowsPerSweep: 2,
      maxWorkflowsPerDay: 5,
      stormThreshold: 10,
      factoryScope: 'ALL',
    },
    status: 'ACTIVE',
    createdAt: '2026-11-01T10:00:00Z',
    updatedAt: '2026-11-01T10:00:00Z',
  }
}

interface ApiMock {
  sourceKinds: jest.Mock
  namespaces: jest.Mock
  agents: jest.Mock
  workflowTypes: jest.Mock
  factoryWorkstreams: jest.Mock
  detect: jest.Mock
  inspect: jest.Mock<Observable<InspectResult>, [SourceKind | undefined, string, string]>
  watch: jest.Mock<Observable<WatchSummary>, [string]>
  create: jest.Mock<Observable<Watch>, [WatchInput]>
  update: jest.Mock<Observable<Watch>, [string, WatchInput]>
}

function setup(stored?: Watch) {
  jest.useFakeTimers()
  const api: ApiMock = {
    sourceKinds: jest.fn(() => of(FALLBACK_SOURCE_KINDS)),
    namespaces: jest.fn(() => of([])),
    agents: jest.fn(() => of([])),
    workflowTypes: jest.fn(() => of([])),
    factoryWorkstreams: jest.fn(() => of([])),
    detect: jest.fn(() => of({ kind: null, label: null })),
    inspect: jest.fn(
      (kind: SourceKind | undefined, _url: string, _namespaceId: string): Observable<InspectResult> =>
        of({ origin: { kind }, sources: kind === KIND_FACTORY_RUNS ? [FACTORY_SOURCE] : [], ignored: [] })
    ),
    watch: jest.fn((_id: string) => of({ watch: stored } as WatchSummary)),
    create: jest.fn((_input: WatchInput) => of({ id: 'w-new' } as Watch)),
    update: jest.fn((_id: string, _input: WatchInput) => of({ id: 'w-1' } as Watch)),
  }
  TestBed.configureTestingModule({
    providers: [provideRouter([]), { provide: DurableApiService, useValue: api }],
  })
  const router = TestBed.inject(Router)
  jest.spyOn(router, 'navigate').mockResolvedValue(true)
  const fixture = TestBed.createComponent(WatchFormComponent)
  if (stored) fixture.componentRef.setInput('id', stored.id)
  fixture.detectChanges()
  const root = fixture.nativeElement as HTMLElement
  const form = fixture.componentInstance['form']
  const settle = (): void => {
    jest.runOnlyPendingTimers()
    fixture.detectChanges()
  }
  const selectKind = (kind: SourceKind): void => {
    fixture.componentInstance['selectKind'](kind)
    settle()
  }
  const baselineBox = (): HTMLInputElement | null =>
    root.querySelector<HTMLInputElement>('input[formControlName="baseline"]')
  const save = (): void => {
    fixture.componentInstance['save']()
    fixture.detectChanges()
  }
  return { api, fixture, root, form, settle, selectKind, baselineBox, save }
}

describe('WatchFormComponent baseline', () => {
  afterEach(() => jest.useRealTimers())

  describe('Factory executions watch', () => {
    it('shows an unchecked, explained checkbox by default, naming failures and what stays monitored', () => {
      const { selectKind, baselineBox, form, root } = setup()
      selectKind(KIND_FACTORY_RUNS)

      const box = baselineBox()
      expect(box).not.toBeNull()
      expect(box?.checked).toBe(false)
      expect(form.getRawValue().baseline).toBe(false)
      const text = root.textContent ?? ''
      expect(text).toContain('Ignore failures already present at the first check')
      expect(text).toContain('Off (default)')
      expect(text).toContain('for each Factory namespace')
      expect(text).toContain('in progress or waiting for a human stay monitored')
      expect(text).toContain('does not redo a namespace already read')
    })

    it('sends baseline false when the box is left unchecked', () => {
      const { api, selectKind, form, save, settle } = setup()
      selectKind(KIND_FACTORY_RUNS)
      form.patchValue({ name: 'Factory failures' })
      settle()
      save()

      expect(api.create).toHaveBeenCalledTimes(1)
      expect(api.create.mock.calls[0][0].rules.baseline).toBe(false)
    })

    it('sends baseline true only once the user ticked the box', () => {
      const { api, selectKind, baselineBox, form, save, settle, fixture } = setup()
      selectKind(KIND_FACTORY_RUNS)
      form.patchValue({ name: 'Factory failures' })
      baselineBox()?.click()
      fixture.detectChanges()
      settle()
      expect(baselineBox()?.checked).toBe(true)
      save()

      expect(api.create.mock.calls[0][0].rules.baseline).toBe(true)
    })

    it('says the choice in the collapsed Advanced summary', () => {
      const { selectKind, baselineBox, fixture, root } = setup()
      selectKind(KIND_FACTORY_RUNS)
      const summary = (): string => root.querySelector('details.advanced > summary')?.textContent ?? ''
      expect(summary()).toContain('failures already there at first read: treated')
      baselineBox()?.click()
      fixture.detectChanges()
      expect(summary()).toContain('failures already there at first read: ignored')
    })

    it('keeps the explicit selection of a stored watch when it is edited and saved', () => {
      const on = setup(storedFactoryWatch(true))
      expect(on.baselineBox()?.checked).toBe(true)
      on.save()
      expect(on.api.update).toHaveBeenCalledTimes(1)
      expect(on.api.update.mock.calls[0][0]).toBe('w-1')
      expect(on.api.update.mock.calls[0][1].rules.baseline).toBe(true)
    })

    it('reads a stored watch without the field (or with false) as unchecked, and saves false', () => {
      for (const stored of [undefined, false]) {
        TestBed.resetTestingModule()
        const off = setup(storedFactoryWatch(stored))
        expect(off.baselineBox()?.checked).toBe(false)
        off.save()
        expect(off.api.update.mock.calls[0][1].rules.baseline).toBe(false)
      }
    })
  })

  describe('other sources', () => {
    it('keeps the ticket checkbox, unchecked by default, with its own wording', () => {
      const { selectKind, baselineBox, root, form } = setup()
      selectKind(KIND_JIRA)
      expect(baselineBox()?.checked).toBe(false)
      expect(form.getRawValue().baseline).toBe(false)
      const text = root.textContent ?? ''
      expect(text).toContain('Ignore the tickets already there at start')
      expect(text).not.toContain('Ignore failures already present')
    })

    it('words the GitHub issues checkbox after issues, unchecked by default', () => {
      const { selectKind, baselineBox, root } = setup()
      selectKind(KIND_GITHUB_ISSUES)
      expect(baselineBox()?.checked).toBe(false)
      expect(root.textContent).toContain('Ignore the issues already there at start')
    })

    it('still sends the ticket choice as the form holds it', () => {
      const { api, selectKind, baselineBox, form, save, settle, fixture } = setup()
      selectKind(KIND_JIRA)
      form.patchValue({ name: 'Tickets', dashboard: 'project = SUP' })
      settle()
      baselineBox()?.click()
      fixture.detectChanges()
      save()
      expect(api.create.mock.calls[0][0].rules.baseline).toBe(true)
    })

    it('shows no baseline checkbox for Datadog and GitHub Actions and keeps their hidden default', () => {
      const { selectKind, baselineBox, form } = setup()
      for (const kind of [KIND_DATADOG, KIND_GITHUB_ACTIONS]) {
        selectKind(kind)
        expect(baselineBox()).toBeNull()
        expect(form.getRawValue().baseline).toBe(true)
      }
    })
  })
})
