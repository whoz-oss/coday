/**
 * Display of the instants the service stores and serves in UTC (ISO-8601): in the time zone of the browser, always
 * named, never at a fixed offset (the zone follows the date, summer time included). Only what is shown is converted:
 * the values that are compared, sorted or sent back stay the UTC strings of the service.
 */

/** Shown in place of an absent or unreadable instant. */
export const NO_TIME = '—'

const UTC_ZONES = new Set(['UTC', 'Etc/UTC'])

const OPTIONS: Intl.DateTimeFormatOptions = {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hourCycle: 'h23',
  timeZoneName: 'shortOffset',
}

const formatters = new Map<string, Intl.DateTimeFormat>()

/** The formatter of [timeZone] (an IANA name), built once; the browser's own zone when absent or unknown. */
function formatterFor(timeZone?: string): Intl.DateTimeFormat {
  const key = timeZone ?? ''
  let formatter = formatters.get(key)
  if (!formatter) {
    try {
      formatter = new Intl.DateTimeFormat('en-GB', timeZone ? { ...OPTIONS, timeZone } : OPTIONS)
    } catch {
      formatter = new Intl.DateTimeFormat('en-GB', OPTIONS)
    }
    formatters.set(key, formatter)
  }
  return formatter
}

interface InstantParts {
  day: string
  month: string
  year: string
  hour: string
  minute: string
  second: string
  /** `UTC`, or the offset at that date (`GMT+1`, `GMT+2`). */
  zone: string
}

function partsOf(iso: string | undefined, timeZone?: string): InstantParts | null {
  if (!iso) return null
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return null
  const formatter = formatterFor(timeZone)
  const parts = formatter.formatToParts(date)
  const get = (type: string): string => parts.find((part) => part.type === type)?.value ?? ''
  return {
    day: get('day'),
    month: get('month'),
    year: get('year'),
    hour: get('hour'),
    minute: get('minute'),
    second: get('second'),
    zone: UTC_ZONES.has(formatter.resolvedOptions().timeZone) ? 'UTC' : get('timeZoneName'),
  }
}

/**
 * An instant as the cockpit reads it: `15/01/2024, 14:03:05 GMT+1`, in the time zone of the browser or in [timeZone]
 * (an IANA name) when given. {@link NO_TIME} for an absent or invalid instant.
 */
export function formatInstant(iso: string | undefined, timeZone?: string): string {
  const p = partsOf(iso, timeZone)
  return p ? `${p.day}/${p.month}/${p.year}, ${p.hour}:${p.minute}:${p.second} ${p.zone}` : NO_TIME
}

/** The short form, for a slot of a sweep: `15/01 14:03 GMT+1`. {@link NO_TIME} for an absent or invalid instant. */
export function formatInstantShort(iso: string | undefined, timeZone?: string): string {
  const p = partsOf(iso, timeZone)
  return p ? `${p.day}/${p.month} ${p.hour}:${p.minute} ${p.zone}` : NO_TIME
}
