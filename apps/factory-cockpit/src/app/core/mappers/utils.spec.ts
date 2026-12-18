import { browserTimeZone, clockZoneLabel, formatClock } from './utils'

/** Browser-zone clock computed with plain Date getters, independent of the formatter under test. */
function localClock(iso: string): string {
  const date = new Date(iso)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

describe('formatClock', () => {
  const PARIS = 'Europe/Paris'

  // The zone is passed explicitly so these assertions do not depend on the runner's timezone.
  describe('in Europe/Paris', () => {
    it('shows UTC+1 in winter', () => {
      expect(formatClock('2026-01-15T10:30:00.000Z', PARIS)).toBe('11:30:00')
    })

    it('shows UTC+2 in summer (DST)', () => {
      expect(formatClock('2026-07-15T10:30:00.000Z', PARIS)).toBe('12:30:00')
    })

    it('follows the DST switch of 2026-03-29 at 01:00 UTC', () => {
      expect(formatClock('2026-03-29T00:59:59Z', PARIS)).toBe('01:59:59')
      expect(formatClock('2026-03-29T01:00:00Z', PARIS)).toBe('03:00:00')
    })

    it('renders the same wall clock for instants given with an explicit offset', () => {
      expect(formatClock('2026-07-15T12:30:00+02:00', PARIS)).toBe('12:30:00')
      expect(formatClock('2026-07-15T06:30:00-04:00', PARIS)).toBe('12:30:00')
      expect(formatClock('2026-01-15T11:30:00+01:00', PARIS)).toBe('11:30:00')
      expect(formatClock('2026-01-15T11:30:00+01:00', PARIS)).toBe(formatClock('2026-01-15T10:30:00Z', PARIS))
    })

    it('renders midnight as 00:00:00, never 24:00:00', () => {
      expect(formatClock('2026-01-14T23:00:00Z', PARIS)).toBe('00:00:00')
    })

    it('keeps the seconds and ignores fractional seconds', () => {
      expect(formatClock('2026-01-15T10:30:07.999Z', PARIS)).toBe('11:30:07')
    })
  })

  it('is not pinned to UTC or to Paris: another zone gives its own wall clock', () => {
    expect(formatClock('2026-01-15T10:30:00Z', 'UTC')).toBe('10:30:00')
    expect(formatClock('2026-01-15T10:30:00Z', 'America/New_York')).toBe('05:30:00')
  })

  it('uses the browser timezone when no zone is given', () => {
    for (const iso of ['2026-01-15T10:30:00.000Z', '2026-07-15T10:30:00.000Z', '2026-07-15T12:30:00+02:00']) {
      expect(formatClock(iso)).toBe(localClock(iso))
    }
  })

  it.each([undefined, '', 'not-a-date', '2026-13-45T99:99:99Z'])('returns --:--:-- for %p', (value) => {
    expect(formatClock(value)).toBe('--:--:--')
    expect(formatClock(value, 'Europe/Paris')).toBe('--:--:--')
  })
})

describe('browserTimeZone', () => {
  it('is the IANA name the runtime resolves for the browser', () => {
    expect(browserTimeZone()).toBe(Intl.DateTimeFormat().resolvedOptions().timeZone)
  })
})

describe('clockZoneLabel', () => {
  const WINTER = new Date('2026-01-15T10:30:00Z')
  const SUMMER = new Date('2026-07-15T10:30:00Z')

  it('names UTC as UTC, whatever its alias', () => {
    expect(clockZoneLabel('UTC', WINTER)).toBe('UTC')
    expect(clockZoneLabel('Etc/UTC', SUMMER)).toBe('UTC')
  })

  it('follows the daylight saving time of the instant', () => {
    expect(clockZoneLabel('Europe/Paris', WINTER)).toBe('GMT+1')
    expect(clockZoneLabel('Europe/Paris', SUMMER)).toBe('GMT+2')
    expect(clockZoneLabel('America/New_York', WINTER)).toBe('GMT-5')
  })

  it('defaults to the browser zone', () => {
    expect(clockZoneLabel()).toBe(clockZoneLabel(browserTimeZone()))
  })
})
