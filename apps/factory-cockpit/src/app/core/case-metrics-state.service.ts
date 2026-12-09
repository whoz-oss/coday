import { Injectable, computed, signal } from '@angular/core'
import { AgentAttempt, CaseCost } from './models'

/** Cumulative step-case cost and attempt duration (not workflow totals). */
export interface AttemptMetrics {
  caseId: string
  runCost: number | null
  runCostPartial: boolean | null
  costState: 'loading' | 'unavailable' | 'ready'
  attemptDurationSec: number | null
  attemptStartedAt: string | null
  attemptCompletedAt: string | null
  attemptNumber: number
}

/** Missing, invalid or reversed timestamps do not imply a zero duration. */
export function computeAttemptDuration(attempt: AgentAttempt): number | null {
  const { startedAt, completedAt } = attempt
  if (!startedAt || !completedAt) return null
  const start = Date.parse(startedAt)
  const end = Date.parse(completedAt)
  if (!Number.isFinite(start) || !Number.isFinite(end)) return null
  const sec = (end - start) / 1000
  return sec >= 0 ? Math.round(sec) : null
}

export function mapToAttemptMetrics(
  caseId: string,
  cost: CaseCost | null | undefined,
  attempt: AgentAttempt | null
): AttemptMetrics {
  return {
    caseId,
    runCost: cost?.cost ?? null,
    runCostPartial: cost?.unknownCostCount == null ? null : cost.unknownCostCount > 0,
    costState: cost === undefined ? 'loading' : cost?.cost == null ? 'unavailable' : 'ready',
    attemptDurationSec: attempt ? computeAttemptDuration(attempt) : null,
    attemptStartedAt: attempt?.startedAt ?? null,
    attemptCompletedAt: attempt?.completedAt ?? null,
    attemptNumber: attempt?.attemptNumber ?? 0,
  }
}

/** Component-scoped state for the selected attempt's metrics. */
@Injectable()
export class CaseMetricsStateService {
  readonly state = signal<'idle' | 'ready'>('idle')
  readonly metrics = signal<AttemptMetrics | null>(null)
  readonly hasMetrics = computed(() => this.state() === 'ready' && this.metrics() !== null)

  activate(caseId: string, attempt: AgentAttempt | null, cost: CaseCost | null | undefined): void {
    this.metrics.set(mapToAttemptMetrics(caseId, cost, attempt))
    this.state.set('ready')
  }

  clear(): void {
    this.state.set('idle')
    this.metrics.set(null)
  }
}
