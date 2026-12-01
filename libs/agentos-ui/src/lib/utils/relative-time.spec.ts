import { relativeTime } from './relative-time'

describe('relativeTime', () => {
  const now = new Date('2026-12-01T12:00:00Z')
  const ago = (ms: number) => new Date(now.getTime() - ms).toISOString()

  it('says "just now" under a minute', () => {
    expect(relativeTime(ago(0), now)).toBe('just now')
    expect(relativeTime(ago(59_000), now)).toBe('just now')
  })

  it('counts minutes under an hour', () => {
    expect(relativeTime(ago(60_000), now)).toBe('1 min ago')
    expect(relativeTime(ago(5 * 60_000), now)).toBe('5 min ago')
    expect(relativeTime(ago(59 * 60_000), now)).toBe('59 min ago')
  })

  it('counts hours under a day', () => {
    expect(relativeTime(ago(60 * 60_000), now)).toBe('1 h ago')
    expect(relativeTime(ago(3 * 60 * 60_000), now)).toBe('3 h ago')
    expect(relativeTime(ago(23 * 60 * 60_000), now)).toBe('23 h ago')
  })

  it('counts days under a week', () => {
    expect(relativeTime(ago(24 * 60 * 60_000), now)).toBe('1 d ago')
    expect(relativeTime(ago(2 * 24 * 60 * 60_000), now)).toBe('2 d ago')
    expect(relativeTime(ago(6 * 24 * 60 * 60_000), now)).toBe('6 d ago')
  })

  it('falls back to a short date from a week on, with the year only when it is not the current one', () => {
    const sameYear = relativeTime(ago(10 * 24 * 60 * 60_000), now)
    const otherYear = relativeTime('2024-03-05T10:00:00Z', now)

    expect(sameYear).not.toMatch(/ago|just now/)
    expect(sameYear).not.toContain('2026')
    expect(otherYear).toContain('2024')
  })

  it('reads a date in the future as "just now"', () => {
    expect(relativeTime(new Date(now.getTime() + 5 * 60_000).toISOString(), now)).toBe('just now')
  })

  it('returns an empty string for a value that is not a date', () => {
    expect(relativeTime('not a date', now)).toBe('')
  })
})
