import { formatDate } from '@angular/common'
import { Pipe, PipeTransform, inject } from '@angular/core'
import { ClockService } from '../../core/clock.service'

/**
 * 1.0723 → "$1.0723" (screenshot format, independent of the locale).
 *
 * When the value is a lower bound (`unknownCostCount > 0`) the output is
 * prefixed with `≥` so an incomplete cost is never displayed as exact.
 */
export function formatUsd(
  value: number | null | undefined,
  digits = 4,
  unknownCostCount: number | null | undefined = 0
): string {
  if (value == null) return '—'
  const formatted = `$${value.toFixed(digits)}`
  if (unknownCostCount == null) return `? ${formatted}`
  return unknownCostCount > 0 ? `≥ ${formatted}` : formatted
}

const MINUTE_SEC = 60
const HOUR_SEC = 3600
const DAY_SEC = 86400
const WEEK_SEC = 7 * DAY_SEC

/** Smallest tick step, in seconds; also the answer when there is no usable span. */
const MIN_TICK_STEP_SEC = 30

/** Round tick steps, in seconds. Beyond the last one: multiples of 7 days. */
const TICK_STEPS_SEC = [
  MIN_TICK_STEP_SEC,
  60,
  120,
  300,
  600,
  900,
  1800,
  3600,
  7200,
  10800,
  21600,
  43200,
  86400,
  172800,
  WEEK_SEC,
]

/**
 * Smallest round step such that `ceil(spanSec / step) <= maxTicks`, so an axis drawn in whole steps never has more
 * than `maxTicks` ticks. Steps are 30s, 1m, 2m, 5m, 10m, 15m, 30m, 1h, 2h, 3h, 6h, 12h, 1d, 2d, 7d, then multiples of 7d.
 */
export function niceTickStep(spanSec: number, maxTicks: number): number {
  if (!Number.isFinite(spanSec) || spanSec <= 0) return MIN_TICK_STEP_SEC
  const max = Math.max(1, Math.floor(maxTicks))
  const step = TICK_STEPS_SEC.find((candidate) => Math.ceil(spanSec / candidate) <= max)
  return step ?? WEEK_SEC * Math.ceil(spanSec / (max * WEEK_SEC))
}

/** Compact axis label, two adjacent units at most: 0 → "0", 900 → "15m", 5400 → "1h 30m", 129600 → "1d 12h". */
export function formatAxisTick(sec: number): string {
  const total = Math.round(sec)
  if (!(total > 0)) return '0'
  const units: [number, string][] = [
    [Math.floor(total / DAY_SEC), 'd'],
    [Math.floor((total % DAY_SEC) / HOUR_SEC), 'h'],
    [Math.floor((total % HOUR_SEC) / MINUTE_SEC), 'm'],
    [total % MINUTE_SEC, 's'],
  ]
  const first = units.findIndex(([value]) => value > 0)
  return units
    .slice(first, first + 2)
    .filter(([value]) => value > 0)
    .map(([value, unit]) => `${value}${unit}`)
    .join(' ')
}

/** 732 → "12m 12s"; from one hour the seconds are dropped: 10733 → "2h 58m", 100800 → "1d 4h". */
export function formatDuration(sec: number | null | undefined): string {
  if (sec == null) return '—'
  if (sec < 60) return `${sec.toFixed(2)}s`
  if (sec >= DAY_SEC) {
    const d = Math.floor(sec / DAY_SEC)
    const h = Math.floor((sec % DAY_SEC) / HOUR_SEC)
    return h > 0 ? `${d}d ${h}h` : `${d}d`
  }
  if (sec >= HOUR_SEC) {
    const h = Math.floor(sec / HOUR_SEC)
    const m = Math.floor((sec % HOUR_SEC) / MINUTE_SEC)
    return m > 0 ? `${h}h ${m}m` : `${h}h`
  }
  const m = Math.floor(sec / 60)
  const s = Math.round(sec % 60)
  return `${m}m ${s.toString().padStart(2, '0')}s`
}

/**
 * 606500 → "606.5k"
 *
 * A positive `unknownTokenCount` renders a lower bound (`≥`), and a null one (no run has known tokens) renders an
 * uncertainty marker (`?`).
 */
export function formatTokens(n: number | null | undefined, unknownTokenCount: number | null | undefined = 0): string {
  if (n == null) return '—'
  const formatted = formatTokenCount(n)
  if (unknownTokenCount == null) return `? ${formatted}`
  return unknownTokenCount > 0 ? `≥ ${formatted}` : formatted
}

function formatTokenCount(n: number): string {
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`
  if (n >= 1_000) return `${(n / 1_000).toFixed(1)}k`
  return `${n}`
}

const MINUTE_MS = 60_000
const HOUR_MS = 60 * MINUTE_MS
const DAY_MS = 24 * HOUR_MS

/**
 * Age of an ISO-8601 date relative to `nowMs`: `just now` (< 1 min), `N min`, `N h`, `N d` (< 30 d), then `MMM d`.
 *
 * Pure (the clock is a parameter). An unparseable date, or a date more than one minute in the future, gives `''`; a
 * smaller clock skew reads as `just now`.
 */
export function formatRelativeAge(iso: string, nowMs: number): string {
  const time = Date.parse(iso)
  if (Number.isNaN(time)) return ''
  const diff = nowMs - time
  if (diff < -MINUTE_MS) return ''
  if (diff < MINUTE_MS) return 'just now'
  if (diff < HOUR_MS) return `${Math.floor(diff / MINUTE_MS)} min`
  if (diff < DAY_MS) return `${Math.floor(diff / HOUR_MS)} h`
  if (diff < 30 * DAY_MS) return `${Math.floor(diff / DAY_MS)} d`
  return formatDate(time, 'MMM d', 'en-US')
}

/** See {@link formatUsd}. */
@Pipe({ name: 'usd' })
export class UsdPipe implements PipeTransform {
  transform(value: number | null | undefined, digits = 4, unknownCostCount: number | null | undefined = 0): string {
    return formatUsd(value, digits, unknownCostCount)
  }
}

/** See {@link formatDuration}. */
@Pipe({ name: 'duration' })
export class DurationPipe implements PipeTransform {
  transform(sec: number | null | undefined): string {
    return formatDuration(sec)
  }
}

/** See {@link formatTokens}. Mirrors {@link UsdPipe} for completeness. */
@Pipe({ name: 'tokens' })
export class TokensPipe implements PipeTransform {
  transform(n: number | null | undefined, unknownTokenCount: number | null | undefined = 0): string {
    return formatTokens(n, unknownTokenCount)
  }
}

/**
 * "3 min", "2 h", "Jan 5" (see {@link formatRelativeAge}).
 *
 * Reads the 60 s ClockService signal, so the host re-renders every minute without any HTTP call.
 */
@Pipe({ name: 'relativeTime', pure: false })
export class RelativeTimePipe implements PipeTransform {
  private readonly clock = inject(ClockService)
  transform(iso: string | null | undefined): string {
    return iso ? formatRelativeAge(iso, this.clock.now()) : ''
  }
}
