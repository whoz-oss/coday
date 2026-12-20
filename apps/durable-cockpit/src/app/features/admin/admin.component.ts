import { SlicePipe } from '@angular/common'
import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core'
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop'
import { FormBuilder, ReactiveFormsModule } from '@angular/forms'
import { RouterLink } from '@angular/router'
import {
  BlueprintDirective,
  EmptyStateComponent,
  SectionHeaderComponent,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { debounceTime, distinctUntilChanged, of, switchMap } from 'rxjs'
import { changedFromDefaults, changedSummary, INTEGRATION_KEYS, LIMIT_KEYS } from '../../core/admin-settings'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { unlisted } from '../../core/lists'
import {
  AdminEnvironmentView,
  AdminSettingsView,
  AgentOption,
  DurableSettings,
  JudgeOperation,
  NamespaceOption,
} from '../../core/models'
import { statusClass } from '../../shared/pills'

/** What the form edits: the settings without their server-side timestamp. */
export type SettingsDraft = Omit<DurableSettings, 'updatedAt'>

/** Wait after the supervisor namespace changed (typed or picked) before listing its agents. */
const AGENTS_DEBOUNCE_MS = 300

/** The numeric settings the service refuses below 1, with the label the message names them by. */
const QUOTAS: { key: keyof SettingsDraft; label: string }[] = [
  { key: 'jiraMaxResults', label: 'Jira max results' },
  { key: 'judgeMaxCallsPerSweep', label: 'Judge max calls per check' },
  { key: 'diagnosisMaxStartsPerSweep', label: 'Diagnosis max starts per check' },
  { key: 'diagnosisMaxInFlight', label: 'Diagnosis max in flight' },
  { key: 'diagnosisMaxPerDay', label: 'Diagnosis max per day' },
]

/** A copy with every text trimmed: what is sent, and what "changed" is measured on. */
export function trimmed(value: SettingsDraft): SettingsDraft {
  return Object.fromEntries(
    Object.entries(value).map(([key, v]) => [key, typeof v === 'string' ? v.trim() : v])
  ) as unknown as SettingsDraft
}

/** The editable part of the settings: the timestamp is the service's, never sent back as an edit. */
export function draftOf(settings: DurableSettings): SettingsDraft {
  const draft: DurableSettings = { ...settings }
  delete draft.updatedAt
  return draft
}

/** The agent name a field stores when the list of the namespace does not offer it (renamed, other namespace...): kept so it is never lost. */
function unlistedName(value: string, agents: AgentOption[]): string | null {
  const name = value.trim()
  return name && !agents.some((a) => a.name === name) ? name : null
}

/**
 * Runtime settings of durable-service: which AgentOS integrations it uses, which agents play which role, and the quotas.
 * Nothing secret lives here: credentials stay in the AgentOS Auth Settings, this page only names the integrations.
 */
@Component({
  selector: 'dc-admin',
  imports: [
    ReactiveFormsModule,
    RouterLink,
    SlicePipe,
    SectionHeaderComponent,
    EmptyStateComponent,
    SpinnerComponent,
    BlueprintDirective,
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <ds-section-header
      class="section"
      title="Admin"
      description="Which agents play which role, and the judge. Integration names and limits rarely change: they are folded. Applied as soon as you save."
    />

    @if (loadError()) {
      <div class="alert" role="alert">{{ loadError() }}</div>
    }

    @if (ready()) {
      <form class="stack" [formGroup]="form" (ngSubmit)="save()">
        <section class="card stack">
          <h2>Roles</h2>
          <div class="cols">
            <div class="field">
              <label for="admin-namespace">Supervisor &amp; system namespace</label>
              @if (namespaces().length > 0) {
                <select id="admin-namespace" class="input" formControlName="supervisorNamespaceId">
                  <option value="">Inherit the watch namespace</option>
                  @for (ns of namespaces(); track ns.id) {
                    <option [value]="ns.id">{{ ns.name }}</option>
                  }
                  @if (unlistedNamespace(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input
                  id="admin-namespace"
                  class="input"
                  formControlName="supervisorNamespaceId"
                  placeholder="Namespace id (empty = inherit the watch namespace)"
                />
              }
              <small>
                Namespace of the supervisor case and of the system agents. Picking one lists its agents below.
              </small>
            </div>
            <div class="field">
              <label for="admin-scheduler">Scheduler agent (Durablay)</label>
              @if (agents().length > 0) {
                <select id="admin-scheduler" class="input" formControlName="schedulerAgentConfigId">
                  <option value="">Auto-discover by name (Durablay)</option>
                  @for (a of agents(); track a.id) {
                    <option [value]="a.id">{{ a.name }}</option>
                  }
                  @if (unlistedScheduler(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input
                  id="admin-scheduler"
                  class="input"
                  formControlName="schedulerAgentConfigId"
                  placeholder="Agent config id (empty = auto-discover Durablay)"
                />
              }
              <small>
                The <code>LOOP</code> agent that triggers the <code>ScheduledPrompt</code> checks. Empty: found by the
                name <code>Durablay</code>. A watch may still choose its own.
              </small>
            </div>
            <div class="field">
              <label for="admin-supervisor">Supervisor agent</label>
              @if (agents().length > 0) {
                <select id="admin-supervisor" class="input" formControlName="supervisorAgent">
                  <option value="">Service default (Supervisor)</option>
                  @for (a of agents(); track a.id) {
                    <option [value]="a.name">{{ a.name }}</option>
                  }
                  @if (unlistedSupervisor(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input id="admin-supervisor" class="input" formControlName="supervisorAgent" placeholder="Supervisor" />
              }
              <small>Name of the agent behind the Agent drawer of the cockpit (sequencing of the Factory runs).</small>
            </div>
            <div class="field">
              <label for="admin-architect">Default architect agent</label>
              @if (agents().length > 0) {
                <select id="admin-architect" class="input" formControlName="defaultArchitectAgent">
                  <option value="">Service default (Architect)</option>
                  @for (a of agents(); track a.id) {
                    <option [value]="a.name">{{ a.name }}</option>
                  }
                  @if (unlistedArchitect(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input
                  id="admin-architect"
                  class="input"
                  formControlName="defaultArchitectAgent"
                  placeholder="Architect"
                />
              }
              <small>Diagnoses a failed Factory execution when the watch does not name its own architect.</small>
            </div>
          </div>
          @if (!agentsNamespace()) {
            <small class="hint">Pick a namespace to choose the agents from a list instead of typing them.</small>
          } @else if (agents().length === 0) {
            <small class="hint">
              No agent listed for this namespace (AgentOS unreachable, or none stored): the fields stay text inputs.
            </small>
          }
        </section>

        <section class="card stack">
          <h2>Judge</h2>
          <div class="cols">
            <label class="field">
              Model
              <input class="input" formControlName="judgeModel" placeholder="typesafe/jev-1.14.0" />
            </label>
          </div>
          <small class="hint">The jev model that triages logs, tickets and feedback messages.</small>
        </section>

        <details class="card stack fold" [open]="integrationsChanged().length > 0">
          <summary>
            <b>Integration names</b>
            <span class="muted">{{ integrationsSummary() }}</span>
          </summary>
          <small class="hint">
            Names of the integrations installed in AgentOS: change them only if yours are named otherwise. No secret is
            stored here (see <a routerLink="/connections">Connections</a>).
          </small>
          <h3>Judge</h3>
          <div class="cols">
            <label class="field">
              Integration
              <input class="input" formControlName="judgeIntegration" placeholder="JEV" />
            </label>
            <label class="field">
              Operation
              <select class="input" formControlName="judgeOperation">
                @for (op of judgeOperations; track op.value) {
                  <option [value]="op.value">{{ op.label }}</option>
                }
              </select>
            </label>
          </div>
          <h3>Jira (HTTP_API, REST v3)</h3>
          <div class="cols">
            <label class="field">
              Integration
              <input class="input" formControlName="jiraIntegration" placeholder="ATLASSIAN_JIRA" />
            </label>
            <label class="field">
              Site URL (optional)
              <input class="input" formControlName="jiraSiteUrl" placeholder="https://whoz.atlassian.net" />
              <small>Base of the <code>browse</code> links of a watch written as a raw JQL.</small>
            </label>
            <label class="field">
              Issue type of created tickets
              <input class="input" formControlName="jiraIssueType" placeholder="Bug" />
            </label>
            <label class="field">
              Max results per search
              <input class="input" type="number" min="1" step="1" formControlName="jiraMaxResults" />
            </label>
          </div>

          <h3>Datadog</h3>
          <div class="cols">
            <label class="field">
              Integration
              <input class="input" formControlName="datadogIntegration" placeholder="DATADOG" />
            </label>
            <label class="field">
              Default site
              <input class="input" formControlName="datadogDefaultSite" placeholder="datadoghq.eu" />
              <small>A host, without scheme: used when a pasted dashboard does not carry its own.</small>
            </label>
          </div>

          <h3>Slack</h3>
          <div class="cols">
            <label class="field">
              Integration
              <input class="input" formControlName="slackIntegration" placeholder="SLACK" />
            </label>
            <label class="field">
              Tool
              <input class="input" formControlName="slackTool" placeholder="postMessage" />
            </label>
          </div>

          <h3>GitHub</h3>
          <div class="cols">
            <label class="field">
              Integration
              <input class="input" formControlName="githubIntegration" placeholder="GITHUB" />
            </label>
            <label class="field">
              Web hosts
              <input class="input" formControlName="githubWebHosts" placeholder="github.com" />
              <small>Comma-separated hosts whose pasted URLs are recognised as GitHub.</small>
            </label>
          </div>

          <h3>Factory</h3>
          <div class="cols">
            <label class="field">
              Workstream integration
              <input class="input" formControlName="factoryIntegration" placeholder="FACTORY_WORKSTREAM" />
            </label>
            <label class="field">
              Authoring integration
              <input class="input" formControlName="factoryAuthoringIntegration" placeholder="FACTORY_AUTHORING" />
            </label>
          </div>
          @if (defaults()) {
            <div class="row">
              <button
                type="button"
                class="btn btn-secondary"
                (click)="resetGroup('integrations')"
                [disabled]="integrationsChanged().length === 0"
              >
                Back to the service defaults
              </button>
            </div>
          }
        </details>

        <details class="card stack fold" [open]="limitsChanged().length > 0">
          <summary>
            <b>Limits</b>
            <span class="muted">{{ limitsSummary() }}</span>
          </summary>
          <label class="field">
            Workflow types allowed in conversational steering
            <input class="input" formControlName="agentWorkflowTypes" placeholder="bug-fix,accessibility-ticket" />
            <small>Comma-separated. The Agent drawer can only start these Factory workflow types.</small>
          </label>
          <div class="cols">
            <label class="field">
              Max calls per check
              <input class="input" type="number" min="1" step="1" formControlName="judgeMaxCallsPerSweep" />
              <small>Upper bound of judge calls (and of their cost) in one check.</small>
            </label>
          </div>
          <h3>Factory failure diagnosis</h3>
          <div class="cols">
            <label class="field">
              Max starts per check
              <input class="input" type="number" min="1" step="1" formControlName="diagnosisMaxStartsPerSweep" />
            </label>
            <label class="field">
              Max in flight
              <input class="input" type="number" min="1" step="1" formControlName="diagnosisMaxInFlight" />
            </label>
            <label class="field">
              Max per day
              <input class="input" type="number" min="1" step="1" formControlName="diagnosisMaxPerDay" />
            </label>
          </div>
          <small class="hint"
            >Bounds of the architect analyses started for failed Factory executions. Each is at least 1.</small
          >
          @if (defaults()) {
            <div class="row">
              <button
                type="button"
                class="btn btn-secondary"
                (click)="resetGroup('limits')"
                [disabled]="limitsChanged().length === 0"
              >
                Back to the service defaults
              </button>
            </div>
          }
        </details>
        <div class="savebar" role="group" aria-label="Save the settings">
          <button class="btn btn-primary" type="submit" [disabled]="!canSave()">
            {{ saving() ? 'Saving…' : 'Save settings' }}
          </button>
          <button type="button" class="btn btn-secondary" (click)="load()" [disabled]="loading() || saving()">
            {{ changed() ? 'Discard changes' : 'Reload' }}
          </button>
          @if (quotaProblem(); as problem) {
            <small class="bad" role="alert">{{ problem }}</small>
          }
          @if (saveError(); as message) {
            <span class="alert inline" role="alert">{{ message }}</span>
          } @else if (saved()) {
            <span [class]="status('ok')" role="status">Settings saved</span>
          } @else if (changed()) {
            <small class="hint">Unsaved changes</small>
          }
          @if (updatedAt(); as at) {
            <small class="hint push">Last saved {{ at | slice: 0 : 16 }} UTC</small>
          }
        </div>
      </form>
    } @else if (loading()) {
      <div class="empty"><ds-spinner size="lg" label="Loading the settings" /></div>
    } @else if (loadError()) {
      <div class="card stack">
        <ds-empty-state icon="settings" title="Settings unavailable" hint="The service did not answer the settings." />
        <div class="row">
          <button type="button" class="btn btn-secondary" (click)="load()">Retry</button>
        </div>
      </div>
    }

    @if (environment(); as env) {
      <details class="card-blueprint stack env" dsBlueprint>
        <summary>
          <b>Bootstrap environment</b> <span class="muted">read-only, set when the service starts</span>
        </summary>
        <dl>
          <dt>AgentOS</dt>
          <dd class="mono">{{ env.agentOsUrl }}</dd>
          <dt>Factory</dt>
          <dd class="mono">{{ env.factoryUrl }}</dd>
          <dt>Persistence</dt>
          <dd class="mono">{{ env.persistenceMode }}</dd>
          <dt>Security</dt>
          <dd>{{ securityLabel(env) }}</dd>
        </dl>
        <small class="hint">
          Set when the service starts, not editable here. Every secret (tokens, API keys) lives in the AgentOS Auth
          Settings; what you edit below is the runtime mapping stored in Neo4j: which integration and which agent plays
          which role.
        </small>
      </details>
    }
  `,
  styles: `
    .env {
      margin-top: 16px;
    }
    .fold > summary,
    .env > summary {
      display: flex;
      gap: 10px;
      align-items: baseline;
      flex-wrap: wrap;
      cursor: pointer;
    }
    .fold:not([open]) > :not(summary),
    .env:not([open]) > :not(summary) {
      display: none;
    }
    .env dl {
      grid-template-columns: max-content 1fr;
    }
    form.stack {
      gap: 16px;
    }
    .cols {
      align-items: start;
      display: grid;
      gap: 16px;
      grid-template-columns: repeat(auto-fill, minmax(min(260px, 100%), 1fr));
    }
    .savebar {
      position: sticky;
      bottom: 0;
      z-index: 4;
      display: flex;
      align-items: center;
      gap: 8px 12px;
      flex-wrap: wrap;
      padding: 12px 18px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-md, 0);
      background: var(--color-bg, #f2f2f3);
    }
    .savebar .push {
      margin-left: auto;
    }
    .alert.inline {
      margin: 0;
      padding: 4px 10px;
    }
  `,
})
export class AdminComponent {
  private readonly api = inject(DurableApiService)
  private readonly fb = inject(FormBuilder)

  protected readonly status = statusClass
  protected readonly judgeOperations: { value: JudgeOperation; label: string }[] = [
    { value: 'askChat', label: 'askChat — Requesty / OpenAI-compatible gateway (/v1/chat/completions)' },
    { value: 'ask', label: 'ask — TypeSafe System One native (/v1/systemone)' },
  ]

  protected readonly form = this.fb.nonNullable.group({
    schedulerAgentConfigId: [''],
    supervisorNamespaceId: [''],
    supervisorAgent: [''],
    defaultArchitectAgent: [''],
    jiraIntegration: [''],
    jiraSiteUrl: [''],
    jiraIssueType: [''],
    jiraMaxResults: [0],
    datadogIntegration: [''],
    datadogDefaultSite: [''],
    githubIntegration: [''],
    githubWebHosts: [''],
    slackIntegration: [''],
    slackTool: [''],
    judgeIntegration: [''],
    judgeOperation: ['askChat' as JudgeOperation],
    judgeModel: [''],
    judgeMaxCallsPerSweep: [0],
    factoryIntegration: [''],
    factoryAuthoringIntegration: [''],
    agentWorkflowTypes: [''],
    diagnosisMaxStartsPerSweep: [0],
    diagnosisMaxInFlight: [0],
    diagnosisMaxPerDay: [0],
  })

  /** The form values as a signal, for what the template derives from them (the OnPush view does not follow the form by itself). */
  private readonly formValues = signal<SettingsDraft>(this.form.getRawValue())
  /** The settings as the service has them: what "changed" is measured against. Null until the first answer. */
  private readonly loaded = signal<DurableSettings | null>(null)

  protected readonly environment = signal<AdminEnvironmentView | null>(null)
  /** What the service uses with nothing saved (absent from an older service): says what a folded group changed. */
  protected readonly defaults = signal<DurableSettings | null>(null)
  protected readonly integrationsChanged = computed(() =>
    changedFromDefaults(this.formValues(), this.defaults(), INTEGRATION_KEYS)
  )
  protected readonly limitsChanged = computed(() => changedFromDefaults(this.formValues(), this.defaults(), LIMIT_KEYS))
  protected readonly integrationsSummary = computed(() =>
    changedSummary(this.integrationsChanged(), this.defaults() !== null)
  )
  protected readonly limitsSummary = computed(() => changedSummary(this.limitsChanged(), this.defaults() !== null))
  /** The AgentOS namespaces the user can read; empty (not loaded, or AgentOS unreachable) = the field stays a text input. */
  protected readonly namespaces = signal<NamespaceOption[]>([])
  /** The agents of the supervisor namespace; empty = the agent fields stay text inputs. */
  protected readonly agents = signal<AgentOption[]>([])
  protected readonly loading = signal(false)
  protected readonly saving = signal(false)
  protected readonly saved = signal(false)
  protected readonly loadError = signal<string | null>(null)
  protected readonly saveError = signal<string | null>(null)

  protected readonly ready = computed(() => this.loaded() !== null)
  protected readonly updatedAt = computed(() => this.loaded()?.updatedAt ?? null)
  /** The namespace whose agents are listed: the supervisor one. Empty (inherit the watch namespace) lists nothing. */
  protected readonly agentsNamespace = computed(() => this.formValues().supervisorNamespaceId.trim())

  protected readonly unlistedNamespace = computed(() =>
    unlisted(this.formValues().supervisorNamespaceId, this.namespaces())
  )
  protected readonly unlistedScheduler = computed(() =>
    unlisted(this.formValues().schedulerAgentConfigId, this.agents())
  )
  protected readonly unlistedSupervisor = computed(() => unlistedName(this.formValues().supervisorAgent, this.agents()))
  protected readonly unlistedArchitect = computed(() =>
    unlistedName(this.formValues().defaultArchitectAgent, this.agents())
  )

  /** Why the quotas cannot be saved (the service refuses anything below 1), null when they can. */
  protected readonly quotaProblem = computed(() => {
    const v = this.formValues()
    const wrong = QUOTAS.filter(({ key }) => !Number.isInteger(v[key]) || Number(v[key]) < 1).map((q) => q.label)
    return wrong.length > 0 ? `${wrong.join(', ')}: a whole number of at least 1 is required.` : null
  })
  protected readonly changed = computed(() => {
    const base = this.loaded()
    return base !== null && JSON.stringify(trimmed(this.formValues())) !== JSON.stringify(trimmed(draftOf(base)))
  })
  protected readonly canSave = computed(
    () => this.ready() && this.changed() && this.quotaProblem() === null && !this.saving() && !this.loading()
  )

  constructor() {
    this.form.valueChanges.pipe(takeUntilDestroyed()).subscribe(() => {
      this.formValues.set(this.form.getRawValue())
      this.saved.set(false)
      this.saveError.set(null)
    })
    // Another namespace means other agents to pick from.
    toObservable(this.agentsNamespace)
      .pipe(
        debounceTime(AGENTS_DEBOUNCE_MS),
        distinctUntilChanged(),
        switchMap((namespaceId) => (namespaceId ? this.api.agents(namespaceId) : of<AgentOption[]>([]))),
        takeUntilDestroyed()
      )
      .subscribe((list) => this.agents.set(list))
    this.api.namespaces().subscribe((list) => this.namespaces.set(list))
    this.load()
  }

  /** (Re)reads the settings from the service; unsaved edits are dropped. */
  protected load(): void {
    this.loading.set(true)
    this.loadError.set(null)
    this.saved.set(false)
    this.saveError.set(null)
    this.api.adminSettings().subscribe({
      next: (view) => {
        this.loading.set(false)
        this.apply(view)
      },
      error: (e) => {
        this.loading.set(false)
        this.loadError.set(errorMessage(e))
      },
    })
  }

  protected save(): void {
    if (!this.canSave()) return
    this.saving.set(true)
    this.saved.set(false)
    this.saveError.set(null)
    this.api.updateAdminSettings(trimmed(this.form.getRawValue())).subscribe({
      next: (view) => {
        this.saving.set(false)
        this.apply(view)
        this.saved.set(true)
      },
      error: (e) => {
        this.saving.set(false)
        this.saveError.set(errorMessage(e))
      },
    })
  }

  /** Puts the service defaults back in one folded group (an edit: saved with the rest). */
  protected resetGroup(group: 'integrations' | 'limits'): void {
    const defaults = this.defaults()
    if (!defaults) return
    const keys = group === 'integrations' ? INTEGRATION_KEYS : LIMIT_KEYS
    this.form.patchValue(Object.fromEntries(keys.map((k) => [k, defaults[k]])))
  }

  protected securityLabel(env: AdminEnvironmentView): string {
    return env.localSteeringEnabled ? `Local steering (${env.localOwner || 'no owner set'})` : 'Credentials'
  }

  /** Puts what the service answered in the form, without it counting as an edit. */
  private apply(view: AdminSettingsView): void {
    this.loaded.set(view.settings)
    this.environment.set(view.environment)
    this.defaults.set(view.defaults ?? null)
    this.form.reset(draftOf(view.settings), { emitEvent: false })
    this.formValues.set(this.form.getRawValue())
  }
}
