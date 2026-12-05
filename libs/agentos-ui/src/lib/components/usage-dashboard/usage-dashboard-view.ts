import type { UsageAnalytics, UsageLeaderboard, UsageTimelinePoint } from '@whoz-oss/agentos-api-client'

/** What the leaderboards and the timeline are measured in. It also decides how the server ranks the leaderboards. */
export type UsageMetric = 'tokens' | 'cost'

/** The leaderboards a row can be drilled into. */
export type UsageDimension = 'user' | 'agent' | 'model' | 'namespace'

/** The longest period the server accepts, in days. */
export const MAX_RANGE_DAYS = 366

/** Leaderboard key the server gives to the usage recorded without a user: it cannot be filtered on. */
export const NO_USER_KEY = 'none'

/** Whether a leaderboard row can narrow the dashboard: `none` is a sentinel of the user dimension only. */
export function isFilterable(dimension: UsageDimension, key: string): boolean {
  return !(dimension === 'user' && key === NO_USER_KEY)
}

const DAY_MS = 86_400_000
const TICK_EVERY_DAYS = 7
const MEDALS = ['\u{1F947}', '\u{1F948}', '\u{1F949}'] as const

export interface UsageTrend {
  direction: 'up' | 'down' | 'flat' | 'new'
  /** Rounded change in percent, absolute; null when there is nothing to compare with (`new`). */
  percent: number | null
}

/** How [current] moved from [previous]: a rounded percent, `new` when there was nothing before, `flat` when nothing moved. */
export function trend(current: number, previous: number): UsageTrend {
  if (previous === 0) return current > 0 ? { direction: 'new', percent: null } : { direction: 'flat', percent: 0 }
  const percent = Math.round(((current - previous) / previous) * 100)
  if (percent === 0) return { direction: 'flat', percent: 0 }
  return { direction: percent > 0 ? 'up' : 'down', percent: Math.abs(percent) }
}

/** The trend as a short text, for the card and for its accessible name. */
export function trendLabel(value: UsageTrend): string {
  switch (value.direction) {
    case 'new':
      return 'New'
    case 'flat':
      return 'No change'
    case 'up':
      return `\u25B2 ${value.percent}%`
    case 'down':
      return `\u25BC ${value.percent}%`
  }
}

export interface TimelineBar {
  /** ISO date, UTC. */
  day: string
  value: number
  /** Height from 0 to 1 against the highest day; 0 for a day without usage. */
  ratio: number
  /** The date printed under the bar: every seventh day, empty otherwise. */
  label: string
  /** Unpriced usage of the day, so that a cost is never read as exact. */
  unknownCostCount: number
}

function metricValue(aggregate: UsageTimelinePoint['aggregate'], metric: UsageMetric): number {
  return metric === 'cost' ? aggregate.cost : aggregate.totalTokens
}

/** One bar per day of the timeline, scaled on the highest one. */
export function timelineBars(points: readonly UsageTimelinePoint[], metric: UsageMetric): TimelineBar[] {
  const values = points.map((point) => metricValue(point.aggregate, metric))
  const max = Math.max(0, ...values)
  return points.map((point, index) => ({
    day: point.day,
    value: values[index],
    ratio: max > 0 ? values[index] / max : 0,
    label: index % TICK_EVERY_DAYS === 0 ? point.day.slice(5) : '',
    unknownCostCount: point.aggregate.unknownCostCount,
  }))
}

export interface LeaderboardRow {
  /** Position from 1. */
  rank: number
  key: string
  label: string
  value: number
  /** Width from 0 to 1 against the first row. */
  share: number
  medal: string | null
  unknownCostCount: number
}

/** The rows of [board], in the order the server ranked them, the first three with a medal. */
export function leaderboardRows(board: UsageLeaderboard | undefined, metric: UsageMetric): LeaderboardRow[] {
  if (!board) return []
  const first = board.entries.length > 0 ? metricValue(board.entries[0].aggregate, metric) : 0
  return board.entries.map((entry, index) => {
    const value = metricValue(entry.aggregate, metric)
    return {
      rank: index + 1,
      key: entry.key,
      label: entry.label,
      value,
      share: first > 0 ? value / first : 0,
      medal: MEDALS[index] ?? null,
      unknownCostCount: entry.aggregate.unknownCostCount,
    }
  })
}

export interface FilterOption {
  key: string
  label: string
}

/**
 * The choices of a filter: the keys of [board], plus the one currently [selected] when the report no longer lists it
 * (the report was narrowed by that very filter, or is being reloaded).
 */
export function filterOptions(
  board: UsageLeaderboard | undefined,
  selected: string,
  dimension: UsageDimension
): FilterOption[] {
  const options = (board?.entries ?? [])
    .filter((entry) => isFilterable(dimension, entry.key))
    .map(({ key, label }) => ({ key, label }))
  return selected && !options.some((option) => option.key === selected)
    ? [...options, { key: selected, label: selected }]
    : options
}

function isoDate(date: Date): string {
  return date.toISOString().slice(0, 10)
}

/** The last [days] days up to and including [today], as inclusive UTC dates. */
export function presetRange(days: 7 | 30 | 90, today: Date): { from: string; to: string } {
  return { from: isoDate(new Date(today.getTime() - (days - 1) * DAY_MS)), to: isoDate(today) }
}

/**
 * The inclusive UTC instants of a date range, or null when it is not a valid one: a date that is missing or not a
 * date, `from` after `to`, or more than [MAX_RANGE_DAYS] days.
 */
export function dateRangeToInstants(from: string, to: string): { from: string; to: string } | null {
  const start = new Date(`${from}T00:00:00.000Z`)
  const end = new Date(`${to}T23:59:59.999Z`)
  if (!Number.isFinite(start.getTime()) || !Number.isFinite(end.getTime()) || start > end) return null
  const days = Math.ceil((end.getTime() - start.getTime()) / DAY_MS)
  return days > MAX_RANGE_DAYS ? null : { from: start.toISOString(), to: end.toISOString() }
}

/** True when the report holds no usage at all. */
export function isEmptyReport(report: UsageAnalytics | null): boolean {
  return !report || report.totals.recordCount === 0
}
