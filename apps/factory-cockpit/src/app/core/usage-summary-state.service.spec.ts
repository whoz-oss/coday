import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { TestBed } from '@angular/core/testing'
import { FrozenUsage, UsageSummary, WorkflowUsage } from './models'
import { mergeFrozen, UsageSummaryState } from './usage-summary-state.service'

const SUMMARY_URL = '/api/factory/usage/summary'

const usage = (cost: number, status = 'running', removed = false): WorkflowUsage => ({
  cost,
  status,
  removed,
  unknownCostCount: 0,
  totalTokens: cost * 10,
  inputTokens: 0,
  outputTokens: 0,
})

/** A summary whose `byWorkflow` is given; `unavailable` lists workflows absent from it, with their state. */
const summary = (
  byWorkflow: Record<string, WorkflowUsage>,
  unavailable: UsageSummary['workflowStates'] = {}
): UsageSummary => ({
  namespaceId: 'ns',
  observedAt: '2026-01-01',
  total: { cost: 0, unknownCostCount: 0, totalTokens: 0, inputTokens: 0, outputTokens: 0 },
  byWorkflow,
  unavailableWorkflowIds: Object.keys(unavailable),
  workflowStates: {
    ...Object.fromEntries(
      Object.entries(byWorkflow).map(([id, entry]) => [
        id,
        { status: entry.status, lifecycle: entry.removed ? 'removed' : 'active' },
      ])
    ),
    ...unavailable,
  },
})

describe('mergeFrozen', () => {
  it('takes the fresh value of every workflow on a first load', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1), b: usage(2, 'completed') }))
    expect(first.get('a')).toMatchObject({ kind: 'entry', usage: { cost: 1 } })
    expect(first.get('b')).toMatchObject({ kind: 'entry', usage: { cost: 2 } })
  })

  it('updates a finished run and keeps a running run frozen until it finishes', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1), b: usage(2) }))
    const second = mergeFrozen(first, summary({ a: usage(3, 'completed'), b: usage(4) }))
    expect(second.get('a')).toMatchObject({ kind: 'entry', usage: { cost: 3 } })
    expect(second.get('b')).toMatchObject({ kind: 'entry', usage: { cost: 2 } })

    const third = mergeFrozen(second, summary({ a: usage(3, 'completed'), b: usage(8, 'completed') }))
    expect(third.get('b')).toMatchObject({ kind: 'entry', usage: { cost: 8 } })
  })

  it('gives a new running workflow its fresh value', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1) }))
    const second = mergeFrozen(first, summary({ a: usage(1), c: usage(5) }))
    expect(second.get('c')).toMatchObject({ kind: 'entry', usage: { cost: 5 } })
  })

  it('updates a running workflow that became removed with an available entry', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1) }))
    const second = mergeFrozen(first, summary({ a: usage(6, 'running', true) }))
    expect(second.get('a')).toEqual({ kind: 'entry', usage: usage(6, 'running', true), lifecycle: 'removed' })
  })

  it('shows a running workflow that became removed and unavailable as unavailable, never with its old cost', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1) }))
    const second = mergeFrozen(first, summary({}, { a: { status: 'running', lifecycle: 'removed' } }))
    expect(second.get('a')).toEqual({ kind: 'unavailable', lifecycle: 'removed' })
  })

  it('never freezes a removed run: it takes the fresh value again on the next reload', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1, 'running', true) }))
    const second = mergeFrozen(first, summary({ a: usage(7, 'running', true) }))
    expect(second.get('a')).toMatchObject({ usage: { cost: 7 } })
  })

  it('takes the fresh value when a running workflow is restored, then freezes it again', () => {
    const removed = mergeFrozen(undefined, summary({ a: usage(1, 'running', true) }))
    const restored = mergeFrozen(removed, summary({ a: usage(9) }))
    expect(restored.get('a')).toMatchObject({ lifecycle: 'active', usage: { cost: 9 } })
    expect(mergeFrozen(restored, summary({ a: usage(11) })).get('a')).toBe(restored.get('a'))
  })

  it('clears the stale cost of a terminal workflow that became unavailable', () => {
    const known = mergeFrozen(undefined, summary({ a: usage(1) }))
    const next = mergeFrozen(known, summary({}, { a: { status: 'failed', lifecycle: 'active' } }))
    expect(next.get('a')).toEqual({ kind: 'unavailable', lifecycle: 'active' })
  })

  it('keeps a running workflow that was unavailable unavailable until it finishes', () => {
    const first = mergeFrozen(undefined, summary({}, { a: { status: 'running', lifecycle: 'active' } }))
    expect(mergeFrozen(first, summary({ a: usage(1) })).get('a')).toBe(first.get('a'))
    expect(mergeFrozen(first, summary({ a: usage(1, 'completed') })).get('a')).toMatchObject({ kind: 'entry' })
  })

  it('drops a workflow absent from workflowStates (purged)', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1), b: usage(2) }))
    expect(mergeFrozen(first, summary({ a: usage(1) })).has('b')).toBe(false)
  })
})

