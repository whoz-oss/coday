import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, signal } from '@angular/core'
import { HttpErrorResponse } from '@angular/common/http'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { startWith } from 'rxjs'
import {
  AbstractControl,
  FormControl,
  FormGroup,
  ReactiveFormsModule,
  ValidationErrors,
  Validators,
} from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AgentConfig,
  AgentConfigControllerService,
  DAY_OF_WEEK_LABELS,
  DayOfWeek,
  MemberItem,
  ScheduledPrompt,
  SchedulerEndType,
  SchedulerUnit,
} from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { catchError, forkJoin, of, Observable } from 'rxjs'
import { ScheduledPromptStateService } from '../../services/scheduled-prompt-state.service'
import { NamespaceMemberStateService } from '../../services/namespace-member-state.service'
import { localTimeHint } from '../../utils/schedule-label'

/**
 * ScheduledPromptFormComponent — full-page create / edit form for a scheduled prompt.
 *
 * Mode is determined by the presence of `:scheduledPromptId` in the route params:
 * - `/:namespaceId/scheduled-prompts/new`                          → create mode (namespace scope)
 * - `/:namespaceId/scheduled-prompts/:scheduledPromptId/edit`       → edit mode (namespace scope)
 * - `/admin/scheduled-prompts/new`                                 → create mode (platform scope)
 * - `/admin/scheduled-prompts/:scheduledPromptId/edit`             → edit mode (platform scope)
 *
 * Platform mode is detected when `namespaceId` is absent from the route params.
 */
