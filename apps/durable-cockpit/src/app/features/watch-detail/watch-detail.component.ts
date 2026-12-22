import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, input, signal } from '@angular/core'
import { DecimalPipe } from '@angular/common'
import { Router, RouterLink } from '@angular/router'
import {
  BlueprintDirective,
  EmptyStateComponent,
  IconButtonComponent,
  SpinnerComponent,
  TableDirective,
} from '@whoz-oss/design-system'
import { Observable } from 'rxjs'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import {
  itemAssignee,
  itemDetail,
  itemExternalLinks,
  itemHeadline,
  itemKind,
  itemOtherKey,
  itemProcessing,
  feedbackClassLabel,
  feedbackClassName,
  qualityShare,
  itemFeedback,
  itemReadinessMissing,
  itemReadinessReason,
  itemService,
  itemSequencing,
  itemHeldBy,
  itemSourceStatus,
  itemStatusNote,
  itemTicketKey,
  itemsInStage,
  countToTreat,
  jiraIssueUrl,
  sourceKindOf,
  sourceOnlyMine,
  watchKind,
  watchOrigin,
  watchOriginTitle,
} from '../../core/items'
import type { ProcessingStage, StageFilterValue } from '../../core/items'
import {
  ACTION_LABELS,
  CATEGORY_LABELS,
  FAILURE_RESPONSE_LABELS,
  MODE_LABELS,
  PHASE_LABELS,
  STATUS_LABELS,
  relativeTime,
  slotLabel,
  sourceKindLabel,
  watchStatusLabel,
} from '../../core/labels'
import { runFilterTags } from '../../core/github'
import { factoryScopeText } from '../../core/factory-scope'
import { baselineScope, baselineText } from '../../core/watch-fields'
import {
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_GITHUB_ISSUES,
  KIND_JIRA,
  KIND_SLACK_CHANNEL,
  WatchSource,
  isAlertOnlyKind,
  isGithubKind,
} from '../../core/models'
import {
  CategoryBreakdown,
  FeedbackQuality,
  Incident,
  IncidentCategory,
  IncidentStatus,
  SetupCheck,
  SetupView,
  SweepView,
  WatchSummary,
} from '../../core/models'
import { setupIcon, setupSummary, startNotice } from '../../core/setup'
import { formatInstant } from '../../core/time'
import {
  CategoryComponent,
  IncidentStatusComponent,
  SourceKindComponent,
  SourceStatusComponent,
  SweepStatusComponent,
  statusClass,
} from '../../shared/pills'
import { CountdownComponent } from '../../shared/countdown'
import { poll } from '../../shared/polling'
import { SupervisorDrawerService } from '../../shared/supervisor/supervisor-drawer.service'
import { breakdownRows, jiraCountsOf, logLines } from './watch-detail.helpers'

type Tab = 'incidents' | 'sweeps' | 'logs' | 'categories' | 'triage' | 'config'
type StatusFilter = 'open' | 'all' | IncidentStatus

const OPEN: IncidentStatus[] = ['DETECTED', 'TICKETED', 'FIXING', 'IN_REVIEW', 'BLOCKED', 'NEEDS_INFO']

