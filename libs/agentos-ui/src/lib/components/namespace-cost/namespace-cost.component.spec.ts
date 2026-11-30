import { TestBed } from '@angular/core/testing'
import { ActivatedRoute, provideRouter } from '@angular/router'
import { UsageConfigurationControllerService, UsageRecordControllerService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { NamespaceCostComponent } from './namespace-cost.component'
import { NamespaceUsageComponent } from '../namespace-usage/namespace-usage.component'

const rows = [
  {
    key: 'Agent One',
    aggregate: {
      recordCount: 2,
      totalTokens: 150,
      inputTokens: 100,
      outputTokens: 50,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      cost: 12,
      unknownCostCount: 1,
    },
  },
]

describe('NamespaceCostComponent', () => {
  let api: { aggregateByAgentUsageRecord: jest.Mock; aggregateByModelUsageRecord: jest.Mock }
  let configuration: { getUsageConfiguration: jest.Mock }
  beforeEach(() => {
    configuration = { getUsageConfiguration: jest.fn().mockReturnValue(of({ enabled: true })) }
    api = {
      aggregateByAgentUsageRecord: jest.fn().mockReturnValue(of(rows)),
      aggregateByModelUsageRecord: jest.fn().mockReturnValue(of([])),
    }
    TestBed.configureTestingModule({
      imports: [NamespaceCostComponent],
      providers: [
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { snapshot: { params: { namespaceId: 'ns' } } } },
        { provide: UsageRecordControllerService, useValue: api },
        { provide: UsageConfigurationControllerService, useValue: configuration },
      ],
    })
  })
  function render() {
    const fixture = TestBed.createComponent(NamespaceCostComponent)
    fixture.detectChanges()
    return fixture
  }

  it('shows a disabled report on direct navigation without loading aggregates', () => {
    configuration.getUsageConfiguration.mockReturnValue(of({ enabled: false }))
    const fixture = render()
    fixture.componentInstance.report.load()
    expect(fixture.nativeElement.textContent).toContain('Usage tracking is disabled.')
    expect(fixture.nativeElement.textContent).not.toContain('No recorded cost')
    expect(fixture.nativeElement.querySelector('form')).toBeNull()
    expect(fixture.nativeElement.querySelector('table')).toBeNull()
    expect(api.aggregateByAgentUsageRecord).not.toHaveBeenCalled()
    expect(api.aggregateByModelUsageRecord).not.toHaveBeenCalled()
  })

  it('waits for enabled startup settings before requesting the report', () => {
    const settings = new Subject<{ enabled: boolean }>()
    configuration.getUsageConfiguration.mockReturnValue(settings)
    const fixture = render()
    fixture.componentInstance.report.load()
    expect(fixture.nativeElement.textContent).toContain('Loading usage settings')
    expect(api.aggregateByAgentUsageRecord).not.toHaveBeenCalled()
    expect(api.aggregateByModelUsageRecord).not.toHaveBeenCalled()
    settings.next({ enabled: true })
    settings.complete()
    fixture.detectChanges()
    expect(api.aggregateByAgentUsageRecord).toHaveBeenCalledTimes(1)
    expect(api.aggregateByModelUsageRecord).toHaveBeenCalledTimes(1)
    expect(fixture.nativeElement.textContent).toContain('Agent One')
  })

  it('reports configuration failures separately and allows retrying', () => {
    configuration.getUsageConfiguration.mockReturnValueOnce(throwError(() => new Error('offline')))
    const fixture = render()
    expect(fixture.nativeElement.textContent).toContain('Could not load usage settings')
    expect(fixture.nativeElement.textContent).not.toContain('Usage tracking is disabled.')
    expect(api.aggregateByAgentUsageRecord).not.toHaveBeenCalled()
    fixture.nativeElement.querySelector('button').click()
    fixture.detectChanges()
    expect(configuration.getUsageConfiguration).toHaveBeenCalledTimes(2)
    expect(fixture.nativeElement.textContent).toContain('Agent One')
  })

  it('renders costs only, as a known lower bound, and uses inclusive UTC dates', () => {
    const fixture = render()
    const component = fixture.componentInstance
    component.report.from = '2026-09-01'
    component.report.to = '2026-09-22'
    component.report.load()
    fixture.detectChanges()
    expect(api.aggregateByAgentUsageRecord).toHaveBeenLastCalledWith(
      'ns',
      '2026-09-01T00:00:00.000Z',
      '2026-09-22T23:59:59.999Z'
    )
    expect(api.aggregateByModelUsageRecord).toHaveBeenLastCalledWith(
      'ns',
      '2026-09-01T00:00:00.000Z',
      '2026-09-22T23:59:59.999Z'
    )
    const text = fixture.nativeElement.textContent
    expect(text).toContain('Agent One')
    expect(text).toContain('Estimated cost')
    expect(text).toContain('\u2265\u00a012.00')
    expect(text).toContain('1 record(s) with unknown cost')
    expect(text).not.toContain('Tokens')
    expect(text).not.toContain('Input / output')
    expect(text).not.toContain('Cache read / write')
  })

  it('clears an old report when access is denied or the dates are invalid', () => {
    const fixture = render()
    api.aggregateByAgentUsageRecord.mockReturnValue(throwError(() => ({ status: 403 })))
    fixture.componentInstance.report.load()
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('Namespace admin permission')
    expect(fixture.nativeElement.textContent).not.toContain('Agent One')
    const count = api.aggregateByAgentUsageRecord.mock.calls.length
    fixture.componentInstance.report.from = '2026-09-30'
    fixture.componentInstance.report.to = '2026-09-01'
    fixture.componentInstance.report.load()
    expect(api.aggregateByAgentUsageRecord).toHaveBeenCalledTimes(count)
    expect(fixture.componentInstance.report.error()).toBe('Select a valid date range.')
  })

  it('shows an empty state when there is no recorded cost', () => {
    api.aggregateByAgentUsageRecord.mockReturnValue(of([]))
    const fixture = render()
    fixture.componentInstance.report.load()
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('No recorded cost for this period.')
  })

  it('cancels the previous period response when a newer report is requested', () => {
    const older = new Subject<typeof rows>()
    api.aggregateByAgentUsageRecord.mockReturnValueOnce(older)
    const fixture = render()
    api.aggregateByAgentUsageRecord.mockReturnValue(of([]))
    fixture.componentInstance.report.load()
    older.next(rows)
    older.complete()
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).not.toContain('Agent One')
  })

  it('keeps the filters and report state of the Usage page independent from this page', () => {
    const costFixture = render()
    const usageFixture = TestBed.createComponent(NamespaceUsageComponent)
    usageFixture.detectChanges()
    const usage = usageFixture.componentInstance.report
    const cost = costFixture.componentInstance.report
    expect(usage).not.toBe(cost)

    usage.from = '2026-01-01'
    usage.to = '2026-01-02'
    usage.load()
    api.aggregateByAgentUsageRecord.mockReturnValue(throwError(() => ({ status: 500 })))
    cost.load()
    costFixture.detectChanges()
    usageFixture.detectChanges()

    expect(cost.error()).toBe('Could not load usage. Please try again.')
    expect(usage.error()).toBeNull()
    expect(usage.from).toBe('2026-01-01')
    expect(usage.to).toBe('2026-01-02')
    expect(cost.from).not.toBe('2026-01-01')
  })
})
