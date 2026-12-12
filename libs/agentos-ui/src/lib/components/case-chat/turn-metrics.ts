import { AgentFinishedEvent, CaseEvent, LlmUsage, RunCostDto } from '@whoz-oss/agentos-api-client'

/**
 * What one agent turn cost, shown under the answer it produced.
 *
 * The figures were already travelling on [AgentFinishedEvent]: the service enriches it with
 * `usageAccumulator.total`, the usage of every LLM call of that turn. Until now the front rendered
 * that event as a collapsed "Agent finished" log line, so the only costs on screen were the run and
 * conversation totals in the usage panel — which answer "how much so far", never "how much was
 * that answer".
 */
export interface TurnMetrics {
  /** Tokens the turn reported, every call and every counter included. */
  totalTokens: number
  /** Estimated cost of this turn, or undefined when the model has no pricing configured. */
  cost?: number
  /**
   * Non-zero when [cost] misses spend it cannot see: the turn delegated, and a delegate runs in
   * its own sub-case with its own accumulator, so the figure on this event covers the parent's
   * own calls alone. Fed to the cost pipe, which then marks the figure as a lower bound.
   */
  costUnknownCount: number
  /** Conversation cost up to and including this turn, summing the turns whose price is known. */
  cumulativeCost: number
  /**
   * How much of the conversation so far this total cannot account for: turns with no pricing,
   * turns that delegated, and turns whose event carried no usage at all.
   *
   * A count rather than a flag, and reported rather than hiding the row: the same `≥` the usage
   * panel uses for the identical situation, instead of a second rule that says nothing.
   */
  cumulativeUnknownCount: number
  /** Wall-clock time from the agent starting to it finishing. */
  durationMs?: number
  llmModel?: string
  llmProvider?: string
}

/**
 * Longest duration still read as one turn's latency: anything above is treated as unknown.
 *
 * A turn is bounded by its `AgentRunningEvent` and its `AgentFinishedEvent`, and nothing guarantees
 * the pair belongs together — a run killed without a finished event, a case resumed the next day,
 * or events arriving out of order all produce a difference that is real arithmetic and nonsense as
 * a latency. Reporting "14 h" under an answer would discredit the figures beside it.
 */
export const MAX_TURN_DURATION_MS = 6 * 60 * 60 * 1000

/** Zero on every counter: a turn that reported nothing worth showing. */
function reportsNothing(usage: LlmUsage): boolean {
  return (
    usage.totalTokens === 0 &&
    usage.inputTokens === 0 &&
    usage.outputTokens === 0 &&
    usage.cacheReadTokens === 0 &&
    usage.cacheWriteTokens === 0 &&
    !usage.estimatedCostUsd
  )
}

/**
 * The metrics of every agent turn in [events], keyed by the id of its `AgentFinishedEvent`.
 *
 * Returns nothing for a turn whose event carries no usage: usage tracking can be off
 * (`agentos.usage.enabled`), and a turn interrupted before its first LLM call reports zeros. An
 * absent entry is what lets the caller render no footer at all rather than a row of zeros that
 * would read as a free answer.
 *
 * [TurnMetrics.cumulativeCost] stops being produced as soon as one turn is unpriced, for the same
 * reason the service keeps `unknownCostCount` apart from its sums: a total that silently skipped a
 * turn is indistinguishable from a complete one.
 */
export function buildTurnMetrics(events: CaseEvent[]): Map<string, TurnMetrics> {
  const metrics = new Map<string, TurnMetrics>()
  let runningAt: number | undefined
  let delegatedThisTurn = false
  let cumulative = 0
  let unknown = 0

  for (const event of events) {
    if (event.type === 'AgentRunningEvent') {
      runningAt = Date.parse(event.timestamp)
      delegatedThisTurn = false
      continue
    }
    // A sub-case spends on its own accumulator, so whatever this turn reports is short of what it
    // actually caused.
    if (event.type === 'SubCaseStartedEvent') {
      delegatedThisTurn = true
      continue
    }
    if (event.type !== 'AgentFinishedEvent') continue

    const finished = event as AgentFinishedEvent
    const startedAt = runningAt
    const delegated = delegatedThisTurn
    runningAt = undefined
    delegatedThisTurn = false

    const usage = finished.llmUsage
    if (!usage) {
      // The event was never enriched. Either usage tracking is off — and then no turn has figures,
      // so no total is shown at all — or the service emitted the synthetic finished event it builds
      // when a run throws, which skips the enrichment while the spend is still recorded. Counting
      // it as nothing would make every later total look complete while missing that spend.
      unknown += 1
      continue
    }
    if (reportsNothing(usage)) continue

    const cost = usage.estimatedCostUsd
    if (cost === undefined) unknown += 1
    else cumulative += cost
    if (delegated) unknown += 1

    metrics.set(finished.id, {
      totalTokens: usage.totalTokens,
      cost,
      costUnknownCount: delegated ? 1 : 0,
      cumulativeCost: cumulative,
      cumulativeUnknownCount: unknown,
      durationMs: turnDuration(startedAt, finished.timestamp),
      llmModel: finished.llmModel,
      llmProvider: finished.llmProvider,
    })
  }

  return metrics
}

