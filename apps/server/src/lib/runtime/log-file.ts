/**
 * Daily log files of the managed processes: `<configDir>/logs/<name>-YYYY-MM-DD.log`, one per process and per local
 * day, kept about a month.
 *
 * The file changes at the first line written after midnight, and the files older than [LOG_RETENTION_DAYS] are
 * deleted when a day's file is opened (at startup and at each change of day): a long-running process rotates and
 * purges by itself, nothing has to be scheduled. Writes are synchronous and never throw: logging must not break the
 * process it describes.
 *
 * NO SIDE EFFECTS AT IMPORT TIME.
 */

import * as fs from 'fs'
import * as path from 'path'

/** Days kept before today's file: about a month. */
export const LOG_RETENTION_DAYS = 30

export interface DailyLogFile {
  /** Append [line] and a newline to the file of the current day. */
  writeLine(line: string): void
  close(): void
}

/** `YYYY-MM-DD` of the local day of [date]. */
export function dayStamp(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
}

export function dailyLogPath(dir: string, name: string, day: string): string {
  return path.join(dir, `${name}-${day}.log`)
}

/**
 * Delete the `<name>-YYYY-MM-DD.log` files of [dir] dated more than [retentionDays] days before [today]. Other files
 * (another process, a `<name>.log` of an earlier version) are left alone.
 */
export function purgeOldLogs(dir: string, name: string, today: Date, retentionDays = LOG_RETENTION_DAYS): void {
  const cutoff = dayStamp(new Date(today.getFullYear(), today.getMonth(), today.getDate() - retentionDays))
  const pattern = new RegExp(`^${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}-(\\d{4}-\\d{2}-\\d{2})\\.log$`)
  let entries: string[]
  try {
    entries = fs.readdirSync(dir)
  } catch {
    return
  }
  for (const entry of entries) {
    const day = pattern.exec(entry)?.[1]
    // YYYY-MM-DD sorts as text in date order.
    if (day && day < cutoff) {
      try {
        fs.unlinkSync(path.join(dir, entry))
      } catch {
        /* already gone, or not ours to delete */
      }
    }
  }
}

/** Open the daily log of [name] in [dir]. [now] is injectable for tests. */
export function openDailyLog(dir: string, name: string, now: () => Date = () => new Date()): DailyLogFile {
  let day = ''
  let fd: number | null = null
  let closed = false

  const closeFd = () => {
    if (fd === null) return
    try {
      fs.closeSync(fd)
    } catch {
      /* already closed */
    }
    fd = null
  }

  // Open the file of the day of [date] if it is not the open one, and purge the files out of retention.
  const roll = (date: Date) => {
    const stamp = dayStamp(date)
    if (stamp === day && fd !== null) return
    closeFd()
    fs.mkdirSync(dir, { recursive: true })
    fd = fs.openSync(dailyLogPath(dir, name, stamp), 'a')
    day = stamp
    purgeOldLogs(dir, name, date)
  }

  try {
    roll(now())
  } catch {
    /* retried at the first write */
  }

  return {
    writeLine(line) {
      if (closed) return
      try {
        roll(now())
        if (fd !== null) fs.writeSync(fd, line + '\n')
      } catch {
        /* never let logging break the process */
      }
    },
    close() {
      closed = true
      closeFd()
    },
  }
}
