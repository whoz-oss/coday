import { relativeTime, slotLabel } from './labels'

describe('labels', () => {
  const now = new Date('2026-11-01T10:00:00Z')

  it('formats relative times in French', () => {
    expect(relativeTime(undefined, now)).toBe('—')
    expect(relativeTime('2026-11-01T09:59:30Z', now)).toBe("à l'instant")
    expect(relativeTime('2026-11-01T09:45:00Z', now)).toBe('il y a 15 min')
    expect(relativeTime('2026-11-01T07:00:00Z', now)).toBe('il y a 3 h')
    expect(relativeTime('2026-10-28T10:00:00Z', now)).toBe('il y a 4 j')
    expect(relativeTime('2026-11-01T10:05:00Z', now)).toBe('à venir')
  })

  it('formats sweep slots, leaving unknown formats untouched', () => {
    expect(slotLabel('20261101T1015')).toBe('01/11 10:15')
    expect(slotLabel('weird')).toBe('weird')
  })
})
