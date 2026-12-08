import { NO_TIME, formatInstant, formatInstantShort } from './time'

// Paris is UTC+1 in winter and UTC+2 from the last Sunday of March (01:00Z) to the last Sunday of October (01:00Z).
const WINTER_UTC = '2024-01-15T13:03:05Z'
const SUMMER_UTC = '2024-07-15T12:03:05Z'

describe('formatInstant', () => {
  it('reads a winter instant in Europe/Paris one hour after UTC, zone named', () => {
    expect(formatInstant(WINTER_UTC, 'Europe/Paris')).toBe('15/01/2024, 14:03:05 GMT+1')
  })

  it('reads a summer instant in Europe/Paris two hours after UTC, zone named', () => {
    expect(formatInstant(SUMMER_UTC, 'Europe/Paris')).toBe('15/07/2024, 14:03:05 GMT+2')
  })

  it('keeps UTC as UTC, and says so', () => {
    expect(formatInstant(WINTER_UTC, 'UTC')).toBe('15/01/2024, 13:03:05 UTC')
  })

  it('follows the date across the summer time changes, never a fixed offset', () => {
    expect(formatInstant('2024-03-31T00:59:59Z', 'Europe/Paris')).toBe('31/03/2024, 01:59:59 GMT+1')
    expect(formatInstant('2024-03-31T01:00:00Z', 'Europe/Paris')).toBe('31/03/2024, 03:00:00 GMT+2')
    expect(formatInstant('2024-10-27T00:59:59Z', 'Europe/Paris')).toBe('27/10/2024, 02:59:59 GMT+2')
    expect(formatInstant('2024-10-27T01:00:00Z', 'Europe/Paris')).toBe('27/10/2024, 02:00:00 GMT+1')
  })

  it('moves the date with the clock, and writes midnight as 00, not 24', () => {
    expect(formatInstant('2024-01-15T23:30:00Z', 'Europe/Paris')).toBe('16/01/2024, 00:30:00 GMT+1')
  })

  it('converts an instant that carries its own offset', () => {
    expect(formatInstant('2024-07-15T14:03:05+02:00', 'UTC')).toBe('15/07/2024, 12:03:05 UTC')
  })

  it('falls back on the zone of the browser for a zone the runtime does not know, still named', () => {
    // The zone of the machine is not pinned here: only the shape is asserted (the day depends on the zone).
    expect(formatInstant(WINTER_UTC, 'Nowhere/City')).toMatch(/^\d{2}\/01\/2024, \d{2}:\d{2}:\d{2} \S+$/)
  })

  it('returns a dash for an absent or invalid instant, whatever the zone', () => {
    for (const zone of [undefined, 'UTC', 'Europe/Paris']) {
      expect(formatInstant(undefined, zone)).toBe(NO_TIME)
      expect(formatInstant('', zone)).toBe(NO_TIME)
      expect(formatInstant('not-a-date', zone)).toBe(NO_TIME)
    }
    expect(NO_TIME).toBe('—')
  })
})

describe('formatInstantShort', () => {
  it('drops the year and the seconds, keeps the zone', () => {
    expect(formatInstantShort(WINTER_UTC, 'Europe/Paris')).toBe('15/01 14:03 GMT+1')
    expect(formatInstantShort(SUMMER_UTC, 'Europe/Paris')).toBe('15/07 14:03 GMT+2')
    expect(formatInstantShort(WINTER_UTC, 'UTC')).toBe('15/01 13:03 UTC')
  })

  it('returns a dash for an absent or invalid instant', () => {
    expect(formatInstantShort(undefined, 'UTC')).toBe(NO_TIME)
    expect(formatInstantShort('not-a-date', 'UTC')).toBe(NO_TIME)
  })
})
