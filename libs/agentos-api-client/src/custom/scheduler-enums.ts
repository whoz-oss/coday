/**
 * Scheduler enums — stable aliases over the generated OpenAPI enums.
 *
 * Lives in src/custom/ so it survives client regeneration.
 * Consuming code imports from here rather than from the generated model files,
 * which avoids breakage when the generator renames inline enums.
 */
import { Recurrence, RecurrenceDaysEnum, RecurrenceUnitEnum } from '../lib/model/recurrence'
import { PlanningEndTypeEnum } from '../lib/model/planning'

/** Recurrence unit: MINUTE | HOUR (interval units, use `every`) | WEEK | MONTH */
export const SchedulerUnit = RecurrenceUnitEnum
export type SchedulerUnit = RecurrenceUnitEnum

/** Schedule end condition: NEVER | ON_DATE | OCCURRENCES */
export const SchedulerEndType = PlanningEndTypeEnum
export type SchedulerEndType = PlanningEndTypeEnum

/**
 * Day-of-week filter for weekly recurrences.
 * Note: the generated enum uses full names (MONDAY…SUNDAY).
 */
export const DayOfWeek = RecurrenceDaysEnum
export type DayOfWeek = RecurrenceDaysEnum

/**
 * Human-readable short labels for each DayOfWeek value.
 * Used by form and item components.
 */
export const DAY_OF_WEEK_LABELS: Record<DayOfWeek, string> = {
  [RecurrenceDaysEnum.MONDAY]: 'Mon',
  [RecurrenceDaysEnum.TUESDAY]: 'Tue',
  [RecurrenceDaysEnum.WEDNESDAY]: 'Wed',
  [RecurrenceDaysEnum.THURSDAY]: 'Thu',
  [RecurrenceDaysEnum.FRIDAY]: 'Fri',
  [RecurrenceDaysEnum.SATURDAY]: 'Sat',
  [RecurrenceDaysEnum.SUNDAY]: 'Sun',
}

/**
 * Human-readable full names for each DayOfWeek value.
 * Used by the item component schedule label.
 */
export const DAY_OF_WEEK_FULL_LABELS: Record<DayOfWeek, string> = {
  [RecurrenceDaysEnum.MONDAY]: 'Monday',
  [RecurrenceDaysEnum.TUESDAY]: 'Tuesday',
  [RecurrenceDaysEnum.WEDNESDAY]: 'Wednesday',
  [RecurrenceDaysEnum.THURSDAY]: 'Thursday',
  [RecurrenceDaysEnum.FRIDAY]: 'Friday',
  [RecurrenceDaysEnum.SATURDAY]: 'Saturday',
  [RecurrenceDaysEnum.SUNDAY]: 'Sunday',
}

/** True for the interval units (MINUTE, HOUR), which repeat every `recurrence.every`. */
export function isIntervalUnit(unit: SchedulerUnit): boolean {
  return unit === SchedulerUnit.MINUTE || unit === SchedulerUnit.HOUR
}

/**
 * Human-readable schedule label shared by the scheduled-prompt list and item.
 * Examples:
 *   "Every week at 09:00 UTC"
 *   "Every week (Monday, Wednesday) at 09:00 UTC"
 *   "Every month at 09:00 UTC"
 *   "Every 15 minutes from 00:00 UTC"
 *   "Every 2 hours (Monday, Friday) from 00:30 UTC"
 */
export function formatScheduleLabel(recurrence: Recurrence): string {
  const filterable = recurrence.unit !== SchedulerUnit.MONTH
  const days =
    filterable && recurrence.days?.length
      ? ` (${recurrence.days.map((day) => DAY_OF_WEEK_FULL_LABELS[day] ?? day).join(', ')})`
      : ''
  if (isIntervalUnit(recurrence.unit)) {
    const every = recurrence.every ?? 1
    const noun = recurrence.unit === SchedulerUnit.MINUTE ? 'minute' : 'hour'
    const period = every === 1 ? noun : `${every} ${noun}s`
    return `Every ${period}${days} from ${recurrence.timeUtc} UTC`
  }
  const unit = recurrence.unit === SchedulerUnit.WEEK ? 'week' : 'month'
  return `Every ${unit}${days} at ${recurrence.timeUtc} UTC`
}
