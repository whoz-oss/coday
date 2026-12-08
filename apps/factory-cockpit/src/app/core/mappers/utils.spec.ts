import { CLOCK_PLACEHOLDER, browserTimeZone, clockZoneLabel, formatClock } from './utils'

// Paris is UTC+1 in winter and UTC+2 from the last Sunday of March (01:00Z) to the last Sunday of October (01:00Z).
const WINTER_UTC = '2024-01-15T13:03:05.000Z'
const SUMMER_UTC = '2024-07-15T12:03:05.000Z'

describe('formatClock', () => {
  it('reads a winter instant in Europe/Paris one hour after UTC', () => {
    expect(formatClock(WINTER_UTC, 'Europe/Paris')).toBe('14:03:05')
  })

  it('reads a summer instant in Europe/Paris two hours after UTC', () => {
    expect(formatClock(SUMMER_UTC, 'Europe/Paris')).toBe('14:03:05')
  })

  it('keeps UTC as UTC', () => {
    expect(formatClock(WINTER_UTC, 'UTC')).toBe('13:03:05')
    expect(formatClock(SUMMER_UTC, 'UTC')).toBe('12:03:05')
  })

  it('follows the date across the summer time changes, never a fixed offset', () => {
    expect(formatClock('2024-03-31T00:59:59Z', 'Europe/Paris')).toBe('01:59:59')
    expect(formatClock('2024-03-31T01:00:00Z', 'Europe/Paris')).toBe('03:00:00')
    expect(formatClock('2024-10-27T00:59:59Z', 'Europe/Paris')).toBe('02:59:59')
    expect(formatClock('2024-10-27T01:00:00Z', 'Europe/Paris')).toBe('02:00:00')
  })

  it('writes midnight as 00, not 24', () => {
    expect(formatClock('2024-01-15T23:30:00Z', 'Europe/Paris')).toBe('00:30:00')
  })

  it('converts an instant that carries its own offset', () => {
    expect(formatClock('2024-07-15T14:03:05+02:00', 'UTC')).toBe('12:03:05')
    expect(formatClock('2024-07-15T14:03:05+02:00', 'Europe/Paris')).toBe('14:03:05')
  })

  it('uses the zone of the machine without an explicit zone (pinned to UTC by the jest config)', () => {
    expect(formatClock(WINTER_UTC)).toBe('13:03:05')
  })

  it('falls back on the zone of the machine for a zone the runtime does not know', () => {
    expect(formatClock(WINTER_UTC, 'Nowhere/City')).toBe('13:03:05')
  })

  it('returns the placeholder for an absent or invalid instant, whatever the zone', () => {
    for (const zone of [undefined, 'UTC', 'Europe/Paris']) {
      expect(formatClock(undefined, zone)).toBe(CLOCK_PLACEHOLDER)
      expect(formatClock('', zone)).toBe(CLOCK_PLACEHOLDER)
      expect(formatClock('not-a-date', zone)).toBe(CLOCK_PLACEHOLDER)
    }
    expect(CLOCK_PLACEHOLDER).toBe('--:--:--')
  })
})

describe('clockZoneLabel', () => {
  it('names Paris by its offset at the date: GMT+1 in winter, GMT+2 in summer', () => {
    expect(clockZoneLabel(new Date(WINTER_UTC), 'Europe/Paris')).toBe('GMT+1')
    expect(clockZoneLabel(new Date(SUMMER_UTC), 'Europe/Paris')).toBe('GMT+2')
  })

  it('names UTC as UTC', () => {
    expect(clockZoneLabel(new Date(WINTER_UTC), 'UTC')).toBe('UTC')
  })

  it('names the zone of the machine without an explicit zone (pinned to UTC by the jest config)', () => {
    expect(clockZoneLabel(new Date(WINTER_UTC))).toBe('UTC')
    expect(browserTimeZone()).toBe('UTC')
  })

  it('is empty for an invalid date', () => {
    expect(clockZoneLabel(new Date('not-a-date'), 'Europe/Paris')).toBe('')
  })
})
