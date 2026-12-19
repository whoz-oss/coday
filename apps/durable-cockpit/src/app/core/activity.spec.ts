import { barPercent, formatDuration, formatUsd, lastDays, share, weekLabel } from './activity'

describe('activity helpers', () => {
  it('formats durations at the precision a reader needs, a dash when unknown', () => {
    expect(formatDuration(null)).toBe('—')
    expect(formatDuration(-1)).toBe('—')
    expect(formatDuration(42_000)).toBe('42 s')
    expect(formatDuration(12 * 60_000)).toBe('12 min')
    expect(formatDuration(185 * 60_000)).toBe('3 h 05')
    expect(formatDuration(52 * 3_600_000)).toBe('2 d 4 h')
  })

  it('marks a cost total as a lower bound when some costs are unknown', () => {
    expect(formatUsd(12.4)).toBe('$12.40')
    expect(formatUsd(12.4, 3, 4)).toBe('≥ $12.40')
    expect(formatUsd(12.4, 4, 4)).toBe('$12.40')
    expect(formatUsd(null)).toBe('—')
  })

  it('shares, ranges, week labels and bars', () => {
    expect(share(3, 10)).toBe('3 / 10 (30 %)')
    expect(share(0, 0)).toBe('—')
    expect(lastDays(7, new Date('2026-12-19T15:00:00Z'))).toEqual({ from: '2026-12-13', to: '2026-12-20' })
    expect(weekLabel('2026-12-14T00:00:00Z')).toBe('14 Dec')
    expect(barPercent(5, 10)).toBe(50)
    expect(barPercent(null, 10)).toBe(0)
    expect(barPercent(20, 10)).toBe(100)
    expect(barPercent(3, 0)).toBe(0)
  })
})
