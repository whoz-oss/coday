import { ChangeDetectionStrategy, Component, computed, inject, input, OnInit, signal } from '@angular/core'
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms'
import { Router, RouterLink } from '@angular/router'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { MODE_LABELS } from '../../core/labels'
import { NamespaceStore } from '../../core/namespace'
import { DayOfWeek, LogSource, Watch, WatchInput, WatchMode } from '../../core/models'

const DAYS: { value: DayOfWeek; label: string }[] = [
  { value: 'MONDAY', label: 'Mon' },
  { value: 'TUESDAY', label: 'Tue' },
  { value: 'WEDNESDAY', label: 'Wed' },
  { value: 'THURSDAY', label: 'Thu' },
  { value: 'FRIDAY', label: 'Fri' },
  { value: 'SATURDAY', label: 'Sat' },
  { value: 'SUNDAY', label: 'Sun' },
]

const INTERVALS = [5, 10, 15, 30, 60, 120, 240, 720, 1440]

/** One item per line or comma separated → trimmed, non-empty list. */
export function splitList(text: string | null | undefined, separator: RegExp = /[\n,]/): string[] {
  return (text ?? '')
    .split(separator)
    .map((s) => s.trim())
    .filter((s) => s.length > 0)
}

/** Create (no id) or edit (route :id) a watch. */
@Component({
  selector: 'dc-watch-form',
  imports: [ReactiveFormsModule, RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="head">
      <h1>{{ id() ? 'Edit watch' : 'New watch' }}</h1>
      <div class="actions">
        <a class="btn" [routerLink]="id() ? ['/watches', id()] : ['/watches']">Cancel</a>
      </div>
    </div>

    @if (error()) {
      <div class="alert">{{ error() }}</div>
    }

    <form class="stack" [formGroup]="form" (ngSubmit)="save()">
      <section class="card stack">
        <h2>Dashboard Datadog</h2>
        <label class="field">
          Dashboard URL or id
          <div class="row nowrap">
            <input formControlName="dashboard" placeholder="https://app.datadoghq.eu/dashboard/abc-def-ghi/…" />
            <button type="button" class="btn" (click)="inspect()" [disabled]="inspecting() || !form.value.dashboard">
              {{ inspecting() ? 'Reading…' : 'Inspect' }}
            </button>
          </div>
          <small>Each log widget of the dashboard becomes a source. Other widgets are ignored.</small>
        </label>

        @if (dashboardTitle()) {
          <div class="row">
            <b>{{ dashboardTitle() }}</b>
            @if (dashboardUrl()) {
              <a [href]="dashboardUrl()" target="_blank" rel="noopener">open in Datadog ↗</a>
            }
          </div>
        }
        @if (sources().length > 0) {
          <div class="sources">
            @for (s of sources(); track s.id) {
              <label class="source">
                <input type="checkbox" [checked]="selected().has(s.id)" (change)="toggleSource(s.id)" />
                <span>
                  <b>{{ s.title }}</b>
                  <code>{{ s.query || '*' }}</code>
                </span>
              </label>
            }
          </div>
          @if (selected().size === 0) {
            <small class="bad">Select at least one source.</small>
          }
        }
        @if (ignored().length > 0) {
          <small class="muted">Ignored widgets (no log query): {{ ignored().join(', ') }}</small>
        }
      </section>

      <section class="card stack">
        <h2>Identity</h2>
        <div class="cols">
          <label class="field">
            Name
            <input formControlName="name" placeholder="API prod – errors" />
          </label>
          <label class="field">
            Namespace AgentOS
            <input formControlName="namespaceId" placeholder="Namespace id (UUID)" />
            <small>
              Namespace of the ScheduledPrompt, the factory workflows and the Datadog / Jira
              <a routerLink="/connections">connections</a>. Set it before Inspect.
            </small>
          </label>
          <label class="field">
            Agent (optional)
            <input formControlName="agentConfigId" placeholder="default: DURABLE_AGENTOS_AGENT_CONFIG_ID" />
          </label>
        </div>
      </section>

      <section class="card stack">
        <h2>Sweep timing</h2>
        <div class="cols">
          <label class="field">
            Sweep every
            <select formControlName="everyMinutes">
              @for (m of intervals; track m) {
                <option [ngValue]="m">{{ intervalLabel(m) }}</option>
              }
            </select>
            <small>Slots aligned on 00:00 UTC. One sweep per slot.</small>
          </label>
          <div class="field">
            Days
            <div class="row">
              @for (d of days; track d.value) {
                <label class="day" [class.on]="dayOn(d.value)">
                  <input type="checkbox" [checked]="dayOn(d.value)" (change)="toggleDay(d.value)" />
                  {{ d.label }}
                </label>
              }
            </div>
            <small>No day selected = every day.</small>
          </div>
        </div>
      </section>

      <section class="card stack">
        <h2>Rules (deterministic filter, before any judge call)</h2>
        <div class="cols">
          <label class="field">
            Minimum occurrences per slot
            <input type="number" min="1" formControlName="minOccurrences" />
          </label>
          <label class="field">
            Judge criticality threshold (0–1)
            <input type="number" min="0" max="1" step="0.05" formControlName="criticalScore" />
          </label>
          <label class="field">
            Log statuses kept
            <input formControlName="statuses" placeholder="error, critical" />
          </label>
          <label class="field">
            Always-critical services
            <input formControlName="criticalServices" placeholder="payment-api, auth" />
          </label>
        </div>
        <label class="field">
          Ignored patterns (one regular expression per line)
          <textarea rows="3" formControlName="ignorePatterns" placeholder="Broken pipe&#10;^healthcheck"></textarea>
        </label>
      </section>

      <section class="card stack">
        <h2>Actions on critical incidents</h2>
        <div class="modes">
          @for (m of modes; track m) {
            <label class="mode" [class.on]="form.value.mode === m">
              <input type="radio" formControlName="mode" [value]="m" />
              {{ modeLabels[m] }}
            </label>
          }
        </div>
        <div class="cols">
          <label class="field">
            Slack channel
            <input formControlName="slackChannel" placeholder="#alerts-prod" />
          </label>
          @if (form.value.mode !== 'ALERT') {
            <label class="field">
              Jira project
              <input formControlName="jiraProjectKey" placeholder="PROJ" />
            </label>
          }
          @if (form.value.mode === 'FIX') {
            <label class="field">
              Factory workflow type
              <input formControlName="workflowType" />
            </label>
            <label class="field">
              Max workflows per sweep
              <input type="number" min="0" formControlName="maxWorkflowsPerSweep" />
            </label>
            <label class="field">
              Max workflows per day
              <input type="number" min="0" formControlName="maxWorkflowsPerDay" />
            </label>
          }
          <label class="field">
            Storm threshold
            <input type="number" min="1" formControlName="stormThreshold" />
            <small>Above N new incidents in one sweep: a single alert, no action.</small>
          </label>
        </div>
      </section>

      <div class="row">
        <button class="btn primary" type="submit" [disabled]="!canSave()">
          {{ saving() ? 'Saving…' : id() ? 'Save' : 'Create (paused)' }}
        </button>
        @if (!id()) {
          <span class="muted">The watch is created paused; Start creates its AgentOS ScheduledPrompt.</span>
        }
      </div>
    </form>
  `,
  styles: `
    .cols {
      align-items: start;
      display: grid;
      gap: 16px;
      grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
    }
    .nowrap {
      flex-wrap: nowrap;
    }
    .sources {
      display: grid;
      gap: 6px;
    }
    .source {
      display: flex;
      gap: 10px;
      align-items: flex-start;
      padding: 8px 10px;
      border: 1px solid var(--border);
      border-radius: 6px;
      cursor: pointer;
    }
    .source span {
      display: grid;
      gap: 2px;
      min-width: 0;
    }
    .source code {
      color: var(--muted);
      overflow-wrap: anywhere;
    }
    .day,
    .mode {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 4px 10px;
      border: 1px solid var(--border);
      border-radius: 6px;
      cursor: pointer;
      font-weight: 500;
    }
    .day.on,
    .mode.on {
      border-color: var(--accent);
      background: var(--info-bg);
    }
    .modes {
      display: flex;
      gap: 8px;
      flex-wrap: wrap;
    }
    .bad {
      color: var(--bad);
    }
  `,
})
export class WatchFormComponent implements OnInit {
  /** Route parameter, absent on /watches/new. */
  readonly id = input<string>()

  private readonly api = inject(DurableApiService)
  private readonly router = inject(Router)
  private readonly fb = inject(FormBuilder)

  protected readonly days = DAYS
  protected intervals = INTERVALS
  protected readonly modes: WatchMode[] = ['ALERT', 'TICKET', 'FIX']
  protected readonly modeLabels = MODE_LABELS

  protected readonly form = this.fb.nonNullable.group({
    dashboard: ['', Validators.required],
    name: ['', Validators.required],
    namespaceId: [inject(NamespaceStore).namespaceId() || 'default', Validators.required],
    agentConfigId: [''],
    everyMinutes: [15],
    minOccurrences: [5, [Validators.required, Validators.min(1)]],
    criticalScore: [0.7, [Validators.required, Validators.min(0), Validators.max(1)]],
    statuses: ['error, critical, alert, emergency'],
    criticalServices: [''],
    ignorePatterns: [''],
    mode: ['ALERT' as WatchMode],
    slackChannel: [''],
    jiraProjectKey: [''],
    workflowType: ['bug-fix'],
    maxWorkflowsPerSweep: [2],
    maxWorkflowsPerDay: [5],
    stormThreshold: [10],
  })

  protected readonly sources = signal<LogSource[]>([])
  protected readonly selected = signal<Set<string>>(new Set())
  protected readonly ignored = signal<string[]>([])
  protected readonly dashboardTitle = signal<string | null>(null)
  protected readonly dashboardUrl = signal<string | null>(null)
  protected readonly selectedDays = signal<Set<DayOfWeek>>(new Set())
  protected readonly inspecting = signal(false)
  protected readonly saving = signal(false)
  protected readonly error = signal<string | null>(null)
  private readonly formValid = signal(false)

  protected readonly canSave = computed(
    () => this.formValid() && !this.saving() && this.sources().length > 0 && this.selected().size > 0
  )

  constructor() {
    this.form.statusChanges.subscribe(() => this.formValid.set(this.form.valid))
    // Another dashboard means other sources: they must be read again with "Inspect".
    this.form.controls.dashboard.valueChanges.subscribe(() => {
      this.sources.set([])
      this.selected.set(new Set())
      this.ignored.set([])
      this.dashboardTitle.set(null)
      this.dashboardUrl.set(null)
    })
  }

  ngOnInit(): void {
    const id = this.id()
    if (!id) return
    this.api.watch(id).subscribe({
      next: (summary) => this.fill(summary.watch),
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected inspect(): void {
    this.inspecting.set(true)
    this.error.set(null)
    this.api.inspect(this.form.getRawValue().dashboard, this.form.getRawValue().namespaceId.trim()).subscribe({
      next: (inspection) => {
        this.inspecting.set(false)
        this.sources.set(inspection.sources)
        this.selected.set(new Set(inspection.sources.map((s) => s.id)))
        this.ignored.set(inspection.ignoredWidgets)
        this.dashboardTitle.set(inspection.title)
        this.dashboardUrl.set(inspection.url ?? null)
        if (!this.form.getRawValue().name) this.form.patchValue({ name: inspection.title })
        if (inspection.sources.length === 0) this.error.set('This dashboard has no log widget.')
      },
      error: (e) => {
        this.inspecting.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected toggleSource(id: string): void {
    this.selected.update((set) => toggled(set, id))
  }

  protected dayOn(day: DayOfWeek): boolean {
    return this.selectedDays().has(day)
  }

  protected toggleDay(day: DayOfWeek): void {
    this.selectedDays.update((set) => toggled(set, day))
  }

  protected intervalLabel(minutes: number): string {
    if (minutes < 60) return `${minutes} minutes`
    if (minutes === 60) return '1 hour'
    if (minutes < 1440) return `${minutes / 60} hours`
    return '24 hours'
  }

  protected save(): void {
    if (!this.canSave()) return
    this.saving.set(true)
    this.error.set(null)
    const id = this.id()
    const call = id ? this.api.update(id, this.toInput()) : this.api.create(this.toInput())
    call.subscribe({
      next: (watch) => this.router.navigate(['/watches', watch.id]),
      error: (e) => {
        this.saving.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  private fill(watch: Watch): void {
    this.form.patchValue({
      dashboard: watch.dashboard.url ?? watch.dashboard.dashboardId,
      name: watch.name,
      namespaceId: watch.namespaceId,
      agentConfigId: watch.agentConfigId ?? '',
      everyMinutes: watch.schedule.everyMinutes,
      minOccurrences: watch.rules.minOccurrences,
      criticalScore: watch.rules.criticalScore,
      statuses: watch.rules.statuses.join(', '),
      criticalServices: watch.rules.criticalServices.join(', '),
      ignorePatterns: watch.rules.ignorePatterns.join('\n'),
      mode: watch.actions.mode,
      slackChannel: watch.actions.slackChannel ?? '',
      jiraProjectKey: watch.actions.jiraProjectKey ?? '',
      workflowType: watch.actions.workflowType,
      maxWorkflowsPerSweep: watch.actions.maxWorkflowsPerSweep,
      maxWorkflowsPerDay: watch.actions.maxWorkflowsPerDay,
      stormThreshold: watch.actions.stormThreshold,
    })
    if (!INTERVALS.includes(watch.schedule.everyMinutes)) {
      this.intervals = [...INTERVALS, watch.schedule.everyMinutes].sort((a, b) => a - b)
    }
    this.sources.set(watch.sources)
    this.selected.set(new Set(watch.sources.filter((s) => s.enabled).map((s) => s.id)))
    this.dashboardTitle.set(watch.dashboard.title ?? watch.dashboard.dashboardId)
    this.dashboardUrl.set(watch.dashboard.url ?? null)
    this.selectedDays.set(new Set(watch.schedule.days))
  }

  private toInput(): WatchInput {
    const v = this.form.getRawValue()
    const blankToUndefined = (s: string): string | undefined => (s.trim() ? s.trim() : undefined)
    return {
      name: v.name.trim(),
      namespaceId: v.namespaceId.trim(),
      dashboard: v.dashboard.trim(),
      sourceIds: [...this.selected()],
      agentConfigId: blankToUndefined(v.agentConfigId),
      schedule: { everyMinutes: Number(v.everyMinutes), days: DAYS.map((d) => d.value).filter((d) => this.dayOn(d)) },
      rules: {
        minOccurrences: Number(v.minOccurrences),
        criticalScore: Number(v.criticalScore),
        statuses: splitList(v.statuses).map((s) => s.toLowerCase()),
        criticalServices: splitList(v.criticalServices),
        ignorePatterns: splitList(v.ignorePatterns, /\n/),
      },
      actions: {
        mode: v.mode,
        slackChannel: blankToUndefined(v.slackChannel),
        jiraProjectKey: blankToUndefined(v.jiraProjectKey),
        workflowType: v.workflowType.trim() || 'bug-fix',
        maxWorkflowsPerSweep: Number(v.maxWorkflowsPerSweep),
        maxWorkflowsPerDay: Number(v.maxWorkflowsPerDay),
        stormThreshold: Number(v.stormThreshold),
      },
    }
  }
}

function toggled<T>(set: Set<T>, value: T): Set<T> {
  const next = new Set(set)
  if (next.has(value)) next.delete(value)
  else next.add(value)
  return next
}
