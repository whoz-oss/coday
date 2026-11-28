import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AgentConfigControllerService,
  DayOfWeek,
  ScheduledPrompt,
  SchedulerEndType,
  SchedulerUnit,
} from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { ScheduledPromptStateService } from '../../services/scheduled-prompt-state.service'
import { ScheduledPromptFormComponent, dayOfWeekFromIsoDate } from './scheduled-prompt-form.component'

/**
 * Days of week of the scheduled prompt form: an empty selection never means "every day" (the scheduler fires
 * on the start date's weekday only), so the form makes the days explicit and requires at least one for WEEK.
 *
 * All the state is prepared before the first detectChanges: the component is OnPush and the form state
 * is not a signal, so a later detectChanges would not refresh the view.
 */
describe('ScheduledPromptFormComponent (days of week)', () => {
  let fixture: ComponentFixture<ScheduledPromptFormComponent>
  let component: ScheduledPromptFormComponent

  const state = {
    getById: jest.fn(),
    create: jest.fn(),
    update: jest.fn(),
  }

  type Internals = {
    form: {
      invalid: boolean
      hasError: (code: string) => boolean
      controls: {
        name: { setValue: (v: string) => void }
        agentConfigId: { setValue: (v: string) => void }
        promptContent: { setValue: (v: string) => void }
        unit: { setValue: (v: SchedulerUnit) => void }
        days: { value: DayOfWeek[]; setValue: (v: DayOfWeek[]) => void }
      }
    }
    submit: () => void
  }
  const internals = () => component as unknown as Internals
  const root = () => fixture.nativeElement as HTMLElement

  const weekPromptWithoutDays: ScheduledPrompt = {
    id: 'sp-1',
    namespaceId: 'ns-1',
    name: 'Weekly report',
    agentConfigId: 'agent-1',
    promptContent: 'Report',
    recurrence: { unit: SchedulerUnit.WEEK, days: [], timeUtc: '09:00' },
    planning: { startDate: '2026-06-02', endType: SchedulerEndType.NEVER },
    enabled: true,
    removed: false,
  }

  function setup(scheduledPromptId: string | null = null): void {
    TestBed.configureTestingModule({
      imports: [ScheduledPromptFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: { namespaceId: 'ns-1' },
              paramMap: { get: (key: string) => (key === 'scheduledPromptId' ? scheduledPromptId : null) },
            },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: ScheduledPromptStateService, useValue: state },
        { provide: AgentConfigControllerService, useValue: { listByParentAgentConfig: () => of([]) } },
      ],
    })
    fixture = TestBed.createComponent(ScheduledPromptFormComponent)
    component = fixture.componentInstance
  }

  beforeEach(() => {
    state.getById.mockReset()
    state.create.mockReset().mockReturnValue(of({}))
    state.update.mockReset().mockReturnValue(of({}))
  })

  describe('dayOfWeekFromIsoDate', () => {
    it('maps an ISO date to its weekday', () => {
      expect(dayOfWeekFromIsoDate('2026-06-07')).toBe(DayOfWeek.SUNDAY)
      expect(dayOfWeekFromIsoDate('2026-06-01')).toBe(DayOfWeek.MONDAY)
      expect(dayOfWeekFromIsoDate('2026-06-02')).toBe(DayOfWeek.TUESDAY)
    })

    it('returns null for an empty or invalid date', () => {
      expect(dayOfWeekFromIsoDate('')).toBeNull()
      expect(dayOfWeekFromIsoDate('not-a-date')).toBeNull()
      expect(dayOfWeekFromIsoDate('2026-13-45')).toBeNull()
    })
  })

  describe('create mode', () => {
    beforeEach(() => {
      setup()
    })

    it('no longer claims that leaving the days empty runs every day', () => {
      fixture.detectChanges()

      expect(root().textContent).not.toContain('Leave empty to run every day')
      expect(root().textContent).toContain('The prompt runs every week on each selected day.')
    })

    it('pre-checks the weekday of today and does not raise daysRequired', () => {
      fixture.detectChanges()

      const jsDay = new Date().getDay() // local date, like todayIsoDate()
      const expected = [
        DayOfWeek.SUNDAY,
        DayOfWeek.MONDAY,
        DayOfWeek.TUESDAY,
        DayOfWeek.WEDNESDAY,
        DayOfWeek.THURSDAY,
        DayOfWeek.FRIDAY,
        DayOfWeek.SATURDAY,
      ][jsDay]
      expect(internals().form.controls.days.value).toEqual([expected])
      expect(internals().form.hasError('daysRequired')).toBe(false)
    })

    it('requires at least one day for WEEK, not for MONTH', () => {
      fixture.detectChanges()
      const { days, unit } = internals().form.controls

      unit.setValue(SchedulerUnit.WEEK)
      days.setValue([])
      expect(internals().form.hasError('daysRequired')).toBe(true)
      expect(internals().form.invalid).toBe(true)

      unit.setValue(SchedulerUnit.MONTH)
      expect(internals().form.hasError('daysRequired')).toBe(false)
    })

    it('sends days: [] for a MONTH prompt even if days were selected before', () => {
      fixture.detectChanges()
      const { name, agentConfigId, promptContent, unit, days } = internals().form.controls
      name.setValue('Monthly')
      agentConfigId.setValue('agent-1')
      promptContent.setValue('Hello')
      days.setValue([DayOfWeek.MONDAY, DayOfWeek.FRIDAY])
      unit.setValue(SchedulerUnit.MONTH)

      internals().submit()

      expect(state.create).toHaveBeenCalledTimes(1)
      expect(state.create.mock.calls[0][0].recurrence.days).toEqual([])
      expect(state.create.mock.calls[0][0].recurrence.unit).toBe(SchedulerUnit.MONTH)
    })
  })

  describe('edit mode', () => {
    it('opens a legacy WEEK prompt saved without days with its start date weekday checked', () => {
      state.getById.mockReturnValue(of(weekPromptWithoutDays))
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.days.value).toEqual([DayOfWeek.TUESDAY])
      expect(internals().form.hasError('daysRequired')).toBe(false)
    })

    it('keeps the days of a WEEK prompt that already has some', () => {
      state.getById.mockReturnValue(
        of({
          ...weekPromptWithoutDays,
          recurrence: { unit: SchedulerUnit.WEEK, days: [DayOfWeek.MONDAY, DayOfWeek.THURSDAY], timeUtc: '09:00' },
        })
      )
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.days.value).toEqual([DayOfWeek.MONDAY, DayOfWeek.THURSDAY])
    })
  })
})
