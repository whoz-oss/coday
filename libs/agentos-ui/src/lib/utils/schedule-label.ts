import { DAY_OF_WEEK_FULL_LABELS, Recurrence, SchedulerUnit } from '@whoz-oss/agentos-api-client'

/**
 * Human-readable schedule of a recurrence. The time is UTC, as stored.
 *
 * - WEEK / MONTH: "Every week (Monday, Wednesday) at 09:00 UTC", "Every month at 09:00 UTC".
 * - MINUTE / HOUR: "Every minute", "Every 15 minutes", "Every hour", "Every 2 hours". The time is only the
 *   anchor of the first run, so it is not part of the label.
 * - DAY: "Every day at 09:00 UTC", "Every 3 days at 09:00 UTC".
 *
 * A recurrence stored before the interval existed has none: it reads as 1.
 */
export function scheduleLabel(recurrence: Recurrence): string {
  const interval = recurrence.interval && recurrence.interval > 0 ? recurrence.interval : 1
  const every = (singular: string): string => (interval === 1 ? `Every ${singular}` : `Every ${interval} ${singular}s`)

  switch (recurrence.unit) {
    case SchedulerUnit.MINUTE:
      return every('minute')
    case SchedulerUnit.HOUR:
      return every('hour')
    case SchedulerUnit.DAY:
      return `${every('day')} at ${recurrence.timeUtc} UTC`
    case SchedulerUnit.WEEK: {
      const days = recurrence.days?.length
        ? ` (${recurrence.days.map((day) => DAY_OF_WEEK_FULL_LABELS[day] ?? day).join(', ')})`
        : ''
      return `Every week${days} at ${recurrence.timeUtc} UTC`
    }
    default:
      return `Every month at ${recurrence.timeUtc} UTC`
  }
}

function browserTimeZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone
}

function pad(value: number): string {
  return String(value).padStart(2, '0')
}

/**
 * The next run, in the time zone of the browser with its UTC equivalent: "2 Dec 2026, 15:30 (14:30 UTC)".
 * Null when there is none or when it cannot be read. [timeZone] is only for tests.
 */
export function nextRunLabel(iso: string | null | undefined, timeZone: string = browserTimeZone()): string | null {
  if (!iso) return null
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return null

  const parts = new Intl.DateTimeFormat('en-GB', {
    day: 'numeric',
    month: 'short',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
    timeZone,
  }).formatToParts(date)
  const part = (type: Intl.DateTimeFormatPartTypes): string => parts.find((p) => p.type === type)?.value ?? ''

  const local = `${part('day')} ${part('month')} ${part('year')}, ${part('hour')}:${part('minute')}`
  return `${local} (${pad(date.getUTCHours())}:${pad(date.getUTCMinutes())} UTC)`
}

/**
 * What a UTC time of day is in the time zone of the browser on the given date (so that the daylight saving time
 * of that date applies): "15:30 in your time zone (Europe/Paris)". Null when the time or the date is invalid.
 * [timeZone] is only for tests.
 */
export function localTimeHint(timeUtc: string, date: string, timeZone: string = browserTimeZone()): string | null {
  if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(timeUtc ?? '')) return null
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date ?? '')) return null
  const instant = new Date(`${date}T${timeUtc}:00Z`)
  if (Number.isNaN(instant.getTime())) return null

  const parts = new Intl.DateTimeFormat('en-GB', {
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
    timeZone,
  }).formatToParts(instant)
  const part = (type: Intl.DateTimeFormatPartTypes): string => parts.find((p) => p.type === type)?.value ?? ''

  return `${part('hour')}:${part('minute')} in your time zone (${timeZone})`
}
