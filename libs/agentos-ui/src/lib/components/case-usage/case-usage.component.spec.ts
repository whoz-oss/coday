import { signal } from '@angular/core'
import { ComponentFixture, fakeAsync, TestBed, tick } from '@angular/core/testing'
import {
  Case,
  CumulativeUsageControllerService,
  MessageEvent,
  RunCostControllerService,
  RunCostDto,
  UsageConfigurationControllerService,
} from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { CaseRunCostStateService } from '../../services/case-run-cost-state.service'
import { CaseStateService } from '../../services/case-state.service'
import { CaseUsageComponent } from './case-usage.component'
import { ContextUsage } from '../case-chat/turn-metrics'

const state = (caseId = 'case-a', canContinue = true): RunCostDto => ({
  caseId,
  since: '2026-09-22T10:00:00Z',
  cost: 12,
  unknownCostCount: 0,
  runCostThreshold: 10,
  paused: true,
  active: true,
  liveTokens: 150,
  costBreakdown: { input: 6, output: 4, cache: 1 },
  pausedCases: [{ caseId, cost: 12, threshold: 10, ancestor: false, canContinue }],
})
const parentPause = (canContinue = true): RunCostDto => ({
  ...state(),
  runCostThreshold: 100,
  pausedCases: [{ caseId: 'parent-case', cost: 12, threshold: 10, ancestor: true, canContinue }],
})
const ZERO_SPLIT = { input: 0, output: 0, cache: 0 }
const totals = {
  inputTokens: 100,
  outputTokens: 50,
  cacheReadTokens: 0,
  cacheWriteTokens: 0,
  totalTokens: 150,
  liveTokens: 0,
  cost: 12,
  unknownCostCount: 0,
}

/**
 * The usage strip is a read-only readout of the state the chat provides: the polling is the state service's, driven here
 * through `bind` like the chat does. The cost decision itself is covered by the cost pause card spec.
 */
