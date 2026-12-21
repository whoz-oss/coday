/**
 * Timestamped, tagged console line. The console is copied into the daily `server-<day>.log` by
 * ./runtime/console-tee.ts, so this writes to the console only.
 */
export function debugLog(context: string, ...args: any[]) {
  console.log(`${new Date().toISOString()} ${context}`, ...args)
}
