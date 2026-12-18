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

const INVALID_CLOCK = '--:--:--'

const UTC_ZONES = new Set(['UTC', 'Etc/UTC'])

/** IANA name of the browser's time zone (`Europe/Paris`), the one {@link formatClock} reads instants in by default. */
export function browserTimeZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone
}

/**
 * Short label of the offset of a time zone at a given instant: `UTC`, or `GMT+1` / `GMT+2` (it follows DST, hence the
 * instant). Defaults to the browser zone, now; `timeZone` (IANA name) and `at` exist for tests. Falls back to the
 * zone name when the runtime gives no offset part.
 */
export function clockZoneLabel(timeZone: string = browserTimeZone(), at: Date = new Date()): string {
  if (UTC_ZONES.has(timeZone)) return 'UTC'
  const parts = new Intl.DateTimeFormat('en-GB', { timeZone, timeZoneName: 'shortOffset' }).formatToParts(at)
  return parts.find((part) => part.type === 'timeZoneName')?.value ?? timeZone
}

/**
 * HH:mm:ss wall-clock label of an ISO instant (any offset, `Z` included), in the browser's timezone so it
 * follows DST. Backend instants stay untouched: only the display is zoned.
 *
 * `timeZone` (IANA name) overrides the browser zone; production callers omit it, tests pass it to stay
 * independent of the runner's zone. Returns `--:--:--` for an absent or unparsable value.
 */
export function formatClock(value?: string, timeZone?: string): string {
  if (!value) return INVALID_CLOCK
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return INVALID_CLOCK
  // `h23` keeps midnight as `00`, never `24`. The formatter is built per call on purpose: it captures the
  // zone at construction, and caching it would pin a stale zone if the machine's timezone changes.
  return new Intl.DateTimeFormat('en-GB', {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
    ...(timeZone ? { timeZone } : {}),
  }).format(date)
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