@Component({
  selector: 'dc-watch-detail',
  imports: [
    RouterLink,
    DecimalPipe,
    IncidentStatusComponent,
    SweepStatusComponent,
    SourceStatusComponent,
    CategoryComponent,
    SourceKindComponent,
    CountdownComponent,
    EmptyStateComponent,
    IconButtonComponent,
    SpinnerComponent,
    TableDirective,
    BlueprintDirective,
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './watch-detail.component.html',
  styles: `
    .instructions {
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
    .notice {
      margin: 16px 0;
    }
    .pattern {
      max-width: 460px;
      overflow-wrap: anywhere;
    }
    .item-title {
      display: block;
      font-weight: 500;
      overflow-wrap: anywhere;
    }
    .phases {
      display: flex;
      gap: 4px;
      flex-wrap: wrap;
    }
    .phase {
      padding: 1px 6px;
      border: 1px solid transparent;
      border-radius: var(--radius-sm, 0);
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.04));
      color: var(--color-text-secondary, #5c5c5f);
      font-size: 11px;
    }
    .phase.DONE {
      background: var(--color-success-bg, #e3f5e1);
      color: var(--color-text, #1d1f20);
    }
    .phase.FAILED {
      background: var(--red-bg, #ffe0d9);
      color: var(--red-deep, #ae1800);
    }
    .phase.RUNNING {
      background: var(--color-accent-100, #eef6ff);
      color: var(--color-accent-800, #2c455d);
    }
    .log {
      display: grid;
      /* Wide enough for a date, a clock and its zone (15/01/2024, 14:03:05 GMT+1) on one line. */
      grid-template-columns: 220px 1fr;
      gap: 4px 12px;
      padding: 8px 0;
      border-bottom: 1px solid color-mix(in srgb, var(--color-text, #1d1f20) 8%, transparent);
    }
    .log.critical {
      padding-left: 8px;
      border-left: 3px solid var(--color-error, #ec3013);
    }
    .bars {
      display: grid;
      grid-template-columns: minmax(90px, 160px) 1fr 40px;
      gap: 6px 12px;
      align-items: center;
    }
    .filters select {
      width: auto;
    }
    .source-line {
      margin-bottom: 12px;
    }
    .seq {
      color: var(--color-accent-700, #6d3fc4);
      font-weight: 600;
    }
    .source-line code {
      overflow-wrap: anywhere;
    }
    .tools {
      margin-top: 12px;
    }
    .setup {
      margin: 16px 0 0;
    }
    .setup > summary {
      cursor: pointer;
      display: flex;
      gap: 8px;
      align-items: center;
    }
    .setup-line {
      display: grid;
      grid-template-columns: 24px 1fr;
      gap: 2px 8px;
      padding: 6px 0;
    }
    .setup-line .material-icons {
      font-size: 20px;
    }
    .setup-line.MISSING .material-icons {
      color: var(--color-error, #ec3013);
    }
    .setup-line.OK .material-icons {
      color: var(--color-success, #2e7d32);
    }
    .setup-line .fix,
    .setup-line .copy {
      grid-column: 2;
    }
    .setup-line pre {
      margin: 4px 0 0;
      padding: 6px 8px;
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.04));
      overflow-x: auto;
    }
    /*
     * Desktop: the page fits the window (see the shell). The header, the stats, the tabs and the filters keep their
     * height; the panel of the open tab takes what is left and scrolls on its own. Below this width the page scrolls
     * as a whole.
     */
    @media (min-width: 961px) {
      :host {
        display: flex;
        flex-direction: column;
        flex: 1 1 0;
        min-height: 0;
      }
      /* Only the panel of the tab shrinks: .tabs has its own overflow-x, which would let it collapse otherwise. */
      :host > * {
        flex-shrink: 0;
      }
      :host > .tab-scroll {
        flex: 0 1 auto;
        min-height: 160px;
        overflow-y: auto;
      }
    }
    @media (max-width: 760px) {
      .log {
        grid-template-columns: 1fr;
      }
    }
  `,
})
export class WatchDetailComponent implements OnInit {
  readonly id = input.required<string>()

  protected readonly api = inject(DurableApiService)
  private readonly router = inject(Router)
  private readonly supervisorDrawer = inject(SupervisorDrawerService)

  protected readonly tab = signal<Tab>('incidents')
  protected readonly summary = signal<WatchSummary | null>(null)
  protected readonly incidents = signal<Incident[]>([])
  protected readonly sweeps = signal<SweepView[]>([])
  protected readonly categories = signal<CategoryBreakdown | null>(null)
  protected readonly quality = signal<FeedbackQuality | null>(null)
  protected readonly openSweep = signal<SweepView | null>(null)
  protected readonly error = signal<string | null>(null)
  protected readonly busy = signal(false)
  protected readonly notice = signal<string | null>(null)
  /** "Ready to run?": asked on opening, after Start and on demand (it asks AgentOS, so not at every poll). */
  protected readonly setup = signal<SetupView | null>(null)
  protected readonly setupLine = computed(() => setupSummary(this.setup()))
  protected readonly setupProblems = computed(
    () => this.setup()?.checks.filter((c) => c.state === 'MISSING').length ?? 0
  )
  /** The lines shown: problems first, then what could not be checked, then what is fine. */
  protected readonly setupChecks = computed(() => {
    const order = { MISSING: 0, UNKNOWN: 1, OK: 2 }
    return [...(this.setup()?.checks ?? [])].sort((a, b) => order[a.state] - order[b.state])
  })
  protected readonly setupIcon = setupIcon
  protected readonly copied = signal<string | null>(null)

  protected readonly statusFilter = signal<StatusFilter>('all')
  /**
   * Factory executions: the treatment stage to list (a client-side projection of what is stored, see itemProcessing); empty = every item. NONE lists what has
   * no treatment stage (running, waiting for a human, completed...), so that every state of a Factory execution can be reached from this filter.
   */
  protected readonly stageFilter = signal<StageFilterValue>('')
  protected readonly stageOptions: [ProcessingStage | 'NONE', string][] = [
    ['READY', 'Ready'],
    ['ANALYSING', 'Analysing'],
    ['ANALYSED', 'Analysed'],
    ['UNAVAILABLE', 'Analysis unavailable'],
    ['ALERTED', 'Alerted (no analysis)'],
    ['TICKETED', 'Ticketed'],
    ['FIXING', 'Factory running'],
    ['IN_REVIEW', 'PR in review'],
    ['HISTORY', 'History (not treated)'],
    ['NONE', 'No treatment (running, waiting, completed...)'],
  ]
  protected readonly categoryFilter = signal<IncidentCategory | ''>('')
  protected readonly criticalOnly = signal(false)

  /** The statuses to filter on, named after what the watch reads (a ticket is not "Baseline"d, it is "Ignored"). */
  protected readonly statusOptions = computed(() =>
    (Object.keys(STATUS_LABELS) as IncidentStatus[]).map((s): [IncidentStatus, string] => [
      s,
      watchStatusLabel(s, this.watchKindOf()),
    ])
  )
  protected readonly categoryOptions = Object.entries(CATEGORY_LABELS) as [IncidentCategory, string][]
  protected readonly categoryLabels = CATEGORY_LABELS as Record<string, string>
  protected readonly statusLabels = STATUS_LABELS as Record<string, string>
  protected readonly phaseLabels = PHASE_LABELS
  protected readonly actionLabels = ACTION_LABELS
  protected readonly modeLabels = MODE_LABELS
  protected readonly failureLabels = FAILURE_RESPONSE_LABELS
  /** Class of a semantic status tag (ok / warn / bad / info / neutral). */
  protected readonly tag = statusClass
  // Tolerant readers of the item documents, used by the template.
  protected readonly headline = itemHeadline
  protected readonly detail = itemDetail
  protected readonly service = itemService
  protected readonly kindOfItem = itemKind
  protected readonly otherKey = itemOtherKey
  /** Where a Factory execution is in its treatment (READY, ANALYSING, ANALYSED...); undefined for any other kind. */
  protected readonly processing = itemProcessing
  protected readonly sourceKind = sourceKindOf
  protected readonly onlyMine = sourceOnlyMine
  protected readonly kindName = sourceKindLabel
  protected readonly readinessMissing = itemReadinessMissing
  protected readonly feedbackOf = itemFeedback
  protected readonly feedbackClass = feedbackClassLabel
  protected readonly className = feedbackClassName
  protected readonly share = qualityShare
  protected readonly readinessReason = itemReadinessReason

  protected readonly logs = computed(() => logLines(this.incidents()))
  /**
   * The items shown: for a Factory watch, the listed ones narrowed to the treatment stage chosen (a projection, applied here: the API only filters by status, and
   * FAILED alone covers Ready, Analysing, Analysed...). Any other watch shows what the API listed.
   */
  protected readonly visibleIncidents = computed(() =>
    this.isFactory() ? itemsInStage(this.incidents(), this.stageFilter()) : this.incidents()
  )
  /** Factory executions: how many of the listed failures still wait for their treatment. */
  protected readonly toTreat = computed(() => countToTreat(this.incidents()))
  protected readonly byCategory = computed(() => breakdownRows(this.categories()?.byCategory ?? {}))
  protected readonly byStatus = computed(() => breakdownRows(this.categories()?.byStatus ?? {}))
  protected readonly byService = computed(() => breakdownRows(this.categories()?.byService ?? {}).slice(0, 15))

  protected readonly watchKindOf = computed(() => {
    const s = this.summary()
    return s ? watchKind(s.watch) : KIND_DATADOG
  })
  protected readonly isLog = computed(() => this.watchKindOf() === KIND_DATADOG)
  protected readonly isJira = computed(() => this.watchKindOf() === KIND_JIRA)
  protected readonly isSlack = computed(() => this.watchKindOf() === KIND_SLACK_CHANNEL)
  /** A Slack feedback watch's routing: preview (SIMULATE), live (ON) or sorting only (OFF). */
  protected readonly routingMode = computed(() => this.summary()?.watch.actions.feedbackRouting?.mode ?? 'OFF')
  /** What a Jira watch tracks, from the breakdown of all its items (not only the listed ones), else from the listed ones. */
  protected readonly jiraCounts = computed(() => jiraCountsOf(this.categories()?.byStatus, this.incidents()))
  /** GitHub issues / Actions runs: read-only on GitHub; only issues can start a Factory workflow (mode Fix). */
  protected readonly isGithub = computed(() => isGithubKind(this.watchKindOf()))
  protected readonly isGithubIssues = computed(() => this.watchKindOf() === KIND_GITHUB_ISSUES)
  /** GitHub Actions runs and Factory executions only report on Slack; GitHub issues can start a Factory workflow. */
  protected readonly isRuns = computed(() => isAlertOnlyKind(this.watchKindOf()))
  /** What the baseline setting of this watch leaves alone at the first check; null for a kind without that setting. */
  protected readonly baselineOf = computed(() => baselineScope(this.watchKindOf()))
  protected readonly baselineDescription = baselineText
  /** Factory executions: the only kind that can have a failure analysis. */
  protected readonly isFactory = computed(() => this.watchKindOf() === KIND_FACTORY_RUNS)
  /** What a Factory executions watch reads: its scope in words (the namespace that hosts the watch is not what is read). */
  protected readonly factoryScopeLine = computed(() => {
    const s = this.summary()
    return s ? factoryScopeText(s.watch.actions, s.watch.namespaceId) : ''
  })
  /** Who a GitHub issue is assigned to, as the source said at the last read (null = nobody / not an issue). */
  protected readonly assignee = itemAssignee
  protected readonly origin = computed(() => {
    const s = this.summary()
    return s ? watchOrigin(s.watch) : null
  })
  protected readonly originTitle = computed(() => {
    const s = this.summary()
    return s ? watchOriginTitle(s.watch) : ''
  })
  /** The service column only exists when some listed item has a service (log items). */
  protected readonly hasService = computed(() => this.incidents().some((i) => !!itemService(i)))
  /** Same for the "by service" breakdown. */
  protected readonly hasServices = computed(() => this.byService().length > 0)
  protected readonly evidenceTab = computed(() => (this.isLog() ? 'Logs' : 'Evidence'))
  protected readonly sourceStatusHeader = computed(() => (this.isJira() ? 'Ticket status' : 'Source status'))
  /** Status of an item in its source (Jira...), and why it has its status in the watch: read by the items table. */
  protected readonly sourceStatus = itemSourceStatus
  protected readonly statusNote = itemStatusNote
  /** What the supervisor decided for an item: its footprint, why it waits, what it waits for (until the pull request of the blocker is merged). */
  protected readonly sequencing = itemSequencing

  /** What holds an item back before its Factory workflow starts, read against the listed items (blockers are named by key). */
  protected heldBy(item: Incident): { keys: string[]; question: boolean } | undefined {
    return itemHeldBy(item, this.incidents())
  }

  /** Footprint tags of an item: its files (bare names) and modules, a handful. */
  protected footprintTags(item: Incident): string[] {
    const f = itemSequencing(item)?.footprint
    if (!f) return []
    return [...f.files.map((p) => p.split('/').pop() ?? p), ...f.modules].slice(0, 6)
  }

  private readonly destroyRef = inject(DestroyRef)

  ngOnInit(): void {
    // The Agent drawer follows the watch shown, and goes back to every watch when the page is left.
    this.supervisorDrawer.followWatch(this.id())
    this.destroyRef.onDestroy(() => this.supervisorDrawer.followWatch(null))
    poll(this.destroyRef, () => this.load())
    this.loadSetup()
  }

  protected loadSetup(then?: (view: SetupView | null) => void): void {
    this.api.setup(this.id()).subscribe({
      next: (view) => {
        this.setup.set(view)
        then?.(view)
      },
      error: () => {
        this.setup.set(null)
        then?.(null)
      },
    })
  }

  protected copy(check: SetupCheck): void {
    if (!check.copy) return
    navigator.clipboard?.writeText(check.copy).then(() => this.copied.set(check.id))
  }

  protected load(): void {
    const id = this.id()
    this.api.watch(id).subscribe({
      next: (s) => {
        this.summary.set(s)
        this.error.set(null)
      },
      error: (e) => this.error.set(errorMessage(e)),
    })
    this.loadIncidents()
    this.api.sweeps(id).subscribe({ next: (list) => this.sweeps.set(list) })
    this.api.categories(id).subscribe({ next: (c) => this.categories.set(c) })
    if (this.tab() === 'triage') this.loadQuality()
  }

  protected openTriage(): void {
    this.tab.set('triage')
    this.loadQuality()
  }

  private loadQuality(): void {
    this.api.feedbackQuality(this.id()).subscribe({ next: (q) => this.quality.set(q) })
  }

  protected loadIncidents(): void {
    const status = this.statusFilter()
    const category = this.categoryFilter()
    this.api
      .incidents(this.id(), {
        status: status === 'all' ? undefined : status === 'open' ? OPEN : [status],
        category: category ? [category] : undefined,
        criticalOnly: this.criticalOnly(),
      })
      .subscribe({ next: (list) => this.incidents.set(list), error: (e) => this.error.set(errorMessage(e)) })
  }

  protected setStatusFilter(value: string): void {
    this.statusFilter.set(value as StatusFilter)
    // The two filters are not combined: a status is what the engine stores, a stage is a projection of the listed items.
    this.stageFilter.set('')
    this.loadIncidents()
  }

  /**
   * The treatment stage of a Factory execution is not a status the API can filter on (FAILED covers READY, ANALYSING, ANALYSED...): every item is listed (status
   * filter back on "all") and the stage is applied to the list here. The stages of an item that is not FAILED (Factory running, PR in review, history) and the
   * executions without a stage (NONE) are not FAILED either, so they need the whole list as well. "Open" never lists a FAILED item, so it is not combined with a stage.
   */
  protected setStageFilter(value: string): void {
    this.stageFilter.set(value as StageFilterValue)
    if (value && this.statusFilter() !== 'all') {
      this.statusFilter.set('all')
      this.loadIncidents()
    }
  }

  protected setCategoryFilter(value: string): void {
    this.categoryFilter.set(value as IncidentCategory | '')
    this.loadIncidents()
  }

  protected setCriticalOnly(value: boolean): void {
    this.criticalOnly.set(value)
    this.loadIncidents()
  }

  /** Start never waits for the setup: the watch starts, and the problems still open are named in the notice. */
  protected start(): void {
    this.run(this.api.start(this.id()), 'Watch started.', () =>
      this.loadSetup((view) => this.notice.set(startNotice(view)))
    )
  }

  /** Preview → live: only the messages that arrive from now on get an answer. */
  protected goLive(): void {
    if (
      !confirm(
        'Go live? From now on, the authors get the answers in the thread. Messages already previewed are not answered.'
      )
    )
      return
    this.run(this.api.goLive(this.id()), 'Live: new messages are answered in their thread.')
  }

  protected stop(): void {
    this.run(this.api.stop(this.id()), 'Watch paused.')
  }

  protected refreshSources(): void {
    this.run(this.api.refreshSources(this.id()), 'Sources re-read: new ones are added unselected.')
  }

  protected sweepNow(): void {
    this.busy.set(true)
    this.api.sweepNow(this.id()).subscribe({
      next: (view) => {
        this.busy.set(false)
        this.notice.set(view.sweep.summary ?? `Sweep ${slotLabel(view.sweep.slot)} : ${view.sweep.status}`)
        this.openSweep.set(view)
        this.load()
      },
      error: (e) => {
        this.busy.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected remove(): void {
    const name = this.summary()?.watch.name ?? this.id()
    if (!confirm(`Delete "${name}" and its AgentOS ScheduledPrompt? Findings are kept.`)) return
    this.api.delete(this.id()).subscribe({
      next: () => this.router.navigate(['/watches']),
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected showSweep(view: SweepView): void {
    if (this.openSweep()?.sweep.id === view.sweep.id) {
      this.openSweep.set(null)
      return
    }
    this.openSweep.set(view)
    this.api.sweep(view.sweep.id).subscribe({ next: (full) => this.openSweep.set(full) })
  }

  protected openIncident(id: string): void {
    this.router.navigate(['/incidents', id])
  }

  /** Main link of an item (its GitHub issue or run), labelled after what it is. */
  protected mainLink(item: Incident): { label: string; url: string } | undefined {
    return itemExternalLinks(item)[0]
  }

  /** Filters of a GitHub Actions source, as tags. */
  protected runTags(source: WatchSource): string[] {
    return source.kind === 'GITHUB_ACTIONS' ? runFilterTags(source) : []
  }

  protected ticketKey(item: Incident): string | undefined {
    return itemTicketKey(item)
  }

  /** Link of the ticket of an item, when the item or the pasted address tell where Jira is. */
  protected ticketUrl(item: Incident): string | undefined {
    return jiraIssueUrl(itemTicketKey(item), item, this.origin()?.url)
  }

  protected ago(iso: string | undefined): string {
    return relativeTime(iso)
  }

  protected slot(slot: string): string {
    return slotLabel(slot)
  }

  /** An instant of the service (UTC) in the time zone of the browser, zone named: `15/01/2024, 14:03:05 GMT+1`. */
  protected time(iso: string | undefined): string {
    return formatInstant(iso)
  }

  private run(call: Observable<unknown>, done: string, after?: () => void): void {
    this.busy.set(true)
    this.error.set(null)
    call.subscribe({
      next: () => {
        this.busy.set(false)
        this.notice.set(done)
        this.load()
        after?.()
      },
      error: (e) => {
        this.busy.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }
}