describe('UsageSummaryState', () => {
  let state: UsageSummaryState
  let http: HttpTestingController

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] })
    state = TestBed.inject(UsageSummaryState)
    http = TestBed.inject(HttpTestingController)
  })

  afterEach(() => http.verify({ ignoreCancelled: true }))

  const forNamespace = (id: string) =>
    http.expectOne((r) => r.url === SUMMARY_URL && r.params.get('namespaceId') === id)
  const anySummary = (r: { url: string }): boolean => r.url === SUMMARY_URL
  const displayedOf = (namespaceId: string, workflowId: string): FrozenUsage | undefined =>
    state.displayed().get(namespaceId)?.get(workflowId)

  it('makes one call per namespace of the scope and nothing for the same set', () => {
    state.setScope(['ns-b', 'ns-a'])
    state.setScope([' ns-a ', 'ns-b'])
    forNamespace('ns-a').flush({ data: summary({}) })
    forNamespace('ns-b').flush({ data: summary({}) })
    http.expectNone(anySummary)
  })

  it('loads at most 4 namespaces in parallel', () => {
    state.setScope(['1', '2', '3', '4', '5'])
    expect(http.match(anySummary)).toHaveLength(4)
  })

  it('applies a response in one atomic update of the raw summary and the displayed state', () => {
    state.setScope(['ns'])
    forNamespace('ns').flush({ data: summary({ a: usage(1) }) })
    expect(state.summaries().get('ns')?.byWorkflow['a']?.cost).toBe(1)
    expect(displayedOf('ns', 'a')).toMatchObject({ kind: 'entry', usage: { cost: 1 } })
  })

  it('does not reload a namespace outside the scope', () => {
    state.setScope(['ns'])
    forNamespace('ns').flush({ data: summary({}) })
    state.reload('outside')
    http.expectNone(anySummary)
  })

  it('reloads on demand without unfreezing a running run', () => {
    state.setScope(['ns'])
    forNamespace('ns').flush({ data: summary({ a: usage(1), b: usage(2) }) })
    state.reload('ns')
    forNamespace('ns').flush({ data: summary({ a: usage(3, 'completed'), b: usage(4) }) })
    expect(displayedOf('ns', 'a')).toMatchObject({ usage: { cost: 3 } })
    expect(displayedOf('ns', 'b')).toMatchObject({ usage: { cost: 2 } })
  })

  it('reloadAll (reconnect) goes through the same merge and keeps running runs frozen', () => {
    state.setScope(['ns-a', 'ns-b'])
    forNamespace('ns-a').flush({ data: summary({ a: usage(1) }) })
    forNamespace('ns-b').flush({ data: summary({ b: usage(2) }) })

    state.reloadAll()
    forNamespace('ns-a').flush({ data: summary({ a: usage(5) }) })
    forNamespace('ns-b').flush({ data: summary({ b: usage(6, 'completed') }) })

    expect(displayedOf('ns-a', 'a')).toMatchObject({ usage: { cost: 1 } })
    expect(displayedOf('ns-b', 'b')).toMatchObject({ usage: { cost: 6 } })
  })

  it('treats a scope change as a fresh first load', () => {
    state.setScope(['ns'])
    forNamespace('ns').flush({ data: summary({ a: usage(1) }) })
    state.setScope(['other'])
    expect(state.displayed().size).toBe(0)
    expect(state.summaries().size).toBe(0)
    forNamespace('other').flush({ data: summary({ a: usage(9) }) })
    expect(displayedOf('other', 'a')).toMatchObject({ usage: { cost: 9 } })
  })

  it('flags a namespace whose first load fails, without retrying by itself', () => {
    state.setScope(['ns'])
    forNamespace('ns').flush({}, { status: 503, statusText: 'unavailable' })
    expect(state.failedNamespaceIds().has('ns')).toBe(true)
    http.expectNone(anySummary)
  })

  it('keeps the previous value, and flags nothing, when a reload fails', () => {
    state.setScope(['ns'])
    forNamespace('ns').flush({ data: summary({ a: usage(1) }) })
    state.reload('ns')
    forNamespace('ns').flush({}, { status: 503, statusText: 'unavailable' })
    expect(displayedOf('ns', 'a')).toMatchObject({ usage: { cost: 1 } })
    expect(state.failedNamespaceIds().size).toBe(0)
  })

  it('drops a late response after a scope change', () => {
    state.setScope(['ns'])
    const late = http.expectOne(anySummary)
    state.setScope(['other'])
    expect(late.cancelled).toBe(true)
    forNamespace('other').flush({ data: summary({}) })
    expect(state.summaries().has('ns')).toBe(false)
  })
})
