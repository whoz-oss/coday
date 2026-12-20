import { shortAge } from './short-age'

describe('shortAge', () => {
  const minutes = (n: number) => n * 60_000
  const hours = (n: number) => n * 3_600_000
  const days = (n: number) => n * 86_400_000

  it('says now under a minute, and for a date in the future', () => {
    expect(shortAge(0)).toBe('now')
    expect(shortAge(59_999)).toBe('now')
    expect(shortAge(-5_000)).toBe('now')
  })

  it('counts minutes under an hour', () => {
    expect(shortAge(minutes(1))).toBe('1m')
    expect(shortAge(minutes(59))).toBe('59m')
  })

  it('counts hours under a day', () => {
    expect(shortAge(hours(1))).toBe('1h')
    expect(shortAge(hours(23))).toBe('23h')
  })

  it('counts days from a day on', () => {
    expect(shortAge(days(1))).toBe('1d')
    expect(shortAge(days(6))).toBe('6d')
    expect(shortAge(days(40))).toBe('40d')
  })
})
