import { DayOfWeek, Recurrence, SchedulerUnit } from '@whoz-oss/agentos-api-client'
import { localTimeHint, nextRunLabel, scheduleLabel } from './schedule-label'

describe('schedule-label', () => {
  const recurrence = (overrides: Partial<Recurrence>): Recurrence => ({
    unit: SchedulerUnit.WEEK,
    days: [],
    interval: 1,
    timeUtc: '09:00',
    ...overrides,
  })

  describe('scheduleLabel', () => {
    it('keeps the weekly and monthly labels unchanged', () => {
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.WEEK }))).toBe('Every week at 09:00 UTC')
      expect(
        scheduleLabel(recurrence({ unit: SchedulerUnit.WEEK, days: [DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY] }))
      ).toBe('Every week (Monday, Wednesday) at 09:00 UTC')
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.MONTH }))).toBe('Every month at 09:00 UTC')
    })

    it('labels minutes, singular and plural, without the anchor time', () => {
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.MINUTE, interval: 1 }))).toBe('Every minute')
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.MINUTE, interval: 15 }))).toBe('Every 15 minutes')
    })

    it('labels hours, singular and plural, without the anchor time', () => {
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.HOUR, interval: 1 }))).toBe('Every hour')
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.HOUR, interval: 2 }))).toBe('Every 2 hours')
    })

    it('labels days, singular and plural, with the time', () => {
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.DAY, interval: 1 }))).toBe('Every day at 09:00 UTC')
      expect(scheduleLabel(recurrence({ unit: SchedulerUnit.DAY, interval: 3 }))).toBe('Every 3 days at 09:00 UTC')
    })

    it('reads a recurrence stored without an interval as 1', () => {
      const legacy = { unit: SchedulerUnit.MINUTE, days: [], timeUtc: '09:00' } as unknown as Recurrence
      expect(scheduleLabel(legacy)).toBe('Every minute')
    })
  })

  describe('nextRunLabel', () => {
    it('shows the local time and its UTC equivalent', () => {
      const label = nextRunLabel('2026-12-02T14:30:00Z', 'Europe/Paris')

      expect(label).toContain('15:30')
      expect(label).toContain('14:30 UTC')
      expect(label).toContain('2 Dec 2026')
    })

    it('applies the daylight saving time of the date', () => {
      expect(nextRunLabel('2026-07-01T14:30:00Z', 'Europe/Paris')).toContain('16:30')
    })

    it('is null when there is no next run or it cannot be read', () => {
      expect(nextRunLabel(null)).toBeNull()
      expect(nextRunLabel(undefined)).toBeNull()
      expect(nextRunLabel('')).toBeNull()
      expect(nextRunLabel('not-a-date')).toBeNull()
    })
  })

  describe('localTimeHint', () => {
    it('gives the local time of a UTC time, with the daylight saving time of the date', () => {
      expect(localTimeHint('14:30', '2026-07-01', 'Europe/Paris')).toBe('16:30 in your time zone (Europe/Paris)')
      expect(localTimeHint('14:30', '2026-12-02', 'Europe/Paris')).toBe('15:30 in your time zone (Europe/Paris)')
    })

    it('is null for an invalid time or date', () => {
      expect(localTimeHint('', '2026-12-02', 'Europe/Paris')).toBeNull()
      expect(localTimeHint('25:00', '2026-12-02', 'Europe/Paris')).toBeNull()
      expect(localTimeHint('14:30', '', 'Europe/Paris')).toBeNull()
      expect(localTimeHint('14:30', 'not-a-date', 'Europe/Paris')).toBeNull()
    })
  })
})
