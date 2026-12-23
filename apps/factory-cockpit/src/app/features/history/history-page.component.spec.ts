import { WritableSignal, computed, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { MatSelect } from '@angular/material/select'
import { MatSort } from '@angular/material/sort'
import { MatTableDataSource } from '@angular/material/table'
import { By } from '@angular/platform-browser'
import { provideNoopAnimations } from '@angular/platform-browser/animations'
import { provideRouter } from '@angular/router'
import { NamespaceOption } from '../../core/factory-api.service'
import { FactoryStore } from '../../core/factory.store'
import { FactoryRun, RunCardState } from '../../core/models'
import { RunStatusKey } from '../workstreams/run-status-filter'
import { HistoryPageComponent, STATUS_CHIP } from './history-page.component'

type Row = FactoryRun & {
  cost: number | null
  unknownCostCount: number | null
  statusKey: RunStatusKey
  statusLabel: string
}
type StatusFilter = 'all' | RunStatusKey

/** Accessor for the component's protected members, exercised directly by the tests. */
interface HistoryInternals {
  query: WritableSignal<string>
  status: WritableSignal<StatusFilter>
  rows: () => Row[]
  filtered: () => Row[]
  counts: () => Record<StatusFilter, number>
  totalCost: () => number | null
  totalUnknownCostCount: () => number | null
  costBars: () => Array<{ name: string; cost: number; unknownCostCount: number | null; running: boolean; pct: number }>
  dataSource: MatTableDataSource<Row>
  exportCsv: () => void
}

interface StoreStub {
  runs: WritableSignal<FactoryRun[]>
  selectedNamespaceId: WritableSignal<string | null>
  namespaceOptions: WritableSignal<NamespaceOption[]>
  namespaceOptionsLoading: WritableSignal<boolean>
  namespaceOptionsError: WritableSignal<unknown>
  selectNamespace: jest.Mock
}

const activeRun: FactoryRun = {
  governed: true,
  id: 'wf-active',
  title: 'wf-active',
  project: 'coday',
  namespaceId: 'coday',
  branch: 'feature/alpha',
  status: 'working',
  workflowType: 'adw_simple_sdlc',
  costUsd: 3,
  durationSec: 90,
  tokens: 1000,
  phases: [],
  run: {
    id: 'wf-active',
    workflow: 'adw_simple_sdlc',
    status: 'running',
    cardState: 'running',
    goal: 'Ship the active run',
    costUsd: 3,
    durationSec: 90,
    tokens: 1000,
    phases: [],
  },
}

const destroyedWithRun: FactoryRun = {
  governed: true,
  id: 'wf-done',
  title: 'wf-done',
  project: 'coday',
  namespaceId: 'coday',
  branch: 'feature/beta',
  status: 'destroyed',
  workflowType: 'adw_full',
  costUsd: 2,
  durationSec: 60,
  tokens: 800,
  phases: [],
  run: {
    id: 'wf-done',
    workflow: 'adw_full',
    status: 'succeeded',
    // Stale: the run was removed while it still reported running.
    cardState: 'running',
    goal: 'Completed run',
    costUsd: 2,
    durationSec: 60,
    tokens: 800,
    phases: [],
  },
}

const destroyedWithoutRun: FactoryRun = {
  governed: true,
  id: 'wf-teardown',
  title: 'wf-teardown',
  project: 'coday',
  namespaceId: 'coday',
  status: 'destroyed',
  costUsd: 5,
  durationSec: 0,
  tokens: 0,
  phases: [],
}

const otherNamespaceRun: FactoryRun = {
  governed: true,
  id: 'wf-other',
  title: 'wf-other',
  project: 'other-ns',
  namespaceId: 'other-ns',
  status: 'working',
  costUsd: 1,
  durationSec: 30,
  tokens: 500,
  phases: [],
  run: {
    id: 'wf-other',
    workflow: 'adw_simple_sdlc',
    status: 'running',
    cardState: 'running',
    goal: 'Other namespace run',
    costUsd: 1,
    durationSec: 30,
    tokens: 500,
    phases: [],
  },
}

const defaultNamespaces: NamespaceOption[] = [
  { id: 'coday', name: 'coday' },
  { id: 'other-ns', name: 'Other NS' },
]

function createStore(runs: FactoryRun[] = [activeRun, destroyedWithRun, destroyedWithoutRun]): StoreStub {
  return {
    runs: signal<FactoryRun[]>([...runs]),
    selectedNamespaceId: signal<string | null>(null),
    namespaceOptions: signal(defaultNamespaces),
    namespaceOptionsLoading: signal(false),
    namespaceOptionsError: signal(null),
    selectNamespace: jest.fn(),
  }
}

function internals(fixture: ComponentFixture<HistoryPageComponent>): HistoryInternals {
  return fixture.componentInstance as unknown as HistoryInternals
}

/** A lifecycle-`working` run whose effective state comes from its run summary (none when `cardState` is omitted). */
function workingRun(
  id: string,
  cardState?: RunCardState,
  runStatus: 'running' | 'failed' | 'succeeded' = 'running'
): FactoryRun {
  return { ...activeRun, id, title: id, run: { ...activeRun.run!, id, status: runStatus, cardState } }
}

/** A real idle sandbox (lifecycle `idle`) whose run finished: effective status comes from `cardState`. */
function idleRun(id: string, cardState: RunCardState = 'succeeded'): FactoryRun {
  return { ...workingRun(id, cardState, 'succeeded'), status: 'idle' }
}

function chipLabels(host: HTMLElement): string[] {
  return Array.from(host.querySelectorAll('tr[mat-row] ds-status')).map((el) => {
    const clone = el.cloneNode(true) as HTMLElement
    clone.querySelectorAll('mat-icon').forEach((icon) => icon.remove())
    return clone.textContent?.trim() ?? ''
  })
}

function tableNames(host: HTMLElement): string[] {
  return Array.from(host.querySelectorAll('tr[mat-row] .name')).map((el) => el.textContent?.trim() ?? '')
}

describe('HistoryPageComponent', () => {
  async function setup(
    runs: FactoryRun[] = [activeRun, destroyedWithRun, destroyedWithoutRun]
  ): Promise<{ host: HTMLElement; fixture: ComponentFixture<HistoryPageComponent>; c: HistoryInternals }> {
    const store = createStore(runs)
    await TestBed.configureTestingModule({
      imports: [HistoryPageComponent],
      providers: [provideRouter([]), provideNoopAnimations(), { provide: FactoryStore, useValue: store }],
    }).compileComponents()
    const fixture = TestBed.createComponent(HistoryPageComponent)
    fixture.detectChanges()
    return { host: fixture.nativeElement as HTMLElement, fixture, c: internals(fixture) }
  }

  // -- Rendering ---------------------------------------------------------------

  it('creates the component and renders the run history header', async () => {
    const { host } = await setup()

    expect(host.querySelector('h1')?.textContent).toContain('Run history')
    expect(host.textContent).toContain('Every Factory run with its cost, status, duration and phases')
  })

  it('renders the columns and every run row from store.runs()', async () => {
    const { host, c } = await setup()

    const headers = Array.from(host.querySelectorAll('th')).map((el) => el.textContent?.trim())
    expect(headers).toEqual(expect.arrayContaining(['Run', 'Namespace', 'Status', 'Cost']))

    expect(c.rows()).toHaveLength(3)
    expect(tableNames(host)).toEqual(['wf-teardown', 'wf-active', 'wf-done'])
  })

  it('labels the status filters with the Workstreams labels and the effective status counts', async () => {
    const { host, c } = await setup()

    const filters = host.querySelector('mat-chip-listbox')?.textContent ?? ''
    expect(filters).toContain('All \u00b7 3')
    expect(filters).toContain('Running \u00b7 1')
    expect(filters).toContain('Waiting \u00b7 0')
    expect(filters).toContain('Waiting for human \u00b7 0')
    expect(filters).toContain('Blocked \u00b7 0')
    expect(filters).toContain('Failed \u00b7 0')
    expect(filters).toContain('Completed \u00b7 0')
    expect(filters).toContain('Destroyed \u00b7 2')
    expect(c.counts()).toEqual({
      all: 3,
      running: 1,
      pending: 0,
      waiting_human: 0,
      blocked: 0,
      failed: 0,
      succeeded: 0,
      destroyed: 2,
    })
  })

  it('uses the globally scoped rows without a local namespace filter', async () => {
    const { c } = await setup([activeRun, otherNamespaceRun])
    expect(c.filtered().map((r) => r.title)).toEqual(['wf-active', 'wf-other'])
  })

  it('drives the global workstream selector: choosing a namespace scopes the rows and the footer total', async () => {
    // A store double whose selection really scopes `runs`, as the real FactoryStore does.
    const selected = signal<string | null>(null)
    const all = [activeRun, otherNamespaceRun]
    const store = {
      runs: computed(() => all.filter((run) => !selected() || run.namespaceId === selected())),
      selectedNamespaceId: selected,
      namespaceOptions: signal(defaultNamespaces),
      namespaceOptionsLoading: signal(false),
      namespaceOptionsError: signal(null),
      selectNamespace: jest.fn((id: string | null) => selected.set(id)),
    }
    await TestBed.configureTestingModule({
      imports: [HistoryPageComponent],
      providers: [provideRouter([]), provideNoopAnimations(), { provide: FactoryStore, useValue: store }],
    }).compileComponents()
    const fixture = TestBed.createComponent(HistoryPageComponent)
    fixture.detectChanges()
    const c = internals(fixture)
    expect(c.filtered().map((r) => r.title)).toEqual(['wf-active', 'wf-other'])
    expect(c.totalCost()).toBe(4)

    const select = fixture.debugElement.query(By.directive(MatSelect))
    select.triggerEventHandler('selectionChange', { value: 'other-ns' })
    fixture.detectChanges()

    expect(store.selectNamespace).toHaveBeenCalledWith('other-ns', { remember: true })
    expect(c.filtered().map((r) => r.title)).toEqual(['wf-other'])
    expect(c.totalCost()).toBe(1)

    select.triggerEventHandler('selectionChange', { value: '' })
    fixture.detectChanges()
    expect(store.selectNamespace).toHaveBeenLastCalledWith(null, { remember: true })
    expect(c.filtered()).toHaveLength(2)
  })

  // -- Status filter -----------------------------------------------------------

  it('shows only running runs for the running status filter', async () => {
    const { host, fixture, c } = await setup()

    c.status.set('running')
    fixture.detectChanges()

    expect(tableNames(host)).toEqual(['wf-active'])
    expect(c.filtered().map((r) => r.title)).toEqual(['wf-active'])
  })

  it('shows destroyed runs for the destroyed status filter', async () => {
    const { host, fixture, c } = await setup()

    c.status.set('destroyed')
    fixture.detectChanges()

    expect(tableNames(host)).toEqual(['wf-teardown', 'wf-done'])
    expect(c.filtered().every((r) => r.status === 'destroyed')).toBe(true)
  })

  it('keeps all runs when the status filter is all', async () => {
    const { host, fixture, c } = await setup()

    c.status.set('destroyed')
    fixture.detectChanges()
    c.status.set('all')
    fixture.detectChanges()

    expect(tableNames(host)).toEqual(['wf-teardown', 'wf-active', 'wf-done'])
  })

  it('renders the exact effective status label of every row', async () => {
    const { host } = await setup()

    expect(chipLabels(host)).toEqual(['Destroyed', 'Running', 'Destroyed'])
  })

  describe('effective status', () => {
    const cases: Array<[string, FactoryRun, RunStatusKey, string]> = [
      ['lifecycle working + run failed', workingRun('wf-x', 'failed', 'failed'), 'failed', 'Failed'],
      ['lifecycle idle + cardState succeeded', idleRun('wf-x'), 'succeeded', 'Completed'],
      ['lifecycle working + running', workingRun('wf-x', 'running'), 'running', 'Running'],
      ['lifecycle working + blocked', workingRun('wf-x', 'blocked'), 'blocked', 'Blocked'],
      ['lifecycle working + waiting_human', workingRun('wf-x', 'waiting_human'), 'waiting_human', 'Waiting for human'],
      ['lifecycle working + pending', workingRun('wf-x', 'pending'), 'pending', 'Waiting'],
      ['lifecycle working without cardState', workingRun('wf-x'), 'pending', 'Waiting'],
      [
        'lifecycle working without run summary',
        { ...activeRun, id: 'wf-x', title: 'wf-x', run: undefined },
        'pending',
        'Waiting',
      ],
      ['destroyed with a stale running state', destroyedWithRun, 'destroyed', 'Destroyed'],
      ['destroyed without run summary', destroyedWithoutRun, 'destroyed', 'Destroyed'],
    ]

    it.each(cases)('maps %s', async (_label, run, key, label) => {
      const { host, c } = await setup([run])

      expect(c.rows()[0].statusKey).toBe(key)
      expect(c.counts()[key]).toBe(1)
      expect(c.counts().all).toBe(1)
      expect(chipLabels(host)).toEqual([label])
    })

    const tones: Array<[RunStatusKey, FactoryRun, string]> = [
      ['running', workingRun('wf-x', 'running'), 'running'],
      ['pending', workingRun('wf-x', 'pending'), 'neutral'],
      ['waiting_human', workingRun('wf-x', 'waiting_human'), 'waiting'],
      ['blocked', workingRun('wf-x', 'blocked'), 'blocked'],
      ['failed', workingRun('wf-x', 'failed', 'failed'), 'failed'],
      ['succeeded', idleRun('wf-x'), 'success'],
      ['destroyed', destroyedWithRun, 'neutral'],
    ]

    it.each(tones)('shows %s with the %s tone of the status table', async (key, run, tone) => {
      const { host } = await setup([run])

      expect(STATUS_CHIP[key].tone).toBe(tone)
      const pill = host.querySelector('tr[mat-row] ds-status')
      expect(pill?.classList.contains(`ds-status--${tone}`)).toBe(true)
    })

    it('covers every run status key in the table', () => {
      expect(Object.keys(STATUS_CHIP).sort()).toEqual(tones.map(([key]) => key).sort())
    })

    it('highlights and spins only the running rows', async () => {
      const { host } = await setup([
        workingRun('wf-run', 'running'),
        workingRun('wf-fail', 'failed', 'failed'),
        idleRun('wf-idle'),
        destroyedWithRun,
      ])

      const active = Array.from(host.querySelectorAll('tr[mat-row].row--active .name')).map((el) =>
        el.textContent?.trim()
      )
      expect(active).toEqual(['wf-run'])
      const spinning = host.querySelectorAll('tr[mat-row] mat-icon.ds-status__icon--spin').length
      expect(spinning).toBe(1)
    })

    it('filters and counts each status consistently', async () => {
      const runs = [
        workingRun('wf-run', 'running'),
        workingRun('wf-fail', 'failed', 'failed'),
        idleRun('wf-idle'),
        workingRun('wf-block', 'blocked'),
        workingRun('wf-human', 'waiting_human'),
        workingRun('wf-wait', 'pending'),
        destroyedWithRun,
      ]
      const { host, fixture, c } = await setup(runs)

      expect(c.counts()).toEqual({
        all: 7,
        running: 1,
        pending: 1,
        waiting_human: 1,
        blocked: 1,
        failed: 1,
        succeeded: 1,
        destroyed: 1,
      })
      const expected: Array<[RunStatusKey, string]> = [
        ['running', 'wf-run'],
        ['pending', 'wf-wait'],
        ['waiting_human', 'wf-human'],
        ['blocked', 'wf-block'],
        ['failed', 'wf-fail'],
        ['succeeded', 'wf-idle'],
        ['destroyed', 'wf-done'],
      ]
      for (const [status, name] of expected) {
        c.status.set(status)
        fixture.detectChanges()
        expect(tableNames(host)).toEqual([name])
        expect(c.filtered()).toHaveLength(c.counts()[status])
      }
    })

    it('sorts the status column by effective status and leaves other columns on the default accessor', async () => {
      const { c } = await setup([
        destroyedWithRun,
        idleRun('wf-idle'),
        workingRun('wf-fail', 'failed', 'failed'),
        workingRun('wf-run', 'running'),
        workingRun('wf-wait', 'pending'),
      ])
      const sortBy = (active: string, direction: 'asc' | 'desc') =>
        c.dataSource.sortData([...c.rows()], { active, direction } as MatSort).map((r) => r.id)

      expect(sortBy('status', 'asc')).toEqual(['wf-run', 'wf-wait', 'wf-fail', 'wf-idle', 'wf-done'])
      expect(sortBy('status', 'desc')).toEqual(['wf-done', 'wf-idle', 'wf-fail', 'wf-wait', 'wf-run'])

      // Other columns still use Material's default accessor: cost sorts numerically, title as a string.
      const row = c.rows().find((r) => r.id === 'wf-done')!
      expect(c.dataSource.sortingDataAccessor(row, 'cost')).toBe(2)
      expect(c.dataSource.sortingDataAccessor(row, 'title')).toBe('wf-done')
      expect(sortBy('cost', 'asc')[0]).toBe('wf-done')
      expect(sortBy('cost', 'desc').at(-1)).toBe('wf-done')
    })
  })

  // -- Search query ------------------------------------------------------------

  it('filters by query across title, branch, run id and workflow', async () => {
    const { host, fixture, c } = await setup()

    c.query.set('feature/beta')
    fixture.detectChanges()
    expect(tableNames(host)).toEqual(['wf-done'])

    c.query.set('wf-teardown')
    fixture.detectChanges()
    expect(c.filtered().map((r) => r.title)).toEqual(['wf-teardown'])

    c.query.set('adw_simple_sdlc')
    fixture.detectChanges()
    expect(c.filtered().map((r) => r.title)).toEqual(['wf-active'])

    c.query.set('no-match')
    fixture.detectChanges()
    expect(c.filtered()).toHaveLength(0)
  })

  it('shows a compact empty state in the table when no run matches', async () => {
    const { host, fixture, c } = await setup()

    c.query.set('no-match')
    fixture.detectChanges()

    const empty = host.querySelector('td ds-empty-state')
    expect(empty).not.toBeNull()
    expect(empty?.textContent).toContain('No run matches these filters.')
  })

  it('combines the search query with the status filter', async () => {
    const { c } = await setup()

    c.status.set('destroyed')
    c.query.set('beta')

    expect(c.filtered().map((r) => r.title)).toEqual(['wf-done'])
  })

  // -- Cost --------------------------------------------------------------------

  it('computes the total cost from the overlaid run figures', async () => {
    const { c } = await setup()

    expect(c.rows().map((r) => r.cost)).toEqual([3, 2, 5])
    expect(c.totalCost()).toBe(10)
  })

  it('keeps unavailable analytics unknown instead of treating it as zero or using a legacy cost', async () => {
    const unavailable = {
      ...activeRun,
      id: 'wf-unavailable',
      title: 'wf-unavailable',
      costUsd: null,
      run: { ...activeRun.run!, costUsd: null, unknownCostCount: null },
    }
    const { c } = await setup([unavailable])

    expect(c.rows()[0]).toMatchObject({ cost: null, unknownCostCount: null })
    expect(c.totalCost()).toBeNull()
    expect(c.costBars()).toEqual([])
  })

  it('builds cost bars sorted from the most expensive, with relative percentages', async () => {
    const { c } = await setup()

    const bars = c.costBars()
    expect(bars.map((b) => b.name)).toEqual(['wf-teardown', 'wf-active', 'wf-done'])
    expect(bars.map((b) => b.pct)).toEqual([100, 60, 40])
    expect(bars.map((b) => b.running)).toEqual([false, true, false])
  })

  it('marks as running only the bars of running runs and labels the legend honestly', async () => {
    const { host, c } = await setup([
      workingRun('wf-run', 'running'),
      workingRun('wf-fail', 'failed', 'failed'),
      workingRun('wf-idle', 'succeeded', 'succeeded'),
    ])

    expect(c.costBars().map((b) => [b.name, b.running])).toEqual([
      ['wf-run', true],
      ['wf-fail', false],
      ['wf-idle', false],
    ])
    const legend = Array.from(host.querySelectorAll('.legend')).map((el) => el.textContent?.trim())
    expect(legend).toEqual(['running', 'not running'])
    expect(host.querySelectorAll('.bar-row.running')).toHaveLength(1)
  })

  it('marks a lower-bound cost in the rows, the bars and the footer total', async () => {
    const partial: FactoryRun = {
      ...activeRun,
      id: 'wf-partial',
      title: 'wf-partial',
      costUsd: 4,
      run: { ...activeRun.run!, costUsd: 4, unknownCostCount: 2 },
    }
    const exact: FactoryRun = {
      ...otherNamespaceRun,
      run: { ...otherNamespaceRun.run!, unknownCostCount: 0 },
    }
    const { host, c } = await setup([partial, exact])

    expect(c.rows().map((r) => r.unknownCostCount)).toEqual([2, 0])
    expect(c.totalCost()).toBe(5)
    expect(c.totalUnknownCostCount()).toBe(2)
    expect(c.costBars().map((b) => b.unknownCostCount)).toEqual([2, 0])

    const footer = host.querySelector('.table-foot')?.textContent ?? ''
    expect(footer).toContain('≥ $5.00')
    const barValues = Array.from(host.querySelectorAll('.bar-val')).map((el) => el.textContent?.trim())
    expect(barValues).toEqual(['≥ $4.00', '$1.00'])
    const costCells = Array.from(host.querySelectorAll('tr[mat-row] td.num')).map((el) => el.textContent?.trim())
    expect(costCells).toEqual(['≥ $4.0000', '$1.0000'])
  })

  it('keeps a lower-bound footer total when one row has an unavailable cost and another a known cost', async () => {
    const unavailable: FactoryRun = {
      ...activeRun,
      id: 'wf-unavailable',
      title: 'wf-unavailable',
      costUsd: null,
      run: { ...activeRun.run!, costUsd: null, unknownCostCount: null },
    }
    const known: FactoryRun = {
      ...otherNamespaceRun,
      run: { ...otherNamespaceRun.run!, costUsd: 2.5, unknownCostCount: 0 },
    }
    const { host, c } = await setup([unavailable, known])

    // The known row is summed; the unavailable one is a lower-bound unit, never a collapse to —.
    expect(c.totalCost()).toBe(2.5)
    expect(c.totalUnknownCostCount()).toBe(1)
    expect(host.querySelector('.table-foot')?.textContent).toContain('≥ $2.50')
  })

  it('keeps the footer total completeness unknown when a row cannot establish its own', async () => {
    const unknown: FactoryRun = {
      ...activeRun,
      id: 'wf-unknown',
      title: 'wf-unknown',
      run: { ...activeRun.run!, costUsd: 3, unknownCostCount: null },
    }
    const { host, c } = await setup([unknown])

    expect(c.totalCost()).toBe(3)
    expect(c.totalUnknownCostCount()).toBeNull()
    expect(host.querySelector('.table-foot')?.textContent).toContain('? $3.00')
  })

  it('does not give a removed run an invented cost when no durable final cost exists', async () => {
    const removed: FactoryRun = { ...destroyedWithoutRun, costUsd: null }
    const { c } = await setup([removed])

    expect(c.rows()[0]).toMatchObject({ cost: null, unknownCostCount: null })
    expect(c.totalCost()).toBeNull()
    expect(c.costBars()).toEqual([])
  })

  // -- Table wiring ------------------------------------------------------------

  it('wires the table sort and paginator', async () => {
    const { fixture, c } = await setup()
    fixture.detectChanges()

    expect(c.dataSource.sort).not.toBeNull()
    expect(c.dataSource.sort?.active).toBe('cost')
    expect(c.dataSource.sort?.direction).toBe('desc')
    expect(c.dataSource.paginator).not.toBeNull()
  })

  // -- CSV export --------------------------------------------------------------

  it('triggers a runs.csv download with run-oriented headers', async () => {
    let csvContent = ''
    const blobSpy = jest.spyOn(globalThis, 'Blob').mockImplementation((parts: BlobPart[]) => {
      csvContent = String(parts[0])
      return {} as Blob
    })
    const createObjectURL = jest.fn(() => 'blob:history')
    const revokeObjectURL = jest.fn()
    const originalCreate = URL.createObjectURL
    const originalRevoke = URL.revokeObjectURL
    URL.createObjectURL = createObjectURL as unknown as typeof URL.createObjectURL
    URL.revokeObjectURL = revokeObjectURL as unknown as typeof URL.revokeObjectURL
    const clickSpy = jest.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)

    try {
      const { c } = await setup()
      c.exportCsv()

      expect(createObjectURL).toHaveBeenCalledTimes(1)
      expect(revokeObjectURL).toHaveBeenCalledWith('blob:history')
      expect(csvContent).toContain('run_id;namespace_id;project;branch;status;workflow;cost_usd')
      expect(csvContent).toContain('wf-active;coday;coday;feature/alpha;running;adw_simple_sdlc;3.0000')
      expect(csvContent).toContain('wf-teardown;coday;coday;;destroyed;wf-teardown;5.0000')
      // Stale run state of a destroyed run does not leak into the export.
      expect(csvContent).toContain('wf-done;coday;coday;feature/beta;destroyed;adw_full;2.0000')
    } finally {
      URL.createObjectURL = originalCreate
      URL.revokeObjectURL = originalRevoke
      clickSpy.mockRestore()
      blobSpy.mockRestore()
    }
  })

  it('exports the effective status instead of the lifecycle status', async () => {
    let csvContent = ''
    const blobSpy = jest.spyOn(globalThis, 'Blob').mockImplementation((parts: BlobPart[]) => {
      csvContent = String(parts[0])
      return {} as Blob
    })
    const originalCreate = URL.createObjectURL
    const originalRevoke = URL.revokeObjectURL
    URL.createObjectURL = jest.fn(() => 'blob:history') as unknown as typeof URL.createObjectURL
    URL.revokeObjectURL = jest.fn() as unknown as typeof URL.revokeObjectURL
    const clickSpy = jest.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)

    try {
      const { c } = await setup([
        workingRun('wf-fail', 'failed', 'failed'),
        workingRun('wf-idle', 'succeeded', 'succeeded'),
        workingRun('wf-human', 'waiting_human'),
        workingRun('wf-none'),
      ])
      c.exportCsv()

      const statuses = csvContent
        .split('\n')
        .slice(1)
        .map((line) => line.split(';')[4])
      expect(statuses).toEqual(['failed', 'succeeded', 'waiting_human', 'pending'])
    } finally {
      URL.createObjectURL = originalCreate
      URL.revokeObjectURL = originalRevoke
      clickSpy.mockRestore()
      blobSpy.mockRestore()
    }
  })
})
