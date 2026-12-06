import { TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import {
  UsageAnalytics,
  UsageAnalyticsControllerService,
  UsageConfigurationControllerService,
} from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { UsageDashboardComponent } from './usage-dashboard.component'
import { UsageDashboardState, UsageScope } from './usage-dashboard.state'

function aggregate(totalTokens: number, overrides: Record<string, number> = {}) {
  return {
    recordCount: 2,
    inputTokens: Math.floor(totalTokens * 0.6),
    outputTokens: Math.ceil(totalTokens * 0.4),
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    totalTokens,
    cost: 12,
    unknownCostCount: 1,
    ...overrides,
  }
}

function report(agentLabel = 'Agent One', overrides: Partial<UsageAnalytics> = {}): UsageAnalytics {
  const board = (label: string) => ({
    otherCount: 0,
    entries: [{ key: label, label, aggregate: aggregate(150) }],
  })
  return {
    from: '2026-09-01T00:00:00Z',
    to: '2026-09-02T23:59:59.999Z',
    totals: aggregate(150),
    previousTotals: aggregate(100, { cost: 6 }),
    activeUsers: 3,
    timeline: [
      { day: '2026-09-01', aggregate: aggregate(100) },
      { day: '2026-09-02', aggregate: aggregate(50) },
    ],
    users: board('Ada Lovelace'),
    agents: board(agentLabel),
    models: board('gpt-4'),
    namespaces: board('Acme'),
    ...overrides,
  }
}

describe('UsageDashboardComponent', () => {
  let api: {
    platformUsageAnalytics: jest.Mock
    namespaceUsageAnalytics: jest.Mock
    myUsageAnalytics: jest.Mock
  }
  let configuration: { getUsageConfiguration: jest.Mock }

  beforeEach(() => {
    configuration = { getUsageConfiguration: jest.fn().mockReturnValue(of({ enabled: true })) }
    api = {
      platformUsageAnalytics: jest.fn().mockReturnValue(of(report())),
      namespaceUsageAnalytics: jest.fn().mockReturnValue(of(report())),
      myUsageAnalytics: jest.fn().mockReturnValue(of(report())),
    }
    TestBed.configureTestingModule({
      imports: [UsageDashboardComponent],
      providers: [
        provideRouter([]),
        { provide: UsageAnalyticsControllerService, useValue: api },
        { provide: UsageConfigurationControllerService, useValue: configuration },
      ],
    })
  })

  function render(scope: UsageScope = 'namespace') {
    const fixture = TestBed.createComponent(UsageDashboardComponent)
    fixture.componentRef.setInput('scope', scope)
    fixture.componentRef.setInput('namespaceId', 'ns')
    fixture.componentRef.setInput('heading', 'Analytics')
    fixture.detectChanges()
    fixture.detectChanges()
    const state = fixture.debugElement.injector.get(UsageDashboardState)
    return { fixture, state, text: () => (fixture.nativeElement as HTMLElement).textContent ?? '' }
  }

  it('shows a disabled dashboard without calling the analytics endpoints', () => {
    configuration.getUsageConfiguration.mockReturnValue(of({ enabled: false }))
    const { fixture, state, text } = render()
    state.load()
    fixture.detectChanges()
    expect(text()).toContain('Usage tracking is disabled.')
    expect(fixture.nativeElement.querySelector('select')).toBeNull()
    expect(api.namespaceUsageAnalytics).not.toHaveBeenCalled()
    expect(api.platformUsageAnalytics).not.toHaveBeenCalled()
    expect(api.myUsageAnalytics).not.toHaveBeenCalled()
  })

  it('waits for the startup settings before requesting the report', () => {
    const settings = new Subject<{ enabled: boolean }>()
    configuration.getUsageConfiguration.mockReturnValue(settings)
    const { fixture, state, text } = render()
    state.load()
    expect(text()).toContain('Loading usage settings')
    expect(api.namespaceUsageAnalytics).not.toHaveBeenCalled()
    settings.next({ enabled: true })
    settings.complete()
    fixture.detectChanges()
    fixture.detectChanges()
    expect(api.namespaceUsageAnalytics).toHaveBeenCalledTimes(1)
    expect(text()).toContain('Agent One')
  })

  it('reports a settings failure separately and allows retrying', () => {
    configuration.getUsageConfiguration.mockReturnValueOnce(throwError(() => new Error('offline')))
    const { fixture, text } = render()
    expect(text()).toContain('Could not load usage settings')
    expect(api.namespaceUsageAnalytics).not.toHaveBeenCalled()
    fixture.nativeElement.querySelector('button').click()
    fixture.detectChanges()
    fixture.detectChanges()
    expect(configuration.getUsageConfiguration).toHaveBeenCalledTimes(2)
    expect(text()).toContain('Agent One')
  })

  it('requests the namespace level with inclusive UTC instants and ranks by tokens', () => {
    const { fixture, state } = render()
    // `to` first: whatever today is, no intermediate range depends on the clock for the final assertion.
    state.setDate('to', '2026-09-22')
    state.setDate('from', '2026-09-01')
    fixture.detectChanges()
    expect(api.namespaceUsageAnalytics).toHaveBeenLastCalledWith(
      'ns',
      '2026-09-01T00:00:00.000Z',
      '2026-09-22T23:59:59.999Z',
      undefined,
      undefined,
      undefined,
      'TOKENS'
    )
  })

  it('requests the platform level with its own endpoint', () => {
    render('platform')
    expect(api.platformUsageAnalytics).toHaveBeenCalledTimes(1)
    expect(api.namespaceUsageAnalytics).not.toHaveBeenCalled()
  })

  it('requests the my usage endpoint on the user level', () => {
    render('me')
    expect(api.myUsageAnalytics).toHaveBeenCalledTimes(1)
    expect(api.namespaceUsageAnalytics).not.toHaveBeenCalled()
  })

  it('switching to cost asks the server to rank by cost and shows the costs as a lower bound', () => {
    const { fixture, state, text } = render()
    state.setMetric('cost')
    fixture.detectChanges()
    expect(api.namespaceUsageAnalytics.mock.lastCall?.[6]).toBe('COST')
    expect(fixture.nativeElement.querySelector('.usage-dashboard__row-value').textContent).toContain('\u2265')
    expect(text()).toContain('Some usage has no price')
  })

  it('clicking an agent row narrows the next request to that agent', () => {
    const { fixture } = render()
    const row = fixture.nativeElement.querySelector('button[aria-label="Filter on Agent One"]') as HTMLButtonElement
    row.click()
    fixture.detectChanges()
    expect(api.namespaceUsageAnalytics.mock.lastCall?.[3]).toBe('Agent One')
  })

  it('shows the trend against the previous period', () => {
    const { text } = render()
    // 150 against 100 tokens, 12 against 6 cost.
    expect(text()).toContain('\u25B2 50%')
    expect(text()).toContain('\u25B2 100%')
    expect(text()).toContain('vs previous period')
  })

  it('clears the old report on a 403 and says why', () => {
    const { fixture, state, text } = render()
    expect(text()).toContain('Agent One')
    api.namespaceUsageAnalytics.mockReturnValue(throwError(() => ({ status: 403 })))
    state.load()
    fixture.detectChanges()
    expect(text()).toContain('You do not have permission to view this usage.')
    expect(text()).not.toContain('Agent One')
    expect(state.report()).toBeNull()
  })

  it('reports any other failure and keeps no stale report', () => {
    const { fixture, state, text } = render()
    api.namespaceUsageAnalytics.mockReturnValue(throwError(() => ({ status: 500 })))
    state.load()
    fixture.detectChanges()
    expect(text()).toContain('Could not load usage. Please try again.')
    expect(text()).not.toContain('Agent One')
  })

  it('does not call the server for an inverted range, whatever today is', () => {
    const { fixture, state, text } = render()
    const calls = api.namespaceUsageAnalytics.mock.calls.length
    // The preset `from` is always after 2020: this range is inverted whatever the clock says.
    state.setDate('to', '2020-01-01')
    expect(api.namespaceUsageAnalytics.mock.calls.length).toBe(calls)
    state.setDate('from', '2026-09-30')
    expect(api.namespaceUsageAnalytics.mock.calls.length).toBe(calls)
    fixture.detectChanges()
    expect(text()).toContain('Select a valid date range (at most 366 days).')
    expect(state.report()).toBeNull()
  })

  it('does not call the server for a range longer than 366 days', () => {
    const { fixture, state, text } = render()
    const calls = api.namespaceUsageAnalytics.mock.calls.length
    state.setDate('to', '2020-01-01')
    state.setDate('from', '2018-01-01')
    expect(api.namespaceUsageAnalytics.mock.calls.length).toBe(calls)
    fixture.detectChanges()
    expect(text()).toContain('Select a valid date range (at most 366 days).')
  })

  it('ignores the response of an older request once a newer one is made', () => {
    const older = new Subject<UsageAnalytics>()
    api.namespaceUsageAnalytics.mockReturnValueOnce(older)
    const { fixture, state, text } = render()
    api.namespaceUsageAnalytics.mockReturnValue(of(report('Agent Two')))
    state.load()
    older.next(report('Agent Old'))
    older.complete()
    fixture.detectChanges()
    expect(text()).toContain('Agent Two')
    expect(text()).not.toContain('Agent Old')
  })

  it('shows an empty state when the period holds no usage', () => {
    api.namespaceUsageAnalytics.mockReturnValue(
      of(
        report('Agent One', {
          totals: aggregate(0, { recordCount: 0, cost: 0, unknownCostCount: 0 }),
          previousTotals: aggregate(0, { recordCount: 0, cost: 0, unknownCostCount: 0 }),
          activeUsers: 0,
          timeline: [],
        })
      )
    )
    const { text } = render()
    expect(text()).toContain('No recorded usage for this period.')
    expect(text()).not.toContain('Token composition')
  })

  it('hides the users board and the active users card on the user level', () => {
    const { text } = render('me')
    expect(text()).not.toContain('Top users')
    expect(text()).not.toContain('Active users')
    expect(text()).toContain('Top namespaces')
    expect(text()).toContain('Top agents')
  })

  it('hides the namespaces board on the namespace level and shows the users one', () => {
    const { text } = render('namespace')
    expect(text()).toContain('Top users')
    expect(text()).toContain('Active users')
    expect(text()).not.toContain('Top namespaces')
  })

  it('shows every board and card on the platform level', () => {
    const { text } = render('platform')
    expect(text()).toContain('Top users')
    expect(text()).toContain('Top namespaces')
    expect(text()).toContain('Active users')
  })
})
