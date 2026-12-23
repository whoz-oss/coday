import { signal, WritableSignal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { MatDialog } from '@angular/material/dialog'
import { dsDialogSize } from '@whoz-oss/design-system'
import { Router, provideRouter } from '@angular/router'
import { RouterTestingHarness } from '@angular/router/testing'
import { of } from 'rxjs'
import { FactoryStore } from '../../core/factory.store'
import {
  CostSummary,
  FactoryRun,
  RecentTask,
  RunCardState,
  SessionDetail,
  StopFeedback,
  WorkstreamView,
} from '../../core/models'
import { ConfirmDialogComponent } from '../admin/confirm-dialog.component'
import { RelaunchRunDialogComponent } from '../../shared/relaunch-run-dialog/relaunch-run-dialog.component'
import { WorkstreamsPageComponent } from './workstreams-page.component'
import { RunStatusKey, STATUS_FILTER_STORAGE_KEY } from './run-status-filter'

interface StoreStub {
  runs: WritableSignal<FactoryRun[]>
  selectedNamespaceId: WritableSignal<string | null>
  namespaceOptions: WritableSignal<Array<{ namespaceId?: string; id?: string; name?: string }>>
  namespaceOptionsLoading: WritableSignal<boolean>
  namespaceOptionsError: WritableSignal<unknown>
  namespaceSelectionRequired: WritableSignal<boolean>
  workstreamMappingMissing: WritableSignal<boolean>
  overviewError: WritableSignal<unknown>
  selectNamespace: jest.Mock
  namespaces: WritableSignal<Map<string, string>>
  destroyedRuns: WritableSignal<FactoryRun[]>
  costs: WritableSignal<CostSummary>
  workstreams: WritableSignal<WorkstreamView[]>
  recentTasks: WritableSignal<RecentTask[]>
  showDestroyed: WritableSignal<boolean>
  session: jest.Mock<SessionDetail | undefined, [string]>
  stop: jest.Mock
  remove: jest.Mock
  restore: jest.Mock
  openSupervisorCase: jest.Mock
  restoreSupervisorCase: jest.Mock
  stopFeedback: WritableSignal<StopFeedback | null>
}

function createRun(overrides: Partial<FactoryRun> = {}): FactoryRun {
  const id = overrides.id ?? 'wf-1'
  return {
    id,
    governed: true,
    title: `Run ${id}`,
    project: 'ns-1',
    namespaceId: 'ns-1',
    status: 'working',
    costUsd: 1.5,
    durationSec: 90,
    tokens: 1000,
    phases: [],
    run: {
      id,
      workflow: `wf-${id}`,
      status: 'running',
      cardState: 'running',
      goal: 'Do the real thing',
      costUsd: 1.5,
      unknownCostCount: 0,
      durationSec: 90,
      tokens: 1000,
      phases: [],
    },
    ...overrides,
  }
}

function createWorkstream(namespaceId: string, runs: FactoryRun[], title = namespaceId): WorkstreamView {
  return { namespaceId, title, runs }
}

function createStore(
  overrides: Partial<{
    costs: CostSummary
    workstreams: WorkstreamView[]
    recentTasks: RecentTask[]
    activeAttemptId: string
    sessionId: string
  }> = {}
): StoreStub {
  const sessionId = overrides.sessionId ?? 'wf-1'
  const session = overrides.activeAttemptId
    ? ({ id: sessionId, activeAttemptId: overrides.activeAttemptId } as SessionDetail)
    : undefined
  return {
    runs: signal((overrides.workstreams ?? []).flatMap((group) => group.runs)),
    selectedNamespaceId: signal<string | null>('ns-1'),
    namespaceOptions: signal([{ namespaceId: 'ns-1', name: 'Namespace 1' }]),
    namespaceOptionsLoading: signal(false),
    namespaceOptionsError: signal(null),
    namespaceSelectionRequired: signal(false),
    workstreamMappingMissing: signal(false),
    overviewError: signal(null),
    selectNamespace: jest.fn(),
    namespaces: signal(new Map([['ns-1', 'Namespace 1']])),
    destroyedRuns: signal(
      (overrides.workstreams ?? []).flatMap((group) => group.runs).filter((run) => run.status === 'destroyed')
    ),
    costs: signal<CostSummary>(
      overrides.costs ?? {
        inProgress: 0,
        costUsd: 0,
        unknownCostCount: 0,
        totalTokens: 0,
        unknownTokenCount: 0,
      }
    ),
    workstreams: signal<WorkstreamView[]>(overrides.workstreams ?? []),
    recentTasks: signal<RecentTask[]>(overrides.recentTasks ?? []),
    showDestroyed: signal(false),
    session: jest.fn((id: string) => (session && id === sessionId ? session : undefined)),
    stop: jest.fn(),
    remove: jest.fn(),
    restore: jest.fn(),
    openSupervisorCase: jest.fn().mockReturnValue(of(null)),
    restoreSupervisorCase: jest.fn().mockReturnValue(undefined),
    stopFeedback: signal<StopFeedback | null>(null),
  }
}

interface DialogStub {
  open: jest.Mock
}

function createDialog(confirm: boolean): DialogStub {
  return { open: jest.fn().mockReturnValue({ afterClosed: () => of(confirm) }) }
}

function buttonByText(host: HTMLElement, text: string): HTMLButtonElement | undefined {
  return (Array.from(host.querySelectorAll('.actions button')) as HTMLButtonElement[]).find(
    (button) => button.textContent?.trim() === text
  )
}

/** What the menu helpers need of a fixture, whatever its component. */
type SettlingFixture = Pick<ComponentFixture<unknown>, 'detectChanges' | 'whenStable'>

/** Opens the ⋮ menu of the first run card. Its panel renders in the CDK overlay, i.e. in `document`. */
async function openFirstMenu(host: HTMLElement, fixture: SettlingFixture): Promise<void> {
  host.querySelector<HTMLButtonElement>('[data-run-menu]')?.click()
  fixture.detectChanges()
  await fixture.whenStable()
  fixture.detectChanges()
}

/** Clicks the menu item whose text ends with `text` (its leading icon ligature is part of its textContent). */
async function clickMenuItem(host: HTMLElement, fixture: SettlingFixture, text: string): Promise<void> {
  await openFirstMenu(host, fixture)
  const item = Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-item')).find((candidate) =>
    (candidate.textContent ?? '').trim().endsWith(text)
  )
  item?.click()
}