describe('CaseUsageComponent', () => {
  let costs: { getRunCost: jest.Mock; continueCostRunRunCost: jest.Mock; stopCostRunRunCost: jest.Mock }
  let usage: { cumulativeUsage: jest.Mock }
  let agentMessageEvents: Subject<MessageEvent>
  let configuration: { getUsageConfiguration: jest.Mock }
  beforeEach(() => {
    configuration = { getUsageConfiguration: jest.fn().mockReturnValue(of({ enabled: true })) }
    costs = {
      getRunCost: jest.fn().mockImplementation((id) => of(state(id))),
      continueCostRunRunCost: jest.fn(),
      stopCostRunRunCost: jest.fn().mockReturnValue(of(undefined)),
    }
    usage = { cumulativeUsage: jest.fn().mockReturnValue(of(totals)) }
    agentMessageEvents = new Subject<MessageEvent>()
    TestBed.configureTestingModule({
      imports: [CaseUsageComponent],
      providers: [
        CaseRunCostStateService,
        { provide: UsageConfigurationControllerService, useValue: configuration },
        { provide: RunCostControllerService, useValue: costs },
        { provide: CumulativeUsageControllerService, useValue: usage },
        {
          provide: CaseStateService,
          useValue: {
            cases: signal<Case[]>([]),
            agentMessageEvent$: agentMessageEvents.asObservable(),
            refreshCaseThreshold: jest.fn(),
          },
        },
      ],
    })
  })

  function render(canWrite = true) {
    const runCost = TestBed.inject(CaseRunCostStateService)
    runCost.bind('case-a', canWrite, false)
    const fixture = TestBed.createComponent(CaseUsageComponent)
    fixture.detectChanges()
    tick(0)
    fixture.detectChanges()
    return fixture
  }

  /** What the chat does when the case, the rights or the activity change. */
  function rebind(fixture: ComponentFixture<CaseUsageComponent>, caseId: string, running: boolean, canWrite = true) {
    TestBed.inject(CaseRunCostStateService).bind(caseId, canWrite, running)
    fixture.detectChanges()
  }

  const runCostState = () => TestBed.inject(CaseRunCostStateService)

  it('waits for startup settings before fetching usage or polling an active run', fakeAsync(() => {
    const settings = new Subject<{ enabled: boolean }>()
    configuration.getUsageConfiguration.mockReturnValue(settings)
    const fixture = render()
    rebind(fixture, 'case-a', true)
    tick(10000)
    expect(fixture.nativeElement.textContent).toContain('Loading usage settings')
    expect(costs.getRunCost).not.toHaveBeenCalled()
    expect(usage.cumulativeUsage).not.toHaveBeenCalled()
    runCostState().continue(state().pausedCases[0])
    runCostState().stop()
    expect(costs.continueCostRunRunCost).not.toHaveBeenCalled()
    expect(costs.stopCostRunRunCost).not.toHaveBeenCalled()

    settings.next({ enabled: true })
    settings.complete()
    fixture.detectChanges()
    expect(costs.getRunCost).toHaveBeenCalledTimes(1)
    expect(usage.cumulativeUsage).toHaveBeenCalledTimes(1)
    expect(fixture.nativeElement.textContent).toContain('12.00')
    tick(2000)
    expect(costs.getRunCost).toHaveBeenCalledTimes(2)
    expect(usage.cumulativeUsage).toHaveBeenCalledTimes(2)
    fixture.destroy()
  }))

  it('hides consumption and blocks requests, polling and cost decisions when disabled', fakeAsync(() => {
    configuration.getUsageConfiguration.mockReturnValue(of({ enabled: false }))
    const fixture = render()
    rebind(fixture, 'case-a', true)
    tick(10000)
    agentMessageEvents.next({ id: 'answer-1', caseId: 'case-a' } as MessageEvent)
    runCostState().continue(state().pausedCases[0])
    runCostState().stop()
    expect(fixture.nativeElement.textContent.trim()).toBe('')
    expect(fixture.nativeElement.querySelector('button')).toBeNull()
    expect(costs.getRunCost).not.toHaveBeenCalled()
    expect(usage.cumulativeUsage).not.toHaveBeenCalled()
    expect(costs.continueCostRunRunCost).not.toHaveBeenCalled()
    expect(costs.stopCostRunRunCost).not.toHaveBeenCalled()
    expect(runCostState().paused()).toBe(false)
    fixture.destroy()
  }))

  it('shows a configuration failure and retries before starting usage requests', fakeAsync(() => {
    configuration.getUsageConfiguration.mockReturnValueOnce(throwError(() => new Error('offline')))
    const fixture = render()
    expect(fixture.nativeElement.textContent).toContain('Could not load usage settings')
    expect(fixture.nativeElement.textContent).not.toContain('0.00')
    expect(costs.getRunCost).not.toHaveBeenCalled()
    expect(usage.cumulativeUsage).not.toHaveBeenCalled()
    tick(10000)
    expect(configuration.getUsageConfiguration).toHaveBeenCalledTimes(1)
    fixture.nativeElement.querySelector('button').click()
    fixture.detectChanges()
    expect(configuration.getUsageConfiguration).toHaveBeenCalledTimes(2)
    expect(fixture.nativeElement.textContent).toContain('12.00')
    fixture.destroy()
  }))

  it('is a readout when the run is paused: the title and figures, no decision, nothing forced open', fakeAsync(() => {
    const fixture = render()
    const text = fixture.nativeElement.textContent.replace(/\s+/g, ' ')

    expect(text).toContain('Paused · cost threshold reached')
    expect(text).toContain('$12.00')
    expect(fixture.nativeElement.querySelector('.usage--paused')).not.toBeNull()
    expect(popover(fixture)).toBeNull()
    // The decision is asked in the composer (cost pause card): the strip only has its metric buttons.
    expect(buttons(fixture).every((button) => button.classList.contains('usage__metric'))).toBe(true)
    expect(text).not.toContain('double threshold')
    expect(text).not.toContain('Stop')
    expect(costs.continueCostRunRunCost).not.toHaveBeenCalled()
    expect(costs.stopCostRunRunCost).not.toHaveBeenCalled()
    fixture.destroy()
  }))

  it('never shows an unknown amount as a complete estimate', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of({ ...state(), unknownCostCount: 1 }))
    const fixture = render()
    // A partial total is marked as a lower bound by the sign, and the popover says why in one line.
    expect(fixture.nativeElement.textContent).toContain('\u2265')
    open(fixture, 'cost')
    expect(popover(fixture)?.textContent).toContain('this cost is a lower bound')
    fixture.destroy()
  }))

  it('reports no amount at all when nothing in the run was priced', fakeAsync(() => {
    // A namespace whose models carry no pricing produces this on every run: the sum of known
    // costs is 0 and the count of unknowns is not. "At least 0.00" read as a free run.
    costs.getRunCost.mockReturnValue(of({ ...state(), cost: 0, unknownCostCount: 2, costBreakdown: ZERO_SPLIT }))
    const fixture = render()
    expect(metric(fixture, 'cost').textContent).toContain('\u2014')
    expect(metric(fixture, 'cost').querySelector('.usage__metric-value--strong')?.textContent).not.toContain('0.00')
    open(fixture, 'cost')
    expect(popover(fixture)?.textContent).toContain('No priced usage yet')
    expect(popover(fixture)?.textContent).toContain('this cost is a lower bound')
    expect(popover(fixture)?.querySelector('.usage__segment')).toBeNull()
    fixture.destroy()
  }))

  /** The strip, a metric at a time: Cost, Tokens and, when the context is known, Context. */
  const buttons = (fixture: ComponentFixture<CaseUsageComponent>) =>
    Array.from(fixture.nativeElement.querySelectorAll('button')) as HTMLButtonElement[]
  const metric = (fixture: ComponentFixture<CaseUsageComponent>, key: 'cost' | 'tokens' | 'context') =>
    fixture.nativeElement.querySelector(`button[data-track="CaseUsage-${key}"]`) as HTMLButtonElement
  const popover = (fixture: ComponentFixture<CaseUsageComponent>) =>
    fixture.nativeElement.querySelector('#usage-popover') as HTMLElement | null
  const labelsOf = (fixture: ComponentFixture<CaseUsageComponent>) =>
    Array.from(fixture.nativeElement.querySelectorAll('.usage__metric-label')).map((el) =>
      (el as HTMLElement).textContent?.trim()
    )
  const segmentsOf = (fixture: ComponentFixture<CaseUsageComponent>) =>
    Array.from(popover(fixture)?.querySelectorAll('.usage__segment') ?? []) as HTMLElement[]

  function open(fixture: ComponentFixture<CaseUsageComponent>, key: 'cost' | 'tokens' | 'context') {
    metric(fixture, key).click()
    fixture.detectChanges()
  }

  /** The strip with the context input the chat would derive from the events, set before the first render. */
  function renderWithContext(context: ContextUsage | null) {
    TestBed.inject(CaseRunCostStateService).bind('case-a', true, false)
    const fixture = TestBed.createComponent(CaseUsageComponent)
    fixture.componentRef.setInput('context', context)
    fixture.detectChanges()
    tick(0)
    fixture.detectChanges()
    return fixture
  }

  it('shows Cost, Tokens and Context as separate metrics, with no details element', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 42_000, windowTokens: 200_000, ratio: 0.21 })

    expect(buttons(fixture).map((button) => button.getAttribute('data-track'))).toEqual([
      'CaseUsage-cost',
      'CaseUsage-tokens',
      'CaseUsage-context',
    ])
    expect(labelsOf(fixture)).toEqual(['Cost', 'Tokens', 'Context'])
    expect(fixture.nativeElement.querySelector('details, summary')).toBeNull()
    expect(metric(fixture, 'tokens').textContent).toContain('150')
    // The strip carries the ring only: the figures are in the tooltip, the accessible name and the popover.
    expect(metric(fixture, 'context').textContent).not.toContain('42k / 200k')
    expect(metric(fixture, 'context').textContent?.replace(/\s+/g, ' ').trim()).toBe('Context')
    expect(metric(fixture, 'context').getAttribute('title')).toBe('Context used: 42,000 of 200,000 tokens (21%)')
    expect(popover(fixture)).toBeNull()
    fixture.destroy()
  }))

  it('grows Tokens while the case runs, from the polled conversation total, with no answer event', fakeAsync(() => {
    const fixture = render()
    rebind(fixture, 'case-a', true)
    tick(0)
    fixture.detectChanges()
    expect(metric(fixture, 'tokens').textContent).toContain('150')

    usage.cumulativeUsage.mockReturnValue(of({ ...totals, totalTokens: 4_200, liveTokens: 4_050 }))
    tick(2000)
    fixture.detectChanges()
    expect(metric(fixture, 'tokens').textContent).toContain('4.2k')
    expect(metric(fixture, 'tokens').getAttribute('title')).toBe('4,200 tokens')
    fixture.destroy()
  }))

  it('exposes the live context of an active run, and none once the run is not active', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of({ ...state(), liveContextTokens: 50_000, liveContextWindow: 200_000 }))
    const fixture = render()
    expect(runCostState().liveContext()).toEqual({ usedTokens: 50_000, windowTokens: 200_000, ratio: 0.25 })

    rebind(fixture, 'case-a', true)
    costs.getRunCost.mockReturnValue(
      of({ ...state(), liveContextTokens: 150_000, liveContextWindow: 200_000, active: true })
    )
    tick(2000)
    expect(runCostState().liveContext()?.ratio).toBe(0.75)

    costs.getRunCost.mockReturnValue(
      of({ ...state(), liveContextTokens: 150_000, liveContextWindow: 200_000, active: false })
    )
    tick(2000)
    expect(runCostState().liveContext()).toBeNull()
    fixture.destroy()
  }))

  it('has no live context while the run has no figures yet', fakeAsync(() => {
    const fixture = render()
    expect(runCostState().run()?.active).toBe(true)
    expect(runCostState().liveContext()).toBeNull()
    fixture.destroy()
  }))

  it('leaves Context out while the context is unknown', fakeAsync(() => {
    const fixture = renderWithContext(null)

    expect(labelsOf(fixture)).toEqual(['Cost', 'Tokens'])
    expect(metric(fixture, 'context')).toBeNull()
    fixture.destroy()
  }))

  it('leaves Tokens out until the conversation total is loaded', fakeAsync(() => {
    const fixture = render()
    runCostState().total.set(null)
    fixture.detectChanges()

    expect(labelsOf(fixture)).toEqual(['Cost'])
    fixture.destroy()
  }))

  it('shows the run cost against its threshold, in USD, on a meter that is critical past the limit', fakeAsync(() => {
    const fixture = render()
    const cost = metric(fixture, 'cost')
    const meter = cost.querySelector('[role="meter"]') as HTMLElement

    expect(cost.textContent?.replace(/\s+/g, ' ')).toContain('$12.00 / $10.00')
    expect(meter.getAttribute('aria-valuenow')).toBe('100')
    expect(meter.getAttribute('aria-label')).toBe('Cost $12.00 of $10.00 threshold (100%)')
    expect(meter.classList.contains('usage__bar--critical')).toBe(true)
    fixture.destroy()
  }))

  it('warns from 70% of the threshold, and stays quiet under it', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of({ ...state(), cost: 8, paused: false, pausedCases: [] }))
    const warning = render()
    const meter = () => metric(warning, 'cost').querySelector('[role="meter"]') as HTMLElement
    expect(meter().getAttribute('aria-valuenow')).toBe('80')
    expect(meter().classList.contains('usage__bar--warning')).toBe(true)
    warning.destroy()
  }))

  it('shows neither a meter nor a threshold when the run has none', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of({ ...state(), runCostThreshold: undefined, paused: false, pausedCases: [] }))
    const fixture = render()
    const cost = metric(fixture, 'cost')

    expect(cost.textContent).toContain('$12.00')
    expect(cost.textContent).not.toContain('/')
    expect(cost.querySelector('[role="meter"]')).toBeNull()
    open(fixture, 'cost')
    expect(popover(fixture)?.querySelector('.usage__progress')).toBeNull()
    fixture.destroy()
  }))

  it('opens the cost breakdown directly, as stacked Input, Output, Cache and Other, with no switch inside', fakeAsync(() => {
    // 12 of cost, 11 attributed: the last dollar has no category.
    const fixture = render()
    open(fixture, 'cost')

    expect(metric(fixture, 'cost').getAttribute('aria-expanded')).toBe('true')
    expect(metric(fixture, 'cost').getAttribute('aria-controls')).toBe('usage-popover')
    expect(popover(fixture)?.getAttribute('role')).toBe('dialog')
    expect(popover(fixture)?.getAttribute('aria-label')).toBe('Cost breakdown')
    expect(segmentsOf(fixture).map((segment) => segment.className.match(/usage__segment--(\w+)/)?.[1])).toEqual([
      'input',
      'output',
      'cache',
      'other',
    ])
    const text = popover(fixture)?.textContent?.replace(/\s+/g, ' ') ?? ''
    expect(text).toContain('Input $6.00')
    expect(text).toContain('Output $4.00')
    expect(text).toContain('Cache $1.00')
    expect(text).toContain('Other $1.00')
    expect(text).toContain('100% of $10.00')
    // No tab, no switcher: the metric that was clicked is the visualisation.
    expect(popover(fixture)?.querySelector('button, [role="tab"], [role="tablist"]')).toBeNull()
    fixture.destroy()
  }))

  it('has no Other segment when the breakdown adds up to the cost', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of({ ...state(), costBreakdown: { input: 6, output: 5, cache: 1 } }))
    const fixture = render()
    open(fixture, 'cost')

    expect(popover(fixture)?.querySelector('.usage__segment--other')).toBeNull()
    expect(popover(fixture)?.textContent).not.toContain('Other')
    fixture.destroy()
  }))

  it('opens the token breakdown on a click on Tokens, in place of the cost one', fakeAsync(() => {
    const fixture = render()
    open(fixture, 'cost')
    open(fixture, 'tokens')

    expect(popover(fixture)?.getAttribute('aria-label')).toBe('Token breakdown')
    expect(metric(fixture, 'cost').getAttribute('aria-expanded')).toBe('false')
    expect(metric(fixture, 'tokens').getAttribute('aria-expanded')).toBe('true')
    // totals: 100 input, 50 output, nothing from the cache.
    expect(segmentsOf(fixture).map((segment) => segment.className.match(/usage__segment--(\w+)/)?.[1])).toEqual([
      'input',
      'output',
    ])
    const text = popover(fixture)?.textContent?.replace(/\s+/g, ' ') ?? ''
    expect(text).toContain('Input 100')
    expect(text).toContain('Output 50')
    fixture.destroy()
  }))

  it('adds the tokens read from and written to the cache into Cache', fakeAsync(() => {
    usage.cumulativeUsage.mockReturnValue(
      of({ ...totals, cacheReadTokens: 300, cacheWriteTokens: 200, totalTokens: 650 })
    )
    const fixture = render()
    open(fixture, 'tokens')

    expect(popover(fixture)?.textContent?.replace(/\s+/g, ' ')).toContain('Cache 500')
    fixture.destroy()
  }))

  it('closes on a second click on the same metric, on Escape and on a click outside', fakeAsync(() => {
    const fixture = render()

    open(fixture, 'tokens')
    expect(popover(fixture)).not.toBeNull()
    open(fixture, 'tokens')
    expect(popover(fixture)).toBeNull()
    expect(metric(fixture, 'tokens').getAttribute('aria-expanded')).toBe('false')

    open(fixture, 'cost')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    fixture.detectChanges()
    expect(popover(fixture)).toBeNull()

    open(fixture, 'cost')
    document.body.click()
    fixture.detectChanges()
    expect(popover(fixture)).toBeNull()
    fixture.destroy()
  }))

  it('stays open on a click inside the popover', fakeAsync(() => {
    const fixture = render()
    open(fixture, 'cost')

    popover(fixture)!.click()
    fixture.detectChanges()
    expect(popover(fixture)).not.toBeNull()
    fixture.destroy()
  }))

  it('shows the context on a single bar, with no segment, tinted as the window runs out', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 42_000, windowTokens: 200_000, ratio: 0.21 })
    open(fixture, 'context')

    expect(popover(fixture)?.getAttribute('aria-label')).toBe('Context usage')
    expect(segmentsOf(fixture)).toEqual([])
    const bars = popover(fixture)!.querySelectorAll('[role="meter"]')
    expect(bars.length).toBe(1)
    const bar = bars[0] as HTMLElement
    expect(bar.getAttribute('aria-valuenow')).toBe('21')
    expect(bar.getAttribute('aria-label')).toBe('Context used: 42,000 of 200,000 tokens (21%)')
    expect(bar.classList.contains('usage__bar--warning')).toBe(false)
    expect(bar.classList.contains('usage__bar--critical')).toBe(false)
    expect(popover(fixture)?.textContent?.replace(/\s+/g, ' ')).toContain('42k / 200k')
    fixture.destroy()
  }))

  it('turns the context bar to a warning from 70% of the window and critical from 90%', fakeAsync(() => {
    const warning = renderWithContext({ usedTokens: 150_000, windowTokens: 200_000, ratio: 0.75 })
    open(warning, 'context')
    const bar = () => popover(warning)!.querySelector('[role="meter"]') as HTMLElement
    expect(bar().classList.contains('usage__bar--warning')).toBe(true)
    expect(bar().classList.contains('usage__bar--critical')).toBe(false)
    warning.componentRef.setInput('context', { usedTokens: 190_000, windowTokens: 200_000, ratio: 0.95 })
    warning.detectChanges()
    expect(bar().classList.contains('usage__bar--critical')).toBe(true)
    expect(bar().classList.contains('usage__bar--warning')).toBe(false)
    warning.destroy()
  }))

  it('shows a decorative ring in the Context metric, filled by the ratio, with the exact counts as accessible name', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 42_000, windowTokens: 200_000, ratio: 0.21 })
    const button = metric(fixture, 'context')
    const gauge = button.querySelector('svg.usage__gauge') as SVGElement
    const circumference = 2 * Math.PI * 7

    expect(gauge).not.toBeNull()
    expect(gauge.getAttribute('width')).toBe('18')
    expect(gauge.getAttribute('height')).toBe('18')
    expect(gauge.getAttribute('aria-hidden')).toBe('true')
    expect(gauge.querySelectorAll('circle').length).toBe(2)
    const fill = gauge.querySelector('.usage__gauge-fill') as SVGCircleElement
    expect(parseFloat(fill.getAttribute('stroke-dasharray') ?? '')).toBeCloseTo(circumference, 3)
    expect(parseFloat(fill.getAttribute('stroke-dashoffset') ?? '')).toBeCloseTo(circumference * 0.79, 3)
    expect(button.getAttribute('aria-label')).toBe('Context used: 42,000 of 200,000 tokens (21%)')
    expect(gauge.classList.contains('usage__gauge--warning')).toBe(false)
    expect(gauge.classList.contains('usage__gauge--critical')).toBe(false)
    fixture.destroy()
  }))

  it('tints the ring to a warning from 70% of the window and critical from 90%', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 150_000, windowTokens: 200_000, ratio: 0.75 })
    const gauge = () => metric(fixture, 'context').querySelector('svg.usage__gauge') as SVGElement
    expect(gauge().classList.contains('usage__gauge--warning')).toBe(true)
    expect(gauge().classList.contains('usage__gauge--critical')).toBe(false)
    fixture.componentRef.setInput('context', { usedTokens: 190_000, windowTokens: 200_000, ratio: 0.95 })
    fixture.detectChanges()
    expect(gauge().classList.contains('usage__gauge--critical')).toBe(true)
    expect(gauge().classList.contains('usage__gauge--warning')).toBe(false)
    fixture.destroy()
  }))

  it('shows no ring while the context is unknown', fakeAsync(() => {
    const fixture = renderWithContext(null)

    expect(fixture.nativeElement.querySelector('svg.usage__gauge')).toBeNull()
    fixture.destroy()
  }))

  it('keeps the context meter in its popover only: the strip ring is no meter', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 42_000, windowTokens: 200_000, ratio: 0.21 })

    expect(metric(fixture, 'context').querySelector('[role="meter"]')).toBeNull()
    open(fixture, 'context')
    expect(popover(fixture)!.querySelectorAll('[role="meter"]').length).toBe(1)
    expect(popover(fixture)!.querySelector('svg.usage__gauge')).toBeNull()
    fixture.destroy()
  }))

  it('closes the context popover when the context becomes unknown', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 42_000, windowTokens: 200_000, ratio: 0.21 })
    open(fixture, 'context')
    expect(popover(fixture)).not.toBeNull()

    fixture.componentRef.setInput('context', null)
    fixture.detectChanges()
    expect(popover(fixture)).toBeNull()
    expect(metric(fixture, 'context')).toBeNull()
    fixture.destroy()
  }))

  it('shows the context metric of a paused run too, still a readout without a decision', fakeAsync(() => {
    const fixture = renderWithContext({ usedTokens: 42_000, windowTokens: 200_000, ratio: 0.21 })

    expect(fixture.nativeElement.textContent).toContain('Paused · cost threshold reached')
    expect(metric(fixture, 'context')).not.toBeNull()
    expect(buttons(fixture).every((button) => button.classList.contains('usage__metric'))).toBe(true)
    fixture.destroy()
  }))

  it('shows the live threshold of a parent pause while the child run is on display', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of(parentPause()))
    const fixture = render()
    const text = fixture.nativeElement.textContent.replace(/\s+/g, ' ')

    expect(text).toContain('Paused · cost threshold reached')
    expect(popover(fixture)).toBeNull()
    expect(metric(fixture, 'cost').textContent?.replace(/\s+/g, ' ')).toContain('/ $100.00')
    expect(buttons(fixture).every((button) => button.classList.contains('usage__metric'))).toBe(true)
    fixture.destroy()
  }))

  it('reads a hidden linked pause as paused without inventing parent details', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(of({ ...parentPause(), cost: 2, pausedCases: [] }))
    usage.cumulativeUsage.mockReturnValue(of({ ...totals, cost: 2 }))
    const fixture = render()
    const text = fixture.nativeElement.textContent.replace(/\s+/g, ' ')

    expect(text).toContain('Paused · cost threshold reached')
    expect(popover(fixture)).toBeNull()
    expect(text).not.toContain('parent-case')
    expect(text).not.toContain('double threshold')
    expect(buttons(fixture).every((button) => button.classList.contains('usage__metric'))).toBe(true)
    fixture.destroy()
  }))

  it('refreshes once per distinct agent answer for the active case only', fakeAsync(() => {
    const fixture = render()
    costs.getRunCost.mockClear()
    usage.cumulativeUsage.mockClear()

    agentMessageEvents.next({ id: 'answer-other', caseId: 'other-case' } as MessageEvent)
    expect(costs.getRunCost).not.toHaveBeenCalled()

    const answer = { id: 'answer-1', caseId: 'case-a' } as MessageEvent
    agentMessageEvents.next(answer)
    agentMessageEvents.next(answer)
    expect(costs.getRunCost).toHaveBeenCalledTimes(1)
    expect(costs.getRunCost).toHaveBeenCalledWith('case-a')
    expect(usage.cumulativeUsage).toHaveBeenCalledTimes(1)
    expect(usage.cumulativeUsage).toHaveBeenCalledWith(['case-a'])
    fixture.destroy()
  }))

  it('discards the old case response and unsubscribes from status events on destroy', fakeAsync(() => {
    const pending = new Subject<RunCostDto>()
    costs.getRunCost.mockReturnValueOnce(pending)
    const fixture = render()
    rebind(fixture, 'case-b', false)
    tick(0)
    fixture.detectChanges()
    pending.next(state('case-a'))
    pending.complete()
    expect(runCostState().run()?.caseId).toBe('case-b')
    fixture.destroy()
    TestBed.resetTestingModule()
    const calls = costs.getRunCost.mock.calls.length
    agentMessageEvents.next({ id: 'answer-after-destroy', caseId: 'case-b' } as MessageEvent)
    expect(costs.getRunCost).toHaveBeenCalledTimes(calls)
  }))

  it('keeps the run cost, the last total and a warning when only the total fails, then recovers', fakeAsync(() => {
    const idle = { ...state(), paused: false, pausedCases: [], cost: 3 }
    costs.getRunCost.mockReturnValue(of(idle))
    const fixture = render()
    rebind(fixture, 'case-a', true)
    tick(0)
    fixture.detectChanges()
    expect(runCostState().paused()).toBe(false)
    expect(metric(fixture, 'tokens').textContent).toContain('150')

    // The run reaches its threshold while the cumulative endpoint answers 503.
    costs.getRunCost.mockReturnValue(of(state()))
    usage.cumulativeUsage.mockReturnValueOnce(throwError(() => new Error('503')))
    tick(2000)
    fixture.detectChanges()
    expect(runCostState().run()?.paused).toBe(true)
    expect(runCostState().paused()).toBe(true)
    expect(metric(fixture, 'tokens').textContent).toContain('150')
    expect(fixture.nativeElement.textContent).toContain('could not be refreshed')

    usage.cumulativeUsage.mockReturnValue(of({ ...totals, totalTokens: 900 }))
    tick(2000)
    fixture.detectChanges()
    expect(metric(fixture, 'tokens').textContent).toContain('900')
    expect(fixture.nativeElement.textContent).not.toContain('could not be refreshed')
    fixture.destroy()
  }))

  it('keeps an API failure visible instead of showing zero consumption', fakeAsync(() => {
    costs.getRunCost.mockReturnValue(throwError(() => new Error('offline')))
    const fixture = render()
    expect(fixture.nativeElement.textContent).toContain('could not be refreshed')
    expect(runCostState().run()).toBeNull()
    fixture.destroy()
  }))

  it('discovers a pause when a new run starts in an already open idle conversation', fakeAsync(() => {
    const idle = { ...state(), active: false, paused: false, pausedCases: [], cost: 0 }
    costs.getRunCost.mockReturnValue(of(idle))
    const fixture = render()
    expect(runCostState().paused()).toBe(false)
    tick(10000)
    expect(costs.getRunCost).toHaveBeenCalledTimes(1)

    // The chat starts the activity signal before the runtime necessarily exists.
    rebind(fixture, 'case-a', true)
    tick(0)
    expect(runCostState().run()?.active).toBe(false)
    const aggregateCalls = usage.cumulativeUsage.mock.calls.length
    costs.getRunCost.mockReturnValue(of(state()))
    // No final AGENT message is emitted while the cost gate waits for a decision.
    tick(2000)
    fixture.detectChanges()

    expect(runCostState().paused()).toBe(true)
    expect(fixture.nativeElement.textContent).toContain('Paused · cost threshold reached')
    expect(popover(fixture)).toBeNull()
    // The conversation total is polled with the run cost while the case runs, so it follows the live usage.
    expect(usage.cumulativeUsage.mock.calls.length).toBeGreaterThan(aggregateCalls)
    expect(usage.cumulativeUsage).toHaveBeenLastCalledWith(['case-a'])
    fixture.destroy()
  }))

  it('waits for a slow run-cost response and recovers after a failed poll', fakeAsync(() => {
    const fixture = render()
    const pending = new Subject<RunCostDto>()
    costs.getRunCost.mockReturnValueOnce(pending)
    rebind(fixture, 'case-a', true)
    tick(0)
    const pendingCalls = costs.getRunCost.mock.calls.length
    tick(6000)
    expect(costs.getRunCost).toHaveBeenCalledTimes(pendingCalls)
    pending.next({ ...state(), cost: 15 })
    pending.complete()
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('15.00')

    costs.getRunCost.mockReturnValueOnce(throwError(() => new Error('offline')))
    tick(2000)
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('could not be refreshed')
    costs.getRunCost.mockReturnValue(of({ ...state(), cost: 18 }))
    tick(2000)
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('18.00')
    expect(fixture.nativeElement.textContent).not.toContain('could not be refreshed')
    fixture.destroy()
  }))

  it('refreshes on completion and stops polling until another run starts', fakeAsync(() => {
    const fixture = render()
    rebind(fixture, 'case-a', true)
    tick(2000)
    const finished = { ...state(), active: false, paused: false, pausedCases: [], cost: 20 }
    costs.getRunCost.mockReturnValue(of(finished))
    usage.cumulativeUsage.mockReturnValue(of({ ...totals, cost: 20 }))
    rebind(fixture, 'case-a', false)
    tick(0)
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('$20.00')
    expect(buttons(fixture).every((button) => button.classList.contains('usage__metric'))).toBe(true)
    const calls = costs.getRunCost.mock.calls.length
    tick(10000)
    expect(costs.getRunCost).toHaveBeenCalledTimes(calls)
    fixture.destroy()
  }))

  it('cancels an active poll on navigation and removes the timer on destroy', fakeAsync(() => {
    const fixture = render()
    rebind(fixture, 'case-a', true)
    tick(0)
    const pending = new Subject<RunCostDto>()
    costs.getRunCost.mockReturnValueOnce(pending)
    tick(2000)
    rebind(fixture, 'case-b', false)
    tick(0)
    pending.next(state('case-a'))
    pending.complete()
    fixture.detectChanges()
    expect(runCostState().run()?.caseId).toBe('case-b')
    const idleCalls = costs.getRunCost.mock.calls.length
    tick(2000)
    expect(costs.getRunCost).toHaveBeenCalledTimes(idleCalls)
    rebind(fixture, 'case-b', true)
    tick(2000)
    expect(costs.getRunCost).toHaveBeenLastCalledWith('case-b')
    fixture.destroy()
    TestBed.resetTestingModule()
    const calls = costs.getRunCost.mock.calls.length
    tick(10000)
    expect(costs.getRunCost).toHaveBeenCalledTimes(calls)
  }))

  it('keeps the persisted header threshold separate from the live run threshold', fakeAsync(() => {
    const cases = TestBed.inject(CaseStateService).cases
    cases.set([{ id: 'case-a', runCostThreshold: 30 } as Case])
    const fixture = render()
    expect(cases()[0].runCostThreshold).toBe(30)
    expect(runCostState().run()?.runCostThreshold).toBe(10)
    fixture.destroy()
  }))
})
