import { format } from 'util'
import { openDailyLog } from './log-file'

/**
 * Duplicate everything written through console.log/warn/error into the daily log of [name] in [dir]
 * (`<dir>/<name>-YYYY-MM-DD.log`, see ./log-file.ts), keeping the normal console output. Used by the server so its
 * debug stream also lands in `<configDir>/logs/server-<day>.log`.
 */
export function teeConsoleToFile(dir: string, name: string): () => void {
  const file = openDailyLog(dir, name)
  const originals = { log: console.log, warn: console.warn, error: console.error }
  for (const method of ['log', 'warn', 'error'] as const) {
    const original = originals[method].bind(console)
    console[method] = (...args: unknown[]) => {
      original(...args)
      file.writeLine(format(...args))
    }
  }
  return () => {
    console.log = originals.log
    console.warn = originals.warn
    console.error = originals.error
    file.close()
  }
}
