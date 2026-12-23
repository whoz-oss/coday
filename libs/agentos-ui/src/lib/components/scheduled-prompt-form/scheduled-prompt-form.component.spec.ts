import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AgentConfigControllerService,
  DayOfWeek,
  MemberItem,
  MemberItemRoleEnum,
  ScheduledPrompt,
  SchedulerEndType,
  SchedulerUnit,
} from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { NamespaceMemberStateService } from '../../services/namespace-member-state.service'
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
  const memberState = { listMembers: jest.fn() }

  const members: MemberItem[] = [
    {
      id: 'u-1',
      externalId: 'alice',
      email: 'alice@example.com',
      firstname: 'Alice',
      lastname: 'Smith',
      role: MemberItemRoleEnum.MEMBER,
    },
    { id: 'u-2', externalId: 'bob', email: 'bob@example.com', role: MemberItemRoleEnum.ADMIN },
  ]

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
        interval: { value: number; setValue: (v: number) => void }
        timeUtc: { setValue: (v: string) => void }
        startDate: { setValue: (v: string) => void }
        worktree: { value: boolean; setValue: (v: boolean) => void }
        targetUserIds: { value: string[]; setValue: (v: string[]) => void }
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
    recurrence: { unit: SchedulerUnit.WEEK, days: [], interval: 1, timeUtc: '09:00' },
    planning: { startDate: '2026-06-02', endType: SchedulerEndType.NEVER },
    enabled: true,
    worktree: false,
    targetUserIds: [],
    removed: false,
  }

  function setup(scheduledPromptId: string | null = null, platformMode = false): void {
    TestBed.configureTestingModule({
      imports: [ScheduledPromptFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: platformMode ? {} : { namespaceId: 'ns-1' },
              paramMap: { get: (key: string) => (key === 'scheduledPromptId' ? scheduledPromptId : null) },
            },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: ScheduledPromptStateService, useValue: state },
        { provide: NamespaceMemberStateService, useValue: memberState },
        {
          provide: AgentConfigControllerService,
          useValue: { listByParentAgentConfig: () => of([]), listPlatformAgentsAgentConfig: () => of([]) },
        },
      ],
    })
    fixture = TestBed.createComponent(ScheduledPromptFormComponent)
    component = fixture.componentInstance
  }

  beforeEach(() => {
    state.getById.mockReset()
    state.create.mockReset().mockReturnValue(of({}))
    state.update.mockReset().mockReturnValue(of({}))
    memberState.listMembers.mockReset().mockReturnValue(of(members))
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

  describe('recurrence units and interval', () => {
    const intervalInput = (): HTMLInputElement | null => root().querySelector('#sp-interval')
    const daysFilter = (): boolean => root().textContent?.includes('Days of week') ?? false

    function fillRequiredFields(): void {
      const { name, agentConfigId, promptContent } = internals().form.controls
      name.setValue('Frequent')
      agentConfigId.setValue('agent-1')
      promptContent.setValue('Hello')
    }

    it('offers minutes, hours, days, weeks and months', () => {
      setup()
      fixture.detectChanges()

      const options = Array.from(root().querySelectorAll('#sp-unit option')).map((o) => o.textContent?.trim())
      expect(options).toEqual(['Minute(s)', 'Hour(s)', 'Day(s)', 'Week(s)', 'Month(s)'])
    })

    it('shows the interval and hides the days filter for MINUTE', () => {
      setup()
      internals().form.controls.unit.setValue(SchedulerUnit.MINUTE)
      fixture.detectChanges()

      expect(intervalInput()).not.toBeNull()
      expect(daysFilter()).toBe(false)
    })

    it('does not show the interval for WEEK and MONTH', () => {
      setup()
      fixture.detectChanges()
      expect(intervalInput()).toBeNull()
      expect(daysFilter()).toBe(true)
    })

    it.each([
      [SchedulerUnit.MINUTE, 0],
      [SchedulerUnit.MINUTE, 60],
      [SchedulerUnit.HOUR, 24],
      [SchedulerUnit.DAY, 32],
    ])('rejects an interval out of range for %s (%i)', (unit, interval) => {
      setup()
      fixture.detectChanges()
      internals().form.controls.unit.setValue(unit)
      internals().form.controls.interval.setValue(interval)

      expect(internals().form.hasError('intervalOutOfRange')).toBe(true)
      expect(internals().form.invalid).toBe(true)
    })

    it.each([
      [SchedulerUnit.MINUTE, 1],
      [SchedulerUnit.MINUTE, 59],
      [SchedulerUnit.HOUR, 23],
      [SchedulerUnit.DAY, 31],
    ])('accepts an interval in range for %s (%i)', (unit, interval) => {
      setup()
      fixture.detectChanges()
      internals().form.controls.unit.setValue(unit)
      internals().form.controls.interval.setValue(interval)

      expect(internals().form.hasError('intervalOutOfRange')).toBe(false)
    })

    it('sends the interval of a MINUTE prompt, with no days', () => {
      setup()
      fixture.detectChanges()
      fillRequiredFields()
      internals().form.controls.unit.setValue(SchedulerUnit.MINUTE)
      internals().form.controls.interval.setValue(15)

      internals().submit()

      const { recurrence } = state.create.mock.calls[0][0]
      expect(recurrence.unit).toBe(SchedulerUnit.MINUTE)
      expect(recurrence.interval).toBe(15)
      expect(recurrence.days).toEqual([])
    })

    it('sends interval 1 for a WEEK prompt even if another value was typed before', () => {
      setup()
      fixture.detectChanges()
      fillRequiredFields()
      internals().form.controls.unit.setValue(SchedulerUnit.HOUR)
      internals().form.controls.interval.setValue(5)
      internals().form.controls.unit.setValue(SchedulerUnit.WEEK)

      internals().submit()

      expect(state.create.mock.calls[0][0].recurrence.interval).toBe(1)
    })

    it('hydrates the interval of a stored prompt', () => {
      state.getById.mockReturnValue(
        of({
          ...weekPromptWithoutDays,
          recurrence: { unit: SchedulerUnit.HOUR, days: [], interval: 2, timeUtc: '09:00' },
        })
      )
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.interval.value).toBe(2)
      expect(intervalInput()).not.toBeNull()
    })

    it('reads a stored prompt without an interval as 1', () => {
      const legacy = {
        ...weekPromptWithoutDays,
        recurrence: { unit: SchedulerUnit.WEEK, days: [DayOfWeek.MONDAY], timeUtc: '09:00' },
      }
      state.getById.mockReturnValue(of(legacy))
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.interval.value).toBe(1)
    })
  })

  describe('local time hint', () => {
    it('shows what the UTC time is in the time zone of the browser', () => {
      setup()
      internals().form.controls.timeUtc.setValue('14:30')
      fixture.detectChanges()

      const hint = root().querySelector('[data-testid="local-time-hint"]')
      expect(hint?.textContent).toMatch(/^\d{2}:\d{2} in your time zone \(.+\)$/)
    })

    it('follows the time typed', () => {
      setup()
      fixture.detectChanges()
      const before = root().querySelector('[data-testid="local-time-hint"]')?.textContent

      internals().form.controls.timeUtc.setValue('21:15')
      fixture.detectChanges()
      const after = root().querySelector('[data-testid="local-time-hint"]')?.textContent

      expect(before).toBeTruthy()
      expect(after).toBeTruthy()
      expect(after).not.toBe(before)
    })
  })

  describe('Git worktree option', () => {
    const worktreeCheckbox = (): HTMLInputElement | undefined =>
      Array.from(root().querySelectorAll('label'))
        .find((label) => label.textContent?.includes('Create a Git worktree'))
        ?.querySelector('input[type="checkbox"]') ?? undefined

    function fillRequiredFields(): void {
      const { name, agentConfigId, promptContent } = internals().form.controls
      name.setValue('Nightly')
      agentConfigId.setValue('agent-1')
      promptContent.setValue('Hello')
    }

    it('shows the option unchecked by default and sends worktree: false', () => {
      setup()
      fixture.detectChanges()

      const checkbox = worktreeCheckbox()
      expect(checkbox).toBeDefined()
      expect(checkbox?.checked).toBe(false)

      fillRequiredFields()
      internals().submit()

      expect(state.create).toHaveBeenCalledTimes(1)
      expect(state.create.mock.calls[0][0].worktree).toBe(false)
    })

    it('sends worktree: true once the option is checked', () => {
      setup()
      fixture.detectChanges()

      internals().form.controls.worktree.setValue(true)
      fillRequiredFields()
      internals().submit()

      expect(state.create.mock.calls[0][0].worktree).toBe(true)
    })

    it('hydrates the option from a stored prompt that asks for a worktree', () => {
      state.getById.mockReturnValue(of({ ...weekPromptWithoutDays, worktree: true }))
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.worktree.value).toBe(true)
      expect(worktreeCheckbox()?.checked).toBe(true)
    })

    it('reads a stored prompt without the field as no worktree', () => {
      const legacy: Partial<ScheduledPrompt> = { ...weekPromptWithoutDays }
      delete legacy.worktree
      state.getById.mockReturnValue(of(legacy))
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.worktree.value).toBe(false)
      expect(worktreeCheckbox()?.checked).toBe(false)
    })

    it('does not offer the option for a platform-scope prompt, and sends worktree: false', () => {
      setup(null, true)
      fixture.detectChanges()

      expect(worktreeCheckbox()).toBeUndefined()

      internals().form.controls.worktree.setValue(true)
      fillRequiredFields()
      internals().submit()

      expect(state.create.mock.calls[0][0].worktree).toBe(false)
    })
  })

  describe('target members', () => {
    const memberCheckboxes = (): HTMLInputElement[] =>
      Array.from(root().querySelectorAll('[data-testid="target-members"] input[type="checkbox"]'))
    const memberLabels = (): string[] =>
      Array.from(root().querySelectorAll('[data-testid="target-members"] label')).map(
        (l) => l.textContent?.trim() ?? ''
      )

    function fillRequiredFields(): void {
      const { name, agentConfigId, promptContent } = internals().form.controls
      name.setValue('Nightly')
      agentConfigId.setValue('agent-1')
      promptContent.setValue('Hello')
    }

    it('lists the namespace members unchecked and sends an empty selection by default', () => {
      setup()
      fixture.detectChanges()

      expect(memberState.listMembers).toHaveBeenCalledWith('ns-1')
      expect(memberLabels()).toEqual(['Alice Smith', 'bob@example.com'])
      expect(memberCheckboxes().every((c) => !c.checked)).toBe(true)

      fillRequiredFields()
      internals().submit()

      expect(state.create.mock.calls[0][0].targetUserIds).toEqual([])
    })

    it('sends the checked member', () => {
      setup()
      fixture.detectChanges()

      memberCheckboxes()[1].click()
      fillRequiredFields()
      internals().submit()

      expect(state.create.mock.calls[0][0].targetUserIds).toEqual(['u-2'])
    })

    it('hydrates the selection of a stored prompt and renders it checked', () => {
      state.getById.mockReturnValue(of({ ...weekPromptWithoutDays, targetUserIds: ['u-1'] }))
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.targetUserIds.value).toEqual(['u-1'])
      expect(memberCheckboxes().map((c) => c.checked)).toEqual([true, false])
    })

    it('keeps a selected id that is not a listed member visible, and in the payload', () => {
      state.getById.mockReturnValue(of({ ...weekPromptWithoutDays, targetUserIds: ['u-gone'] }))
      setup('sp-1')
      fixture.detectChanges()

      expect(memberLabels()).toContain('Unknown user (u-gone)')
      expect(memberCheckboxes()[2].checked).toBe(true)

      internals().submit()
      expect(state.update.mock.calls[0][1].targetUserIds).toEqual(['u-gone'])
    })

    it('drops an unknown selected id once it is unchecked', () => {
      state.getById.mockReturnValue(of({ ...weekPromptWithoutDays, targetUserIds: ['u-gone'] }))
      setup('sp-1')
      fixture.detectChanges()

      memberCheckboxes()[2].click()
      internals().submit()

      expect(state.update.mock.calls[0][1].targetUserIds).toEqual([])
    })

    it('reads a stored prompt without the field as every member', () => {
      const legacy: Partial<ScheduledPrompt> = { ...weekPromptWithoutDays }
      delete legacy.targetUserIds
      state.getById.mockReturnValue(of(legacy))
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.targetUserIds.value).toEqual([])
    })

    it('offers no picker for a platform-scope prompt, does not list members and sends an empty selection', () => {
      setup(null, true)
      fixture.detectChanges()

      expect(root().querySelector('[data-testid="target-members"]')).toBeNull()
      expect(memberState.listMembers).not.toHaveBeenCalled()

      internals().form.controls.targetUserIds.setValue(['u-1'])
      fillRequiredFields()
      internals().submit()

      expect(state.create.mock.calls[0][0].targetUserIds).toEqual([])
    })

    it('shows the hint and still submits when the members cannot be listed', () => {
      memberState.listMembers.mockReturnValue(throwError(() => new Error('403')))
      setup()
      fixture.detectChanges()

      expect(memberCheckboxes()).toEqual([])
      expect(root().textContent).toContain('No member to list')

      fillRequiredFields()
      internals().submit()

      expect(state.create).toHaveBeenCalledTimes(1)
      expect(state.create.mock.calls[0][0].targetUserIds).toEqual([])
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
          recurrence: {
            unit: SchedulerUnit.WEEK,
            days: [DayOfWeek.MONDAY, DayOfWeek.THURSDAY],
            interval: 1,
            timeUtc: '09:00',
          },
        })
      )
      setup('sp-1')
      fixture.detectChanges()

      expect(internals().form.controls.days.value).toEqual([DayOfWeek.MONDAY, DayOfWeek.THURSDAY])
    })
  })
})
