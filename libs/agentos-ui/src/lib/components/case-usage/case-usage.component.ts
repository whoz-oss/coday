import { NgTemplateOutlet } from '@angular/common'
import { ChangeDetectionStrategy, Component, computed, ElementRef, inject, input, signal } from '@angular/core'
import { ButtonDirective, NoticeComponent, SpinnerComponent } from '@whoz-oss/design-system'
import { CostPipe, PLATFORM_CURRENCY } from '../../pipes/cost.pipe'
import { TokenCountPipe } from '../../pipes/token-count.pipe'
import { CaseRunCostStateService } from '../../services/case-run-cost-state.service'
import { ContextUsage } from '../case-chat/turn-metrics'
import { costParts, stackedSegments, thresholdRatio, tokenParts } from './usage-breakdown'

/** Ratio of the cost threshold, or of the context window, from which a bar turns to a warning. */
const WARNING_RATIO = 0.7
/** Ratio of the context window from which its bar turns to an error. */
const CONTEXT_CRITICAL_RATIO = 0.9
/** Radius of the context ring, in the 18x18 viewBox of its svg. */
const GAUGE_RADIUS = 7
const GAUGE_CIRCUMFERENCE = 2 * Math.PI * GAUGE_RADIUS

/** The three metrics of the strip, each one opens its own breakdown. */
export type UsageMetric = 'cost' | 'tokens' | 'context'

/**
 * Read-only usage strip of the case: three metrics (cost, tokens, context), each one a button that opens its own
 * breakdown in a popover under the strip. It holds no decision: when the run reaches its cost threshold the strip says
 * so, and the decision is asked in the composer (agentos-cost-pause-card).
 * The state, and its polling, belong to the chat that provides {@link CaseRunCostStateService}.
 *
 * The cost is the one the threshold guards: the run since the last message of the user, delegated work included. Its
 * stacked bar splits that same cost; what the service could not attribute to a category is shown as `Other`.
 * The context is the one of the running case while it works (the latest LLM call of the case itself, never its
 * sub-cases), else the one of the latest turn; the chat derives it and passes it in, and without it (unknown figures)
 * the metric is left out. In the strip the Context metric is a ring only (decorative, its exact figures are in the
 * tooltip and the accessible name), and its popover carries the figures and the single bar (the meter).
 */
@Component({
  selector: 'agentos-case-usage',
  imports: [ButtonDirective, NgTemplateOutlet, NoticeComponent, SpinnerComponent, CostPipe, TokenCountPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './case-usage.component.html',
  styleUrl: './case-usage.component.scss',
  host: {
    '(document:keydown.escape)': 'close()',
    '(document:click)': 'closeOnOutsideClick($event)',
  },
})
export class CaseUsageComponent {
  private readonly runCost = inject(CaseRunCostStateService)
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef)
  readonly configuration = this.runCost.configuration
  readonly run = this.runCost.run
  readonly total = this.runCost.total
  readonly error = this.runCost.error

  /** Context of the running case, else of the latest turn that reported it; null when unknown. */
  readonly context = input<ContextUsage | null>(null)

  /** The currency the costs are printed in: the platform has a single one. */
  protected readonly currency = PLATFORM_CURRENCY

  private readonly requested = signal<UsageMetric | null>(null)
  /** The metric whose popover is open; null when none, or when its figures are gone (a context that became unknown). */
  protected readonly open = computed<UsageMetric | null>(() => {
    const metric = this.requested()
    if (metric === 'tokens' && !this.total()) return null
    if (metric === 'context' && !this.context()) return null
    if (metric === 'cost' && !this.run()) return null
    return metric
  })

  protected readonly costSegments = computed(() => {
    const run = this.run()
    return run ? stackedSegments(costParts(run)) : []
  })
  protected readonly tokenSegments = computed(() => {
    const total = this.total()
    return total ? stackedSegments(tokenParts(total)) : []
  })
  /** How far the run cost is from its threshold, from 0 to 1; null without a threshold. */
  protected readonly costRatio = computed(() => {
    const run = this.run()
    return run ? thresholdRatio(run.cost, run.runCostThreshold) : null
  })
  protected readonly costPercent = computed(() => Math.round((this.costRatio() ?? 0) * 100))
  protected readonly costLevel = computed<'ok' | 'warning' | 'critical'>(() => {
    const ratio = this.costRatio() ?? 0
    return ratio >= 1 ? 'critical' : ratio >= WARNING_RATIO ? 'warning' : 'ok'
  })

  protected readonly gaugeRadius = GAUGE_RADIUS
  protected readonly gaugeCircumference = GAUGE_CIRCUMFERENCE
  /** How much of the ring is left empty: the ring fills clockwise by the context ratio. */
  protected readonly contextDashOffset = computed(() => GAUGE_CIRCUMFERENCE * (1 - (this.context()?.ratio ?? 0)))

  protected readonly contextPercent = computed(() => Math.round((this.context()?.ratio ?? 0) * 100))
  protected readonly contextLevel = computed<'ok' | 'warning' | 'critical'>(() => {
    const ratio = this.context()?.ratio ?? 0
    return ratio >= CONTEXT_CRITICAL_RATIO ? 'critical' : ratio >= WARNING_RATIO ? 'warning' : 'ok'
  })
  /** Exact counts, for the tooltip and the accessible name of the context bar. */
  protected readonly contextLabel = computed(() => {
    const context = this.context()
    return context
      ? `Context used: ${context.usedTokens.toLocaleString('en-US')} of ${context.windowTokens.toLocaleString('en-US')} tokens (${this.contextPercent()}%)`
      : ''
  })

  /** Opens the popover of [metric]; a second click on the same metric closes it, another metric takes its place. */
  protected toggle(metric: UsageMetric): void {
    this.requested.update((current) => (current === metric ? null : metric))
  }

  protected close(): void {
    if (this.requested() !== null) this.requested.set(null)
  }

  protected closeOnOutsideClick(event: Event): void {
    if (this.requested() !== null && !this.host.nativeElement.contains(event.target as Node)) this.close()
  }
}
