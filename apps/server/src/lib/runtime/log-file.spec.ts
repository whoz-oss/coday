import * as fs from 'fs'
import * as os from 'os'
import * as path from 'path'
import { dailyLogPath, dayStamp, LOG_RETENTION_DAYS, openDailyLog, purgeOldLogs } from './log-file'

let dir: string
beforeEach(() => {
  dir = fs.mkdtempSync(path.join(os.tmpdir(), 'logs-'))
})
afterEach(() => fs.rmSync(dir, { recursive: true, force: true }))

const read = (day: string, name = 'agentos') => fs.readFileSync(dailyLogPath(dir, name, day), 'utf8')

describe('dayStamp', () => {
  it('is the local day, zero-padded', () => {
    expect(dayStamp(new Date(2026, 0, 5, 23, 59))).toBe('2026-01-05')
  })
})

describe('openDailyLog', () => {
  it('appends the lines to the file of the day', () => {
    const log = openDailyLog(dir, 'agentos', () => new Date(2026, 11, 18, 10))
    log.writeLine('one')
    log.writeLine('two')
    log.close()
    expect(read('2026-12-18')).toBe('one\ntwo\n')
  })

  it('keeps appending to the file of the day across restarts', () => {
    const at = () => new Date(2026, 11, 18, 10)
    const first = openDailyLog(dir, 'agentos', at)
    first.writeLine('before restart')
    first.close()
    const second = openDailyLog(dir, 'agentos', at)
    second.writeLine('after restart')
    second.close()
    expect(read('2026-12-18')).toBe('before restart\nafter restart\n')
  })

  it('moves to the next file after midnight, without restart', () => {
    let now = new Date(2026, 11, 18, 23, 59)
    const log = openDailyLog(dir, 'agentos', () => now)
    log.writeLine('late')
    now = new Date(2026, 11, 19, 0, 1)
    log.writeLine('early')
    log.close()
    expect(read('2026-12-18')).toBe('late\n')
    expect(read('2026-12-19')).toBe('early\n')
  })

  it('writes nothing once closed', () => {
    const log = openDailyLog(dir, 'agentos', () => new Date(2026, 11, 18))
    log.close()
    log.writeLine('ignored')
    expect(read('2026-12-18')).toBe('')
  })
})

describe('purgeOldLogs', () => {
  const touch = (file: string) => fs.writeFileSync(path.join(dir, file), 'x')

  it('keeps about a month of the process files and leaves everything else alone', () => {
    touch('agentos-2026-11-17.log') // 31 days before: out
    touch('agentos-2026-11-18.log') // 30 days before: kept
    touch('agentos-2026-12-18.log')
    touch('factory-2026-01-01.log') // another process
    touch('agentos.log') // an earlier version's file

    purgeOldLogs(dir, 'agentos', new Date(2026, 11, 18, 12))

    expect(LOG_RETENTION_DAYS).toBe(30)
    expect(fs.readdirSync(dir).sort()).toEqual([
      'agentos-2026-11-18.log',
      'agentos-2026-12-18.log',
      'agentos.log',
      'factory-2026-01-01.log',
    ])
  })

  it('runs when a day file is opened', () => {
    touch('agentos-2025-01-01.log')
    openDailyLog(dir, 'agentos', () => new Date(2026, 11, 18)).close()
    expect(fs.existsSync(path.join(dir, 'agentos-2025-01-01.log'))).toBe(false)
  })
})