@Component({
  selector: 'agentos-scheduled-prompt-form',
  imports: [ReactiveFormsModule, DS_PAGE_KIT],
  templateUrl: './scheduled-prompt-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ScheduledPromptFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly state = inject(ScheduledPromptStateService)
  private readonly agentConfigController = inject(AgentConfigControllerService)
  private readonly memberState = inject(NamespaceMemberStateService)

  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined
  /** True when loaded from /admin/scheduled-prompts — platform scope, no namespaceId in route. */
  protected readonly isPlatformMode = !this.namespaceId

  // ---------------------------------------------------------------------------
  // Form structure
  // ---------------------------------------------------------------------------

  protected readonly form = new FormGroup(
    {
      // Identity
      name: new FormControl<string>('', {
        nonNullable: true,
        validators: [Validators.required],
      }),
      description: new FormControl<string | null>(null),
      agentConfigId: new FormControl<string>('', {
        nonNullable: true,
        validators: [Validators.required],
      }),
      promptContent: new FormControl<string>('', {
        nonNullable: true,
        validators: [Validators.required],
      }),

      // Recurrence
      unit: new FormControl<SchedulerUnit>(SchedulerUnit.WEEK, {
        nonNullable: true,
        validators: [Validators.required],
      }),
      days: new FormControl<DayOfWeek[]>([], { nonNullable: true }),
      interval: new FormControl<number>(1, { nonNullable: true }),
      timeUtc: new FormControl<string>('09:00', {
        nonNullable: true,
        validators: [Validators.required, Validators.pattern(/^([01]\d|2[0-3]):[0-5]\d$/)],
      }),

      // Planning
      startDate: new FormControl<string>('', {
        nonNullable: true,
        validators: [Validators.required],
      }),
      endType: new FormControl<SchedulerEndType>(SchedulerEndType.NEVER, {
        nonNullable: true,
        validators: [Validators.required],
      }),
      endDate: new FormControl<string | null>(null),
      occurrenceCount: new FormControl<number | null>(null),

      // State
      enabled: new FormControl<boolean>(true, { nonNullable: true }),
      worktree: new FormControl<boolean>(false, { nonNullable: true }),
      /** Internal ids of the members the prompt runs for. Empty = every member the agent is deployed to. */
      targetUserIds: new FormControl<string[]>([], { nonNullable: true }),

      // External metadata
      externalMetadataJson: new FormControl<string>('', {
        nonNullable: true,
        validators: [jsonValidator],
      }),

      // Loop agents: search tool, its params and the agent started for each result
      flowConfigurationJson: new FormControl<string>('', {
        nonNullable: true,
        validators: [jsonValidator],
      }),
    },
    {
      validators: [
        endDateRequiredValidator,
        occurrenceCountRequiredValidator,
        daysRequiredForWeekValidator,
        intervalRangeValidator,
      ],
    }
  )

  protected get nameControl() {
    return this.form.controls.name
  }
  protected get descriptionControl() {
    return this.form.controls.description
  }
  protected get agentConfigIdControl() {
    return this.form.controls.agentConfigId
  }
  protected get promptContentControl() {
    return this.form.controls.promptContent
  }
  protected get unitControl() {
    return this.form.controls.unit
  }
  protected get daysControl() {
    return this.form.controls.days
  }
  protected get timeUtcControl() {
    return this.form.controls.timeUtc
  }
  protected get intervalControl() {
    return this.form.controls.interval
  }
  protected get startDateControl() {
    return this.form.controls.startDate
  }
  protected get endTypeControl() {
    return this.form.controls.endType
  }
  protected get endDateControl() {
    return this.form.controls.endDate
  }
  protected get occurrenceCountControl() {
    return this.form.controls.occurrenceCount
  }
  protected get enabledControl() {
    return this.form.controls.enabled
  }
  protected get worktreeControl() {
    return this.form.controls.worktree
  }
  protected get targetUserIdsControl() {
    return this.form.controls.targetUserIds
  }
  protected get externalMetadataJsonControl() {
    return this.form.controls.externalMetadataJson
  }
  protected get flowConfigurationJsonControl() {
    return this.form.controls.flowConfigurationJson
  }

  // ---------------------------------------------------------------------------
  // UI state signals
  // ---------------------------------------------------------------------------

  protected readonly isEditMode = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly isLoading = signal(false)
  protected readonly errorMessage = signal<string | null>(null)

  // Enum references for the template
  protected readonly SchedulerUnit = SchedulerUnit
  protected readonly SchedulerEndType = SchedulerEndType

  protected readonly schedulerUnits: { value: SchedulerUnit; label: string }[] = [
    { value: SchedulerUnit.MINUTE, label: 'Minute(s)' },
    { value: SchedulerUnit.HOUR, label: 'Hour(s)' },
    { value: SchedulerUnit.DAY, label: 'Day(s)' },
    { value: SchedulerUnit.WEEK, label: 'Week(s)' },
    { value: SchedulerUnit.MONTH, label: 'Month(s)' },
  ]

  protected readonly endTypes: { value: SchedulerEndType; label: string }[] = [
    { value: SchedulerEndType.NEVER, label: 'Never' },
    { value: SchedulerEndType.ON_DATE, label: 'On date' },
    { value: SchedulerEndType.OCCURRENCES, label: 'After N occurrences' },
  ]

  protected readonly dayOptions: { value: DayOfWeek; label: string }[] = (
    Object.entries(DAY_OF_WEEK_LABELS) as [DayOfWeek, string][]
  ).map(([value, label]) => ({ value, label }))

  private readonly unitSignal = toSignal(this.unitControl.valueChanges.pipe(startWith(this.unitControl.value)))
  private readonly timeUtcSignal = toSignal(this.timeUtcControl.valueChanges.pipe(startWith(this.timeUtcControl.value)))
  private readonly startDateSignal = toSignal(
    this.startDateControl.valueChanges.pipe(startWith(this.startDateControl.value))
  )
  private readonly endTypeSignal = toSignal(this.endTypeControl.valueChanges.pipe(startWith(this.endTypeControl.value)))

  protected readonly showDayFilter = computed(() => this.unitSignal() === SchedulerUnit.WEEK)
  /** MINUTE, HOUR and DAY repeat every N units; WEEK and MONTH are always every 1. */
  protected readonly showInterval = computed(() => FIXED_PERIOD_UNITS.includes(this.unitSignal() as SchedulerUnit))
  /** Word after the interval field: "minute(s)", "hour(s)" or "day(s)". */
  protected readonly intervalUnitWord = computed(() => {
    switch (this.unitSignal()) {
      case SchedulerUnit.MINUTE:
        return 'minute(s)'
      case SchedulerUnit.HOUR:
        return 'hour(s)'
      default:
        return 'day(s)'
    }
  })
  /** Upper bound of the interval for the selected unit, as accepted by the backend. */
  protected readonly intervalMax = computed(() => INTERVAL_MAX[this.unitSignal() as SchedulerUnit] ?? 1)
  /** MINUTE and HOUR only use the time as the anchor of the first run, on the start date. */
  protected readonly timeHint = computed(() => {
    const unit = this.unitSignal()
    return unit === SchedulerUnit.MINUTE || unit === SchedulerUnit.HOUR
      ? 'Time of the first run on the start date (UTC).'
      : null
  })
  /** The UTC time of the form, in the time zone of the browser: the form asks for UTC, people think local. */
  protected readonly localTimeHint = computed(() =>
    localTimeHint(this.timeUtcSignal() ?? '', this.startDateSignal() ?? '')
  )
  protected readonly showEndDate = computed(() => this.endTypeSignal() === SchedulerEndType.ON_DATE)
  protected readonly showOccurrenceCount = computed(() => this.endTypeSignal() === SchedulerEndType.OCCURRENCES)

  private readonly agentConfigs = signal<AgentConfig[]>([])
  protected readonly availableAgentConfigs = this.agentConfigs.asReadonly()

  private readonly memberList = signal<MemberItem[]>([])
  protected readonly members = this.memberList.asReadonly()

  /** Shape of the flowConfiguration field, shown as a placeholder. */
  protected readonly flowConfigurationPlaceholder = JSON.stringify(
    {
      search: {
        tool: 'searchAgentUsers',
        params: { agentConfigId: '<id of the agent whose users are targeted>' },
      },
      act: { agentName: '<agent started for each result>' },
    },
    null,
    2
  )

  private existingPrompt: ScheduledPrompt | null = null

  // ---------------------------------------------------------------------------
  // Lifecycle
  // ---------------------------------------------------------------------------

  ngOnInit(): void {
    const today = todayIsoDate()
    this.startDateControl.setValue(today)

    const scheduledPromptId = this.route.snapshot.paramMap.get('scheduledPromptId')
    if (scheduledPromptId) {
      this.isEditMode.set(true)
      this.loadPromptAndResources(scheduledPromptId)
    } else {
      // Make the default explicit: the prompt runs on today's weekday unless the user picks other days.
      const todayDay = dayOfWeekFromIsoDate(today)
      if (todayDay) this.daysControl.setValue([todayDay])
      this.loadResources()
    }
  }

  private loadPromptAndResources(id: string): void {
    this.isLoading.set(true)
    forkJoin({
      prompt: this.state.getById(id),
      agentConfigs: this.agentConfigs$(),
      members: this.members$(),
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ prompt, agentConfigs, members }) => {
          this.existingPrompt = prompt
          this.agentConfigs.set(agentConfigs)
          this.memberList.set(members)
          this.hydrateForm(prompt)
          this.isLoading.set(false)
        },
        error: () => {
          this.isLoading.set(false)
          this.navigateBack()
        },
      })
  }

  private loadResources(): void {
    this.agentConfigs$()
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((agentConfigs) => this.agentConfigs.set(agentConfigs))
    this.members$()
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((members) => this.memberList.set(members))
  }

  /** Namespace members for the target picker. Platform prompts have none; a failure just hides the picker. */
  private members$(): Observable<MemberItem[]> {
    if (this.isPlatformMode) return of([] as MemberItem[])
    return this.memberState.listMembers(this.namespaceId!).pipe(catchError(() => of([] as MemberItem[])))
  }

  private agentConfigs$(): Observable<AgentConfig[]> {
    const call$ = this.isPlatformMode
      ? this.agentConfigController.listPlatformAgentsAgentConfig()
      : this.agentConfigController.listByParentAgentConfig(this.namespaceId!)
    return call$.pipe(catchError(() => of([] as AgentConfig[])))
  }

  private hydrateForm(def: ScheduledPrompt): void {
    this.nameControl.setValue(def.name)
    this.descriptionControl.setValue(def.description ?? null)
    this.agentConfigIdControl.setValue(def.agentConfigId)
    this.promptContentControl.setValue(def.promptContent)
    this.unitControl.setValue(def.recurrence.unit)
    this.daysControl.setValue(def.recurrence.days ?? [])
    if (def.recurrence.unit === SchedulerUnit.WEEK && this.daysControl.value.length === 0) {
      // Legacy weekly prompt saved without days: the scheduler fires on the start date's weekday.
      const startDay = dayOfWeekFromIsoDate(def.planning.startDate)
      if (startDay) this.daysControl.setValue([startDay])
    }
    this.timeUtcControl.setValue(def.recurrence.timeUtc)
    this.intervalControl.setValue(def.recurrence.interval ?? 1)
    this.startDateControl.setValue(def.planning.startDate)
    this.endTypeControl.setValue(def.planning.endType)
    this.endDateControl.setValue(def.planning.endDate ?? null)
    this.occurrenceCountControl.setValue(def.planning.maxOccurrenceCount ?? null)
    this.enabledControl.setValue(def.enabled)
    this.worktreeControl.setValue(def.worktree ?? false)
    this.targetUserIdsControl.setValue(def.targetUserIds ?? [])
    this.externalMetadataJsonControl.setValue(def.externalMetadata ? JSON.stringify(def.externalMetadata, null, 2) : '')
    this.flowConfigurationJsonControl.setValue(
      def.flowConfiguration ? JSON.stringify(def.flowConfiguration, null, 2) : ''
    )
  }

  // ---------------------------------------------------------------------------
  // Day-of-week checkbox helpers
  // ---------------------------------------------------------------------------

  protected isDaySelected(day: DayOfWeek): boolean {
    return this.daysControl.value.includes(day)
  }

  protected toggleDay(day: DayOfWeek): void {
    const current = this.daysControl.value
    const next = current.includes(day) ? current.filter((d) => d !== day) : [...current, day]
    this.daysControl.setValue(next)
  }

  // ---------------------------------------------------------------------------
  // Target member checkbox helpers
  // ---------------------------------------------------------------------------

  protected isMemberSelected(id: string): boolean {
    return this.targetUserIdsControl.value.includes(id)
  }

  protected toggleMember(id: string): void {
    const current = this.targetUserIdsControl.value
    const next = current.includes(id) ? current.filter((i) => i !== id) : [...current, id]
    this.targetUserIdsControl.setValue(next)
  }

  protected memberLabel(member: MemberItem): string {
    const fullName = `${member.firstname ?? ''} ${member.lastname ?? ''}`.trim()
    return fullName || member.email
  }

  /** Selected ids that are not in the member list (member removed, or list unavailable): kept visible so they can be unchecked. */
  protected unknownSelectedIds(): string[] {
    const known = new Set(this.memberList().map((m) => m.id))
    return this.targetUserIdsControl.value.filter((id) => !known.has(id))
  }

  protected resolveAgentConfigName(id: string): string {
    return this.agentConfigs().find((c) => c.id === id)?.name ?? id
  }

  // ---------------------------------------------------------------------------
  // Submit / Cancel
  // ---------------------------------------------------------------------------

  protected submit(): void {
    if (this.form.invalid || this.isSubmitting()) return
    this.isSubmitting.set(true)
    this.errorMessage.set(null)

    const isEdit = this.isEditMode() && !!this.existingPrompt?.id
    const endType = this.endTypeControl.value

    const payload: ScheduledPrompt = {
      ...(this.existingPrompt ?? {}),
      namespaceId: this.namespaceId ?? null,
      name: this.nameControl.value.trim(),
      description: this.descriptionControl.value?.trim() || undefined,
      agentConfigId: isEdit ? this.existingPrompt!.agentConfigId : this.agentConfigIdControl.value,
      promptContent: this.promptContentControl.value.trim(),
      recurrence: {
        unit: this.unitControl.value,
        days: this.unitControl.value === SchedulerUnit.WEEK ? this.daysControl.value : [],
        interval: this.showInterval() ? this.intervalControl.value : 1,
        timeUtc: this.timeUtcControl.value,
      },
      planning: {
        startDate: this.startDateControl.value,
        endType,
        endDate: endType === SchedulerEndType.ON_DATE ? (this.endDateControl.value ?? undefined) : undefined,
        maxOccurrenceCount:
          endType === SchedulerEndType.OCCURRENCES ? (this.occurrenceCountControl.value ?? undefined) : undefined,
      },
      enabled: this.enabledControl.value,
      // Platform-scope prompts never run per user: the option means nothing there.
      worktree: this.isPlatformMode ? false : this.worktreeControl.value,
      // Empty = every eligible member. The backend refuses a selection on a platform prompt (422).
      targetUserIds: this.isPlatformMode ? [] : this.targetUserIdsControl.value,
      removed: this.existingPrompt?.removed ?? false,
      externalMetadata: (() => {
        const raw = this.externalMetadataJsonControl.value.trim()
        return raw ? JSON.parse(raw) : null
      })(),
      // PUT replaces the field: an empty field clears it. The backend refuses it (422) on a non-LOOP agent.
      flowConfiguration: (() => {
        const raw = this.flowConfigurationJsonControl.value.trim()
        return raw ? JSON.parse(raw) : null
      })(),
    }

    const call$ = isEdit ? this.state.update(this.existingPrompt!.id!, payload) : this.state.create(payload)

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.navigateBack(),
      error: (err: HttpErrorResponse) => {
        this.isSubmitting.set(false)
        if (err.status === 409) {
          this.errorMessage.set(`A scheduled prompt named "${payload.name}" already exists in this scope.`)
        } else if (err.status === 400 || err.status === 422) {
          this.errorMessage.set(err.error?.message ?? 'Invalid scheduled prompt data.')
        } else {
          this.errorMessage.set('An unexpected error occurred. Please try again.')
        }
      },
    })
  }

  protected cancel(): void {
    this.navigateBack()
  }

  private navigateBack(): void {
    if (this.isPlatformMode) {
      this.router.navigate(['/agentos', 'admin', 'scheduled-prompts'])
    } else {
      this.router.navigate(['/agentos', this.namespaceId, 'scheduled-prompts'])
    }
  }
}