/**
 * How full the context window of the model is, as of the latest agent turn that reported it.
 *
 * The backend sends two figures on `AgentFinishedEvent`: the context size of the last LLM call of the
 * run (prompt, cache and its output, not the sum of the turn, which adds every tool round) and the
 * context window of the model that ran.
 */
export interface ContextUsage {
  usedTokens: number
  windowTokens: number
  /** Used over window, from 0 to 1: a context larger than its window reads as full. */
  ratio: number
}

/**
 * The context of the latest agent turn that carries it, or null when none does or its window is unknown.
 *
 * Walks back to the last finished event with a context size, so a synthetic finished event without
 * figures (a failed run) does not clear the gauge. An unknown figure is never turned into an empty gauge.
 */
export function latestContextUsage(events: CaseEvent[]): ContextUsage | null {
  for (let index = events.length - 1; index >= 0; index--) {
    const event = events[index]
    if (event?.type !== 'AgentFinishedEvent') continue
    const { contextTokens, contextWindow } = event as AgentFinishedEvent
    if (contextTokens === undefined || !Number.isFinite(contextTokens) || contextTokens <= 0) continue
    if (contextWindow === undefined || !Number.isFinite(contextWindow) || contextWindow <= 0) return null
    return {
      usedTokens: contextTokens,
      windowTokens: contextWindow,
      ratio: Math.min(contextTokens / contextWindow, 1),
    }
  }
  return null
}

/**
 * The live context of the run, or null while it is unknown: an active run with both figures finite and positive.
 *
 * The service reports the context of the latest LLM call of the case itself (never its sub-cases) while it works. A
 * missing figure is never turned into an empty gauge: the caller falls back to the latest finished turn.
 */
export function liveContextUsage(run: RunCostDto | null | undefined): ContextUsage | null {
  if (!run?.active) return null
  const { liveContextTokens, liveContextWindow } = run
  if (liveContextTokens === undefined || !Number.isFinite(liveContextTokens) || liveContextTokens <= 0) return null
  if (liveContextWindow === undefined || !Number.isFinite(liveContextWindow) || liveContextWindow <= 0) return null
  return {
    usedTokens: liveContextTokens,
    windowTokens: liveContextWindow,
    ratio: Math.min(liveContextTokens / liveContextWindow, 1),
  }
}

/** The pair's elapsed time, or undefined when it cannot be read as this turn's latency. */
function turnDuration(startedAt: number | undefined, finishedAt: string): number | undefined {
  if (startedAt === undefined || Number.isNaN(startedAt)) return undefined
  const end = Date.parse(finishedAt)
  if (Number.isNaN(end)) return undefined
  const elapsed = end - startedAt
  return elapsed >= 0 && elapsed <= MAX_TURN_DURATION_MS ? elapsed : undefined
}

/**
 * A duration in the shortest form that still carries the information: `820ms`, `3.4s`, `1m 40s`,
 * `1h 5m`.
 *
 * Seconds get one decimal below a minute because that is the range a reader compares answers in,
 * and lose it above, where a tenth of a second is noise next to the minutes.
 *
 * Everything above a second is derived from a whole number of seconds rounded once, up front.
 * Splitting the raw milliseconds instead lets the remainder round to 60 on its own and print
 * `1m 60s`, and leaves a gap where 59.95s reads `60.0s` while 60s reads `1m`.
 */
export function formatTurnDuration(durationMs: number): string {
  if (durationMs < 1000) return `${Math.round(durationMs)}ms`
  // Both tiers are chosen from the figure as it will be printed. Testing the raw value lets the
  // seconds form print `60.0s` just below the minute it rounds to, and splitting the raw
  // milliseconds lets the remainder round to 60 on its own and print `1m 60s`.
  const displayedSeconds = Number((durationMs / 1000).toFixed(1))
  if (displayedSeconds < 60) return `${displayedSeconds.toFixed(1)}s`
  const totalSeconds = Math.round(durationMs / 1000)
  const hours = Math.floor(totalSeconds / 3600)
  const minutes = Math.floor((totalSeconds % 3600) / 60)
  const seconds = totalSeconds % 60
  // Minutes stop being readable past an hour, which the turn ceiling still allows.
  if (hours > 0) return minutes === 0 ? `${hours}h` : `${hours}h ${minutes}m`
  return seconds === 0 ? `${minutes}m` : `${minutes}m ${seconds}s`
}
