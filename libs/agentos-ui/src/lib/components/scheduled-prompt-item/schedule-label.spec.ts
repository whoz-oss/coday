import { DayOfWeek, formatScheduleLabel, SchedulerUnit } from '@whoz-oss/agentos-api-client'

describe('formatScheduleLabel', () => {
  it('labels calendar units at a fixed time', () => {
    expect(formatScheduleLabel({ unit: SchedulerUnit.WEEK, days: [], timeUtc: '09:00' })).toBe(
      'Every week at 09:00 UTC'
    )
    expect(
      formatScheduleLabel({ unit: SchedulerUnit.WEEK, days: [DayOfWeek.MONDAY, DayOfWeek.FRIDAY], timeUtc: '09:00' })
    ).toBe('Every week (Monday, Friday) at 09:00 UTC')
    expect(formatScheduleLabel({ unit: SchedulerUnit.MONTH, days: [DayOfWeek.MONDAY], timeUtc: '08:30' })).toBe(
      'Every month at 08:30 UTC'
    )
  })

  it('labels interval units from their grid anchor', () => {
    expect(formatScheduleLabel({ unit: SchedulerUnit.MINUTE, every: 15, days: [], timeUtc: '00:00' })).toBe(
      'Every 15 minutes from 00:00 UTC'
    )
    expect(formatScheduleLabel({ unit: SchedulerUnit.HOUR, every: 1, days: [], timeUtc: '00:30' })).toBe(
      'Every hour from 00:30 UTC'
    )
    expect(
      formatScheduleLabel({ unit: SchedulerUnit.HOUR, every: 2, days: [DayOfWeek.MONDAY], timeUtc: '00:30' })
    ).toBe('Every 2 hours (Monday) from 00:30 UTC')
  })
})
