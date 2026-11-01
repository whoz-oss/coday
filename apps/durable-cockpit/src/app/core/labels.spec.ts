import { relativeTime, slotLabel } from './labels'

describe('labels', () => {
  const now = new Date('2026-11-01T10:00:00Z')

  it('formats relative times', () => {
    expect(relativeTime(undefined, now)).toBe('—')
    expect(relativeTime('2026-11-01T09:59:30Z', now)).toBe('just now')
    expect(relativeTime('2026-11-01T09:45:00Z', now)).toBe('15 min ago')
    expect(relativeTime('2026-11-01T07:00:00Z', now)).toBe('3 h ago')
    expect(relativeTime('2026-10-28T10:00:00Z', now)).toBe('4 d ago')
    expect(relativeTime('2026-11-01T10:05:00Z', now)).toBe('upcoming')
  })

  it('formats sweep slots, leaving unknown formats untouched', () => {
    expect(slotLabel('20261101T1015')).toBe('01/11 10:15')
    expect(slotLabel('weird')).toBe('weird')
  })
})
