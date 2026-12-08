/**
 * Primitive JSON-defensive helpers shared across all mapper modules.
 * These are pure, zero-dependency utilities — no Angular, no models.
 */

export type JsonObject = Record<string, unknown>

export function asObject(value: unknown): JsonObject | undefined {
  return typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as JsonObject) : undefined
}

export function asArray(value: unknown): unknown[] {
  return Array.isArray(value) ? value : []
}

export function getString(obj: JsonObject | undefined, key: string): string | undefined {
  const value = obj?.[key]
  return typeof value === 'string' && value.length > 0 ? value : undefined
}

export function getNumber(obj: JsonObject | undefined, key: string): number | undefined {
  const value = obj?.[key]
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined
}

export function getBoolean(obj: JsonObject | undefined, key: string): boolean | undefined {
  const value = obj?.[key]
  return typeof value === 'boolean' ? value : undefined
}

/** Coerce an instant (ISO string or epoch ms) to epoch ms, else `null`. */
export function toEpochMs(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value === 'string') {
    const parsed = Date.parse(value)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

/** Shown in place of an absent or unreadable instant. */
export const CLOCK_PLACEHOLDER = '--:--:--'

const UTC_ZONES = new Set(['UTC', 'Etc/UTC'])

const CLOCK_OPTIONS: Intl.DateTimeFormatOptions = {
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hourCycle: 'h23',
  timeZoneName: 'shortOffset',
}

/** Formatters of explicit IANA zones, built once; `null` when the runtime does not know the zone. */
const zoneFormatters = new Map<string, Intl.DateTimeFormat | null>()

function zoneFormatter(timeZone: string): Intl.DateTimeFormat | null {
  if (!zoneFormatters.has(timeZone)) {
    try {
      zoneFormatters.set(timeZone, new Intl.DateTimeFormat('en-GB', { ...CLOCK_OPTIONS, timeZone }))
    } catch {
      zoneFormatters.set(timeZone, null)
    }
  }
  return zoneFormatters.get(timeZone) ?? null
}

function pad2(value: number): string {
  return String(value).padStart(2, '0')
}

/**
 * HH:mm:ss clock of an ISO instant, in the time zone of the browser, or in [timeZone] (an IANA name) when given.
 *
 * The services stamp and store every instant in UTC; only what is displayed is converted, so that an event reads at the
 * hour of the person looking at it (never at a fixed offset: the zone follows the date, summer time included). Name the
 * zone next to the clock with {@link clockZoneLabel}. An unknown [timeZone] falls back on the browser's zone.
 * Returns {@link CLOCK_PLACEHOLDER} for an absent or invalid instant.
 */
export function formatClock(value?: string, timeZone?: string): string {
  if (!value) return CLOCK_PLACEHOLDER
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return CLOCK_PLACEHOLDER
  const formatter = timeZone ? zoneFormatter(timeZone) : null
  if (!formatter) return `${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}`
  const parts = formatter.formatToParts(date)
  const part = (type: string): string => parts.find((candidate) => candidate.type === type)?.value ?? '00'
  return `${part('hour')}:${part('minute')}:${part('second')}`
}

/**
 * Name of the zone a clock is read in at [at]: `UTC`, or its offset (`GMT+1` in winter, `GMT+2` in summer in Paris).
 * The browser's zone unless [timeZone] (an IANA name) is given. Empty for an invalid date.
 */
export function clockZoneLabel(at: Date = new Date(), timeZone?: string): string {
  if (Number.isNaN(at.getTime())) return ''
  const formatter = (timeZone ? zoneFormatter(timeZone) : null) ?? new Intl.DateTimeFormat('en-GB', CLOCK_OPTIONS)
  const offset = formatter.formatToParts(at).find((candidate) => candidate.type === 'timeZoneName')?.value ?? ''
  return UTC_ZONES.has(formatter.resolvedOptions().timeZone) ? 'UTC' : offset
}

/** IANA name of the time zone of the browser (`Europe/Paris`). */
export function browserTimeZone(): string {
  return new Intl.DateTimeFormat().resolvedOptions().timeZone
}

/** Extract a list from a bare array, a `{ [key]: [...] }` block or `items`/`data` wrappers. */
export function asList(payload: unknown, key: string): unknown[] {
  if (Array.isArray(payload)) return payload
  const obj = asObject(payload)
  if (!obj) return []
  const direct = obj[key]
  if (Array.isArray(direct)) return direct
  if (Array.isArray(obj['items'])) return obj['items'] as unknown[]
  if (Array.isArray(obj['data'])) return obj['data'] as unknown[]
  return []
}