// ---------------------------------------------------------------------------
// Cross-field validators
// ---------------------------------------------------------------------------

function endDateRequiredValidator(group: AbstractControl): ValidationErrors | null {
  const endType = group.get('endType')?.value as SchedulerEndType | undefined
  const endDate = group.get('endDate')?.value as string | null | undefined
  if (endType === SchedulerEndType.ON_DATE && !endDate) {
    return { endDateRequired: true }
  }
  return null
}

function occurrenceCountRequiredValidator(group: AbstractControl): ValidationErrors | null {
  const endType = group.get('endType')?.value as SchedulerEndType | undefined
  const count = group.get('occurrenceCount')?.value as number | null | undefined
  if (endType === SchedulerEndType.OCCURRENCES && (count === null || count === undefined || count < 1)) {
    return { occurrenceCountRequired: true }
  }
  return null
}

function daysRequiredForWeekValidator(group: AbstractControl): ValidationErrors | null {
  const unit = group.get('unit')?.value as SchedulerUnit | undefined
  const days = group.get('days')?.value as DayOfWeek[] | null | undefined
  if (unit === SchedulerUnit.WEEK && (!days || days.length === 0)) {
    return { daysRequired: true }
  }
  return null
}

/** Units that repeat every N units, anchored on the start date and the time. */
const FIXED_PERIOD_UNITS: SchedulerUnit[] = [SchedulerUnit.MINUTE, SchedulerUnit.HOUR, SchedulerUnit.DAY]

