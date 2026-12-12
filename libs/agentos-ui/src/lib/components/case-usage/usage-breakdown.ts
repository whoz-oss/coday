import { RunCostDto, UsageAggregate } from '@whoz-oss/agentos-api-client'

/** The categories a usage figure is split in. `other` is what a cost carries without being attributed to a category. */
export type UsageCategory = 'input' | 'output' | 'cache' | 'other'

/** One part of a stacked bar. */
export interface UsageSegment {
  key: UsageCategory
  label: string
  value: number
  /** Part of the whole, from 0 to 1. */
  share: number
  /** Whether the segment is wide enough to carry its own label and value. */
  inline: boolean
}

export interface UsagePart {
  key: UsageCategory
  label: string
  value: number
}

/** Below this share a segment is too thin for text: its label and value stay in the legend and the tooltip. */
const MIN_INLINE_SHARE = 0.2
/** An unattributed remainder under this is floating-point noise, not a cost. */
const NOISE = 1e-9

/**
 * The stacked bar of [parts]. Parts that are zero, negative or not a number are left out: a bar never draws an empty
 * segment. Nothing to draw gives an empty list.
 */
export function stackedSegments(parts: UsagePart[], minInlineShare = MIN_INLINE_SHARE): UsageSegment[] {
  const kept = parts.filter((part) => Number.isFinite(part.value) && part.value > 0)
  const sum = kept.reduce((total, part) => total + part.value, 0)
  if (sum <= 0) return []
  return kept.map((part) => {
    const share = part.value / sum
    return { key: part.key, label: part.label, value: part.value, share, inline: share >= minInlineShare }
  })
}

/**
 * The parts of the run cost: what the service attributed to input, output and cache, and the remainder as `Other`.
 * The remainder is the cost of records written before the split existed, or reported by a provider for a model without
 * pricing: it is shown for what it is, never moved into a category.
 */
export function costParts(run: RunCostDto): UsagePart[] {
  const { input, output, cache } = run.costBreakdown ?? { input: 0, output: 0, cache: 0 }
  const remainder = run.cost - (input + output + cache)
  return [
    { key: 'input', label: 'Input', value: input },
    { key: 'output', label: 'Output', value: output },
    { key: 'cache', label: 'Cache', value: cache },
    { key: 'other', label: 'Other', value: remainder > NOISE ? remainder : 0 },
  ]
}

/** The parts of the conversation tokens; the cache is what was read from it and what was written to it. */
export function tokenParts(
  total: Pick<UsageAggregate, 'inputTokens' | 'outputTokens' | 'cacheReadTokens' | 'cacheWriteTokens'>
): UsagePart[] {
  return [
    { key: 'input', label: 'Input', value: total.inputTokens },
    { key: 'output', label: 'Output', value: total.outputTokens },
    { key: 'cache', label: 'Cache', value: total.cacheReadTokens + total.cacheWriteTokens },
  ]
}

/**
 * How far [cost] is from [threshold], from 0 to 1. Null without a threshold: there is nothing to be near. A threshold of
 * zero or less is reached already.
 */
export function thresholdRatio(cost: number, threshold: number | null | undefined): number | null {
  if (threshold === null || threshold === undefined) return null
  if (threshold <= 0) return 1
  return Math.min(1, Math.max(0, cost / threshold))
}
