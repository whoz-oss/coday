import { mergeFrozen, UsageSummaryState } from './usage-summary-state.service'
import { UsageSummary, WorkflowUsage } from './models'
import { TestBed } from '@angular/core/testing'
import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'

const usage = (cost: number, status = 'running', removed = false): WorkflowUsage => ({ cost, status, removed, unknownCostCount: 0, totalTokens: cost * 10, inputTokens: 0, outputTokens: 0 })
const summary = (byWorkflow: Record<string, WorkflowUsage>, extra: UsageSummary['workflowStates'] = {}): UsageSummary => ({
  namespaceId: 'ns', observedAt: '2026-01-01', total: { cost: 0, unknownCostCount: 0, totalTokens: 0, inputTokens: 0, outputTokens: 0 },
  byWorkflow, unavailableWorkflowIds: Object.keys(extra), workflowStates: {
    ...Object.fromEntries(Object.entries(byWorkflow).map(([id, entry]) => [id, { status: entry.status, lifecycle: entry.removed ? 'removed' : 'active' }])),
    ...extra,
  },
})

describe('mergeFrozen', () => {
  it('freezes running runs while updating finished, new, removed and restored runs', () => {
    const first = mergeFrozen(undefined, summary({ a: usage(1), b: usage(2) }))
    const second = mergeFrozen(first, summary({ a: usage(3, 'completed'), b: usage(4), c: usage(5) }))
    expect(second.get('a')).toMatchObject({ kind: 'entry', usage: { cost: 3 } })
    expect(second.get('b')).toMatchObject({ kind: 'entry', usage: { cost: 2 } })
    expect(second.get('c')).toMatchObject({ kind: 'entry', usage: { cost: 5 } })
    const removed = mergeFrozen(second, summary({ a: usage(3, 'completed') }, { b: { status: 'running', lifecycle: 'removed' } }))
    expect(removed.get('b')).toEqual({ kind: 'unavailable', lifecycle: 'removed' })
    expect(removed.has('c')).toBe(false)
    const restored = mergeFrozen(removed, summary({ b: usage(9) }))
    expect(restored.get('b')).toMatchObject({ kind: 'entry', usage: { cost: 9 } })
    expect(mergeFrozen(restored, summary({ b: usage(11) })).get('b')).toEqual(restored.get('b'))
    expect(mergeFrozen(restored, summary({ b: usage(12, 'completed') })).get('b')).toMatchObject({ usage: { cost: 12 } })
  })

  it('keeps an unavailable running run frozen, and clears unavailable terminal runs', () => {
    const first = mergeFrozen(undefined, summary({}, { a: { status: 'running', lifecycle: 'active' } }))
    expect(mergeFrozen(first, summary({ a: usage(1) })).get('a')).toEqual(first.get('a'))
    const known = mergeFrozen(undefined, summary({ a: usage(1) }))
    expect(mergeFrozen(known, summary({}, { a: { status: 'failed', lifecycle: 'active' } })).get('a')).toEqual({ kind: 'unavailable', lifecycle: 'active' })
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
  it('loads the scope once, retains running values on reload and resets on scope change', () => {
    state.setScope(['ns'])
    state.setScope([' ns '])
    http.expectOne((r) => r.url === '/api/factory/usage/summary').flush({ data: summary({ a: usage(1) }) })
    state.reload('outside')
    http.expectNone((r) => r.url === '/api/factory/usage/summary')
    state.reloadAll()
    http.expectOne((r) => r.url === '/api/factory/usage/summary').flush({ data: summary({ a: usage(3) }) })
    expect(state.displayed().get('ns')?.get('a')).toMatchObject({ usage: { cost: 1 } })
    state.setScope(['other'])
    expect(state.displayed().size).toBe(0)
    http.expectOne((r) => r.params.get('namespaceId') === 'other').flush({}, { status: 503, statusText: 'unavailable' })
    expect(state.failedNamespaceIds().has('other')).toBe(true)
  })
})
