import { DecimalPipe } from '@angular/common'
import { CostPipe } from '../../pipes/cost.pipe'
import { TokenCountPipe } from '../../pipes/token-count.pipe'
import { ChangeDetectionStrategy, Component, computed, inject, input } from '@angular/core'
import { CaseRunCostStateService } from '../../services/case-run-cost-state.service'
import { ContextUsage } from '../case-chat/turn-metrics'

/** Ratio of the context window from which the gauge turns to a warning, then to an error. */
const CONTEXT_WARNING_RATIO = 0.7
const CONTEXT_CRITICAL_RATIO = 0.9
/** Radius of the gauge ring in its 18 x 18 viewBox, and the length of its circumference. */
const GAUGE_RADIUS = 7
const GAUGE_CIRCUMFERENCE = 2 * Math.PI * GAUGE_RADIUS

/**
 * Read-only usage strip of the case: the figures of the run and of the conversation. It holds no decision: when the
 * run reaches its cost threshold the strip says so, and the decision is asked in the composer (agentos-cost-pause-card).
 * The state, and its polling, belong to the chat that provides {@link CaseRunCostStateService}.
 *
 * The strip also carries the context gauge: how full the context window of the model is after the latest turn. The chat
 * derives it from the events and passes it in; without it (unknown figures) no gauge is drawn.
 */
@Component({
  selector: 'agentos-case-usage',
  imports: [DecimalPipe, CostPipe, TokenCountPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './case-usage.component.html',
  styleUrl: './case-usage.component.scss',
})
export class CaseUsageComponent {
  private readonly runCost = inject(CaseRunCostStateService)
  readonly configuration = this.runCost.configuration
  readonly run = this.runCost.run
  readonly total = this.runCost.total
  readonly error = this.runCost.error

  /** Context of the latest turn that reported it, or null when unknown. */
  readonly context = input<ContextUsage | null>(null)

  protected readonly circumference = GAUGE_CIRCUMFERENCE
  protected readonly radius = GAUGE_RADIUS
  protected readonly percent = computed(() => Math.round((this.context()?.ratio ?? 0) * 100))
  protected readonly level = computed<'ok' | 'warning' | 'critical'>(() => {
    const ratio = this.context()?.ratio ?? 0
    return ratio >= CONTEXT_CRITICAL_RATIO ? 'critical' : ratio >= CONTEXT_WARNING_RATIO ? 'warning' : 'ok'
  })
  protected readonly dashOffset = computed(() => GAUGE_CIRCUMFERENCE * (1 - (this.context()?.ratio ?? 0)))
  /** Exact counts, for the tooltip and the accessible name of the gauge. */
  protected readonly contextLabel = computed(() => {
    const context = this.context()
    return context
      ? `Context used: ${context.usedTokens.toLocaleString('en-US')} of ${context.windowTokens.toLocaleString('en-US')} tokens (${this.percent()}%)`
      : ''
  })
}