/** Largest interval the backend accepts per unit (the smallest is 1). */
const INTERVAL_MAX: Partial<Record<SchedulerUnit, number>> = {
  [SchedulerUnit.MINUTE]: 59,
  [SchedulerUnit.HOUR]: 23,
  [SchedulerUnit.DAY]: 31,
}

function intervalRangeValidator(group: AbstractControl): ValidationErrors | null {
  const unit = group.get('unit')?.value as SchedulerUnit | undefined
  const interval = group.get('interval')?.value as number | null | undefined
  const max = unit ? INTERVAL_MAX[unit] : undefined
  if (max !== undefined && (!Number.isInteger(interval) || (interval as number) < 1 || (interval as number) > max)) {
    return { intervalOutOfRange: true }
  }
  return null
}

function jsonValidator(control: AbstractControl): ValidationErrors | null {
  const value = (control.value as string)?.trim()
  if (!value) return null
  try {
    JSON.parse(value)
    return null
  } catch {
    return { invalidJson: true }
  }
}

const DAYS_BY_UTC_INDEX: DayOfWeek[] = [
  DayOfWeek.SUNDAY,
  DayOfWeek.MONDAY,
  DayOfWeek.TUESDAY,
  DayOfWeek.WEDNESDAY,
  DayOfWeek.THURSDAY,
  DayOfWeek.FRIDAY,
  DayOfWeek.SATURDAY,
]

/** Weekday of a `YYYY-MM-DD` date, parsed as UTC to avoid timezone drift. `null` when empty or invalid. */
export function dayOfWeekFromIsoDate(iso: string): DayOfWeek | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(iso ?? '')) return null
  const time = new Date(`${iso}T00:00:00Z`).getTime()
  if (Number.isNaN(time)) return null
  return DAYS_BY_UTC_INDEX[new Date(time).getUTCDay()] ?? null
}

function todayIsoDate(): string {
  const d = new Date()
  const y = d.getFullYear()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${y}-${m}-${day}`
}