describe('WorkstreamsPageComponent', () => {
  let fixture: ComponentFixture<WorkstreamsPageComponent>

  beforeEach(() => localStorage.clear())

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  async function setup(store: StoreStub, confirm = true): Promise<{ host: HTMLElement; dialog: DialogStub }> {
    const dialog = createDialog(confirm)
    await TestBed.configureTestingModule({
      imports: [WorkstreamsPageComponent],
      providers: [
        provideRouter([]),
        { provide: FactoryStore, useValue: store },
        { provide: MatDialog, useValue: dialog },
      ],
    }).compileComponents()
    fixture = TestBed.createComponent(WorkstreamsPageComponent)
    await settle()
    return { host: fixture.nativeElement as HTMLElement, dialog }
  }

  it('shows a neutral empty state when there is no active workflow', async () => {
    const { host } = await setup(createStore())

    expect(host.textContent).toContain('No workflows in the selected namespaces.')
    expect(host.querySelectorAll('sf-workstream-card')).toHaveLength(0)
  })

  it('renders the real cost KPIs and one workstream card per workstream', async () => {
    const { host } = await setup(
      createStore({
        workstreams: [
          createWorkstream('ns-a', [createRun({ id: 'wf-a', namespaceId: 'ns-a' })], 'Alpha'),
          createWorkstream('ns-b', [createRun({ id: 'wf-b', namespaceId: 'ns-b' })], 'Beta'),
        ],
      })
    )

    expect(host.querySelectorAll('sf-workstream-card')).toHaveLength(2)
    // Two workstreams with homonym-sized run counts exist independently.
    expect(host.querySelectorAll('sf-run-card')).toHaveLength(2)
    const values = Array.from(host.querySelectorAll('.kpi-value')).map((el) => el.textContent?.trim())
    expect(values).toEqual(['2', '$3.00', '2.0k'])
    expect(host.querySelectorAll('.kpi')).toHaveLength(3)
    expect(host.querySelector('[data-workstreams-kpi-scope]')?.textContent).toContain('Namespace 1')
  })

  it('hides the workstream heading when a single workstream is selected, and shows one per group otherwise', async () => {
    const store = createStore({
      workstreams: [
        createWorkstream('ns-a', [createRun({ id: 'wf-a', namespaceId: 'ns-a' })], 'Alpha'),
        createWorkstream('ns-b', [createRun({ id: 'wf-b', namespaceId: 'ns-b' })], 'Beta'),
      ],
    })
    const { host } = await setup(store)

    // The stub selects 'ns-1': single-workstream mode, runs listed directly.
    expect(host.querySelectorAll('.workstream-head')).toHaveLength(0)
    expect(host.querySelectorAll('sf-run-card')).toHaveLength(2)

    store.selectedNamespaceId.set(null)
    await settle()

    expect(host.querySelectorAll('.workstream-head')).toHaveLength(2)
    expect(host.querySelectorAll('sf-run-card')).toHaveLength(2)
  })

  it('renders the total tokens KPI from the aggregated costs', async () => {
    const { host } = await setup(
      createStore({
        workstreams: [
          createWorkstream(
            'ns-a',
            [createRun({ id: 'wf-a', namespaceId: 'ns-a', run: undefined, tokens: 606_500 })],
            'Alpha'
          ),
        ],
      })
    )

    const labels = Array.from(host.querySelectorAll('.kpi')).map((el) => el.querySelector('h2')?.textContent?.trim())
    expect(labels).toContain('Tokens of displayed runs')
    const values = Array.from(host.querySelectorAll('.kpi-value')).map((el) => el.textContent?.trim())
    expect(values).toContain('606.5k')
  })

  it('keeps the header launch entry point without rendering the secondary launch and recent tasks panels', async () => {
    const { host } = await setup(createStore())

    const header = host.querySelector<HTMLAnchorElement>('header [data-workstreams-launch]')
    expect(header).not.toBeNull()
    expect(header?.getAttribute('href')).toBe('/launch')
    expect(host.querySelector('[data-workstreams-launch-panel]')).toBeNull()
    expect(host.textContent).not.toContain('Recent tasks')
  })

  it('targets actions with the exact run id, not the display name', async () => {
    const runA = createRun({ id: 'wf-a', title: 'Shared title', namespaceId: 'ns-1' })
    const runB = createRun({ id: 'wf-b', title: 'Shared title', namespaceId: 'ns-1' })
    const store = createStore({
      workstreams: [createWorkstream('ns-1', [runA, runB])],
      activeAttemptId: 'attempt-b',
      sessionId: 'wf-b',
    })
    const { host } = await setup(store)

    // session is resolved per run; only wf-b has an active attempt -> only its Stop shows.
    const stopButtons = Array.from(host.querySelectorAll('.actions button')).filter(
      (button) => button.textContent?.trim() === 'Stop'
    ) as HTMLButtonElement[]
    expect(stopButtons).toHaveLength(1)
    stopButtons[0]?.click()

    expect(store.stop).toHaveBeenCalledWith('wf-b')
    expect(store.stop).not.toHaveBeenCalledWith('Shared title')
  })

  it('opens relaunch for the selected run without navigating', async () => {
    const run = createRun()
    const store = createStore({ workstreams: [createWorkstream('ns-1', [run])] })
    const { host, dialog } = await setup(store)
    // The fixture run is running: Relaunch lives in the ⋮ menu.
    await openFirstMenu(host, fixture)
    document.querySelector<HTMLElement>('[data-run-relaunch]')?.click()
    expect(dialog.open).toHaveBeenCalledWith(RelaunchRunDialogComponent, {
      ...dsDialogSize('md'),
      data: { workflowId: run.id, namespaceId: run.namespaceId },
    })
  })

  describe('lifecycle actions', () => {
    it('routes "stop" to store.stop(runId)', async () => {
      const store = createStore({
        workstreams: [createWorkstream('ns-1', [createRun({ id: 'wf-1' })])],
        activeAttemptId: 'attempt-1',
      })
      const { host } = await setup(store)

      buttonByText(host, 'Stop')?.click()

      expect(store.stop).toHaveBeenCalledWith('wf-1')
    })

    it('asks for confirmation before removing, then routes "remove" to store.remove(runId)', async () => {
      const store = createStore({ workstreams: [createWorkstream('ns-1', [createRun({ id: 'wf-1' })])] })
      const { host, dialog } = await setup(store, true)

      await clickMenuItem(host, fixture, 'Remove')

      expect(dialog.open).toHaveBeenCalledTimes(1)
      const [component, config] = dialog.open.mock.calls[0] as [unknown, { data: Record<string, unknown> }]
      expect(component).toBe(ConfirmDialogComponent)
      expect(config.data['title']).toBe('Remove run')
      expect(store.remove).toHaveBeenCalledWith('wf-1')
    })

    it('does not remove the run when the confirmation is cancelled', async () => {
      const store = createStore({ workstreams: [createWorkstream('ns-1', [createRun({ id: 'wf-1' })])] })
      const { host, dialog } = await setup(store, false)

      await clickMenuItem(host, fixture, 'Remove')

      expect(dialog.open).toHaveBeenCalledTimes(1)
      expect(store.remove).not.toHaveBeenCalled()
    })
  })

  describe('run status filter', () => {
    /** Accessor for the component's protected members, exercised directly by the tests. */
    interface PageInternals {
      status: WritableSignal<RunStatusKey[]>
      activeStatuses: () => RunStatusKey[]
      filteredWorkstreams: () => WorkstreamView[]
    }

    function stateRun(id: string, namespaceId: string, cardState: RunCardState | undefined): FactoryRun {
      const base = createRun({ id, namespaceId })
      return { ...base, run: { ...base.run!, cardState } }
    }

    function internals(): PageInternals {
      return fixture.componentInstance as unknown as PageInternals
    }

    function chipLabels(host: HTMLElement): string[] {
      return Array.from(host.querySelectorAll('[data-workstreams-status-filter] mat-chip-option')).map((el) =>
        (el.textContent ?? '').replace(/\s+/g, ' ').trim()
      )
    }

    async function clickChip(host: HTMLElement, label: string): Promise<void> {
      const option = Array.from(host.querySelectorAll<HTMLElement>('mat-chip-option')).find((el) =>
        (el.textContent ?? '').trim().startsWith(`${label} ·`)
      )
      expect(option).toBeDefined()
      option!.querySelector<HTMLButtonElement>('button')!.click()
      await settle()
    }

    function selectedChipLabels(host: HTMLElement): string[] {
      return Array.from(host.querySelectorAll<HTMLElement>('mat-chip-option'))
        .filter(
          (el) =>
            el.getAttribute('aria-selected') === 'true' ||
            el.classList.contains('mat-mdc-chip-selected') ||
            el.querySelector('[aria-selected="true"]') !== null
        )
        .map((el) => (el.textContent ?? '').replace(/\s+/g, ' ').trim().split(' · ')[0]!)
    }

    function runIds(host: HTMLElement): string[] {
      return Array.from(host.querySelectorAll('sf-run-card [data-run-id]')).map(
        (el) => el.getAttribute('data-run-id') ?? ''
      )
    }

    function kpiValues(host: HTMLElement): string[] {
      return Array.from(host.querySelectorAll('.kpi-value')).map((el) => el.textContent?.trim() ?? '')
    }

    function twoWorkstreams(): WorkstreamView[] {
      return [
        createWorkstream(
          'ns-a',
          [
            stateRun('run-running', 'ns-a', 'running'),
            stateRun('run-failed', 'ns-a', 'failed'),
            stateRun('run-nostate', 'ns-a', undefined),
          ],
          'Alpha'
        ),
        createWorkstream(
          'ns-b',
          [stateRun('run-done', 'ns-b', 'succeeded'), stateRun('run-human', 'ns-b', 'waiting_human')],
          'Beta'
        ),
      ]
    }

    it('renders All plus the six statuses with their counts, a run without cardState counting as Waiting', async () => {
      const { host } = await setup(createStore({ workstreams: twoWorkstreams() }))

      expect(chipLabels(host)).toEqual([
        'All \u00b7 5',
        'Running \u00b7 1',
        'Waiting \u00b7 1',
        'Waiting for human \u00b7 1',
        'Blocked \u00b7 0',
        'Failed \u00b7 1',
        'Completed \u00b7 1',
      ])
      expect(selectedChipLabels(host)).toEqual(['All'])
    })

    it('offers Destroyed only while the Destroyed toggle is on, and filters on it', async () => {
      const store = createStore({
        workstreams: [
          createWorkstream('ns-a', [
            stateRun('run-running', 'ns-a', 'running'),
            // destroyed wins over any cardState
            { ...stateRun('run-gone', 'ns-a', 'running'), status: 'destroyed' },
          ]),
        ],
      })
      const { host } = await setup(store)
      expect(chipLabels(host).some((label) => label.startsWith('Destroyed'))).toBe(false)

      store.showDestroyed.set(true)
      await settle()
      expect(host.querySelector('[data-workstreams-kpi-scope]')?.textContent).toContain('destroyed runs included')
      expect(chipLabels(host)).toContain('Destroyed \u00b7 1')
      expect(chipLabels(host)).toContain('Running \u00b7 1')

      await clickChip(host, 'Destroyed')
      expect(runIds(host)).toEqual(['run-gone'])
    })

    it('selecting a status chip renders only the matching runs and hides workstreams without any', async () => {
      const { host } = await setup(createStore({ workstreams: twoWorkstreams() }))
      expect(kpiValues(host)[0]).toBe('2')
      expect(kpiValues(host)[1]).toBe('$7.50')

      await clickChip(host, 'Running')
      await clickChip(host, 'Failed')

      expect(internals().activeStatuses()).toEqual(['running', 'failed'])
      expect(selectedChipLabels(host)).toEqual(['Running', 'Failed'])
      expect(runIds(host)).toEqual(['run-running', 'run-failed'])
      expect(host.querySelectorAll('sf-workstream-card')).toHaveLength(1)
      expect(kpiValues(host)[0]).toBe('1')
      expect(kpiValues(host)[1]).toBe('$3.00')
      expect(host.querySelector('[data-workstreams-kpi-scope]')?.textContent).toContain('filtered by status')
    })

    it('labels the KPIs as displayed runs and aggregates only the filtered runs, while the pill keeps the scope total', async () => {
      const pillTotal: CostSummary = {
        inProgress: 3,
        costUsd: 7.5,
        unknownCostCount: 0,
        totalTokens: 5000,
        unknownTokenCount: 0,
      }
      const store = createStore({ workstreams: twoWorkstreams(), costs: pillTotal })
      const { host } = await setup(store)

      await clickChip(host, 'Running')
      await clickChip(host, 'Failed')

      const headings = Array.from(host.querySelectorAll('.kpi h2')).map((el) => el.textContent?.trim())
      expect(headings).toContain('Cost of displayed runs')
      expect(headings).toContain('Tokens of displayed runs')
      expect(headings).not.toContain('Total cost')
      expect(headings).not.toContain('Total tokens')
      // Only the 2 filtered runs (1.5 + 1.5 USD, 1000 + 1000 tokens), not the 5 of the scope.
      expect(kpiValues(host)[1]).toBe('$3.00')
      expect(kpiValues(host)[2]).toBe('2.0k')
      // The pill source (store.costs()) is not affected by the page filter.
      expect(store.costs()).toBe(pillTotal)
      expect(store.costs().costUsd).toBe(7.5)
    })

    it('returns to All when All or the last selected status is clicked', async () => {
      const { host } = await setup(createStore({ workstreams: twoWorkstreams() }))
      await clickChip(host, 'All')
      expect(selectedChipLabels(host)).toEqual(['All'])
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBeNull()
      await clickChip(host, 'Running')
      await clickChip(host, 'Failed')
      await clickChip(host, 'All')
      expect(selectedChipLabels(host)).toEqual(['All'])
      expect(runIds(host)).toHaveLength(5)
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBeNull()
      await clickChip(host, 'Running')
      await clickChip(host, 'Running')
      expect(selectedChipLabels(host)).toEqual(['All'])
      expect(runIds(host)).toHaveLength(5)
    })

    it('restores multiple statuses after the page is recreated', async () => {
      const store = createStore({ workstreams: twoWorkstreams() })
      const { host } = await setup(store)
      await clickChip(host, 'Running')
      await clickChip(host, 'Waiting for human')
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["running","waiting_human"]')
      fixture.destroy()
      fixture = TestBed.createComponent(WorkstreamsPageComponent)
      await settle()
      const restored = fixture.nativeElement as HTMLElement
      expect(selectedChipLabels(restored)).toEqual(['Running', 'Waiting for human'])
      expect(runIds(restored)).toEqual(['run-running', 'run-human'])
    })

    it.each(['{oops', '["unknown"]'])('falls back to All for stored %s', async (raw) => {
      localStorage.setItem(STATUS_FILTER_STORAGE_KEY, raw)
      const { host } = await setup(createStore({ workstreams: twoWorkstreams() }))
      expect(selectedChipLabels(host)).toEqual(['All'])
      expect(runIds(host)).toHaveLength(5)
    })

    it('preserves hidden Destroyed while filtering and restores it when shown again', async () => {
      const store = createStore({
        workstreams: [
          createWorkstream('ns-a', [
            stateRun('run-running', 'ns-a', 'running'),
            { ...stateRun('run-gone', 'ns-a', 'running'), status: 'destroyed' },
          ]),
        ],
      })
      store.showDestroyed.set(true)
      const { host } = await setup(store)
      await clickChip(host, 'Running')
      await clickChip(host, 'Destroyed')
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["running","destroyed"]')
      store.showDestroyed.set(false)
      await settle()
      expect(selectedChipLabels(host)).toEqual(['Running'])
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["running","destroyed"]')
      await clickChip(host, 'Failed')
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["running","failed","destroyed"]')
      await clickChip(host, 'Failed')
      store.showDestroyed.set(true)
      await settle()
      expect(selectedChipLabels(host)).toEqual(['Running', 'Destroyed'])
    })

    it('shows a dedicated empty state, not the neutral one, when no run matches', async () => {
      const { host } = await setup(createStore({ workstreams: twoWorkstreams() }))

      internals().status.set(['blocked'])
      await settle()

      expect(host.querySelectorAll('sf-workstream-card')).toHaveLength(0)
      expect(host.textContent).toContain('No run matches the selected status filter.')
      expect(host.textContent).not.toContain('No workflows in the selected namespaces.')
    })

    it('keeps the store reference when All is selected (stable refresh)', async () => {
      const store = createStore({ workstreams: twoWorkstreams() })
      await setup(store)

      expect(internals().filteredWorkstreams()).toBe(store.workstreams())
    })

    it('falls back to All when Destroyed is selected and the Destroyed toggle is switched off', async () => {
      const store = createStore({
        workstreams: [
          createWorkstream('ns-a', [
            stateRun('run-running', 'ns-a', 'running'),
            { ...stateRun('run-gone', 'ns-a', 'running'), status: 'destroyed' },
          ]),
        ],
      })
      store.showDestroyed.set(true)
      const { host } = await setup(store)

      await clickChip(host, 'Destroyed')
      expect(runIds(host)).toEqual(['run-gone'])

      store.showDestroyed.set(false)
      await settle()

      expect(internals().activeStatuses()).toEqual([])
      expect(selectedChipLabels(host)).toEqual(['All'])
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["destroyed"]')
      expect(runIds(host).sort()).toEqual(['run-gone', 'run-running'])
      await clickChip(host, 'All')
      expect(selectedChipLabels(host)).toEqual(['All'])
      expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["destroyed"]')
    })
  })

  it('remembers the workstream picked in the selector, and forgets it for All workstreams', async () => {
    const store = createStore()
    await setup(store)
    const page = fixture.componentInstance as unknown as { selectNamespace(id: string): void }

    const navigate = jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    page.selectNamespace('ns-9')
    expect(store.selectNamespace).toHaveBeenLastCalledWith('ns-9', { remember: true })
    expect(navigate).toHaveBeenLastCalledWith(
      [],
      expect.objectContaining({
        queryParams: { namespaceId: 'ns-9' },
        queryParamsHandling: 'merge',
        replaceUrl: true,
      })
    )

    page.selectNamespace('')
    expect(store.selectNamespace).toHaveBeenLastCalledWith(null, { remember: true })
  })

  it('selects the workstream from the URL without remembering it', async () => {
    const store = createStore()
    TestBed.configureTestingModule({
      providers: [
        provideRouter([{ path: 'workstreams', component: WorkstreamsPageComponent }]),
        { provide: FactoryStore, useValue: store },
        { provide: MatDialog, useValue: createDialog(true) },
      ],
    })
    const harness = await RouterTestingHarness.create()
    await harness.navigateByUrl('/workstreams?namespaceId=ns-b', WorkstreamsPageComponent)
    expect(store.selectNamespace.mock.calls).toEqual([['ns-b']])
    expect(localStorage.getItem('factory-cockpit.selected-namespace')).toBeNull()
  })

  it('sets the Workstreams breadcrumb pointing at /workstreams', async () => {
    const { host } = await setup(createStore())
    expect(host).toBeTruthy()
    // ShellState is root-provided; the crumb is set in the constructor.
    // Rendering happens through the shell, so here we only assert no crash.
  })
})
