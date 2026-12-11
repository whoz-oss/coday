import { CostSummary, FactoryRun, FrozenUsage } from './models'

/** The cost and token figures of one run, as shown on a cost surface. Null means unavailable, never zero. */
export interface RunCostFigures {
  /** Run cost in USD, null when analytics are unavailable. */
  cost: number | null
  /** Number of cost units with an unknown price; null when completeness cannot be established. */
  unknownCostCount: number | null
  /** Run total tokens, null when unavailable. */
  tokens: number | null
}

export const UNAVAILABLE_FIGURES: RunCostFigures = { cost: null, unknownCostCount: null, tokens: null }

/**
 * The figures of a run from the per-run usage the cockpit displays. A run the loaded summaries do not cover, or one
 * the summary marks unavailable, is unavailable (never zero), so the totals count it as one lower-bound unit.
 */
export function figuresFromSummary(
  run: FactoryRun,
  displayed: ReadonlyMap<string, ReadonlyMap<string, FrozenUsage>>
): RunCostFigures {
  const state = run.namespaceId ? displayed.get(run.namespaceId)?.get(run.id) : undefined
  return state?.kind === 'entry'
    ? { cost: state.usage.cost, unknownCostCount: state.usage.unknownCostCount, tokens: state.usage.totalTokens }
    : UNAVAILABLE_FIGURES
}

/** Completeness-aware totals of a set of runs, shared by every cost surface of the cockpit. */
export interface AggregatedCosts {
  /** Sum of the known run costs; null only when no run has a known cost. */
  workflowsUsd: number | null
  /**
   * Number of unpriced cost units (lower-bound units). A run whose cost is unavailable counts as one unit,
   * so the total is rendered as a lower bound. Null when completeness cannot be established.
   */
  unknownCostCount: number | null
  /** Sum of the known run token totals; null when no run has known tokens. */
  totalTokens: number | null
  /** Number of runs whose token total is unavailable (lower-bound units). */
  unknownTokenCount: number | null
}

/** Cost and tokens of a card run: the run-wide summary when present, else the mapped card figures. */
export function figuresOf(run: FactoryRun): RunCostFigures {
  return run.run
    ? { cost: run.run.costUsd, unknownCostCount: run.run.unknownCostCount ?? null, tokens: run.run.tokens }
    : { cost: run.costUsd, unknownCostCount: run.unknownCostCount ?? null, tokens: run.tokens }
}

/**
 * Aggregate the costs and tokens of a set of runs.
 *
 * An unavailable run never collapses the whole total: the known runs are still summed and each missing one counts
 * as a lower-bound unit. An empty input legitimately totals zero, while a non-empty input where nothing is known
 * yields null, so an unavailable figure is never presented as an exact zero.
 */
export function aggregateCosts(figures: readonly RunCostFigures[]): AggregatedCosts {
  if (figures.length === 0) {
    return { workflowsUsd: 0, unknownCostCount: 0, totalTokens: 0, unknownTokenCount: 0 }
  }

  const knownCosts = figures.filter((figure) => figure.cost !== null)
  const unavailableCostRuns = figures.length - knownCosts.length
  const workflowsUsd =
    knownCosts.length === 0 ? null : knownCosts.reduce<number>((sum, figure) => sum + (figure.cost ?? 0), 0)
  const unknownCostCount =
    knownCosts.length === 0 || knownCosts.some((figure) => figure.unknownCostCount == null)
      ? null
      : knownCosts.reduce<number>((sum, figure) => sum + (figure.unknownCostCount ?? 0), 0) + unavailableCostRuns

  const knownTokens = figures.filter((figure) => figure.tokens !== null)
  const totalTokens =
    knownTokens.length === 0 ? null : knownTokens.reduce<number>((sum, figure) => sum + (figure.tokens ?? 0), 0)
  const unknownTokenCount = knownTokens.length === 0 ? null : figures.length - knownTokens.length

  return { workflowsUsd, unknownCostCount, totalTokens, unknownTokenCount }
}

/** Aggregate the cards of a set of runs on the same rule as every other cost surface. */
export function aggregateRuns(runs: readonly FactoryRun[]): AggregatedCosts {
  return aggregateCosts(runs.map(figuresOf))
}

export function isRunInProgress(run: FactoryRun): boolean {
  return run.status !== 'destroyed' && (run.run?.cardState === 'running' || run.run?.cardState === 'waiting_human')
}

export function summarizeRuns(runs: readonly FactoryRun[]): CostSummary {
  const { workflowsUsd, ...usage } = aggregateRuns(runs)
  return { inProgress: runs.filter(isRunInProgress).length, costUsd: workflowsUsd, ...usage }
}
