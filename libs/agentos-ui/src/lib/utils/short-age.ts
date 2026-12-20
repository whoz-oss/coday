const MINUTE_MS = 60_000
const HOUR_MS = 60 * MINUTE_MS
const DAY_MS = 24 * HOUR_MS

/**
 * The age of something, in at most four characters, for a narrow column: "now", "4m", "3h", "2d". A negative age (clock
 * skew between the server and the browser) reads as "now".
 */
export function shortAge(elapsedMs: number): string {
  if (elapsedMs < MINUTE_MS) return 'now'
  if (elapsedMs < HOUR_MS) return `${Math.floor(elapsedMs / MINUTE_MS)}m`
  if (elapsedMs < DAY_MS) return `${Math.floor(elapsedMs / HOUR_MS)}h`
  return `${Math.floor(elapsedMs / DAY_MS)}d`
}
