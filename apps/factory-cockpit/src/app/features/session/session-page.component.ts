import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  OnDestroy,
  computed,
  effect,
  inject,
  input,
  signal,
} from '@angular/core'
import { DatePipe } from '@angular/common'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { MatExpansionModule } from '@angular/material/expansion'
import { MatIconModule } from '@angular/material/icon'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import {
  NoticeComponent,
  StatusComponent,
  SurfaceDirective,
  SurfaceHeaderDirective,
  TagComponent,
} from '@whoz-oss/design-system'
import { MatDialog } from '@angular/material/dialog'
import { ButtonDirective, ControlDirective, dsDialogSize, IconButtonDirective } from '@whoz-oss/design-system'
import {
  RelaunchRunDialogComponent,
  RelaunchRunDialogResult,
} from '../../shared/relaunch-run-dialog/relaunch-run-dialog.component'
import { combineLatest, distinctUntilChanged, map, tap } from 'rxjs'
import { FactoryStore } from '../../core/factory.store'
import { FactoryRun, TimelineBlock } from '../../core/models'
import { ShellState } from '../../core/shell-state'
import { DurationPipe, TokensPipe, UsdPipe } from '../../shared/pipes/format.pipes'
import { MetricChipComponent } from '../../shared/ui/metric-chip.component'
import {
  ActionBarComponent,
  AgentQuestionAnswerIntent,
  ContinueAgentIntent,
  CorrectionDecisionIntent,
  CancelIntent,
  ReplyIntent,
  ResearchResumptionIntent,
  RetryIntent,
} from './action-bar/action-bar.component'
import { AgentTimelineComponent } from './agent-timeline/agent-timeline.component'
import { EventLogComponent } from './event-log/event-log.component'
import { SessionPageState } from './session-page.state'
import { parentRunStatusTone } from './parent-run-status'
import { WorkflowDefinitionDiagramComponent } from '../workflows/workflow-definition-diagram.component'

@Component({
  selector: 'sf-session-page',
  imports: [
    DatePipe,
    RouterLink,
    ButtonDirective,
    ControlDirective,
    IconButtonDirective,
    MatExpansionModule,
    MatIconModule,
    NoticeComponent,
    StatusComponent,
    SurfaceDirective,
    SurfaceHeaderDirective,
    TagComponent,
    MetricChipComponent,
    ActionBarComponent,
    AgentTimelineComponent,
    EventLogComponent,
    WorkflowDefinitionDiagramComponent,
    UsdPipe,
    DurationPipe,
    TokensPipe,
  ],
  templateUrl: './session-page.component.html',
  styleUrl: './session-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [SessionPageState],
})
export class SessionPageComponent implements OnDestroy {
  /** Route parameter :runId, possibly bound through withComponentInputBinding. */
  readonly runId = input<string>('')

  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly dialog = inject(MatDialog)
  protected readonly store = inject(FactoryStore)
  private readonly shell = inject(ShellState)
  private readonly destroyRef = inject(DestroyRef)
  private readonly pageState = inject(SessionPageState)

  protected readonly effectiveRunId = computed(() => this.routeRunId() || this.runId())
  protected readonly parentRunStatusTone = parentRunStatusTone
  protected readonly session = this.pageState.session
  protected readonly parentRun = this.pageState.parentRun
  protected readonly run = this.pageState.run

  /**
   * Current selection: carries stepId (stable across SSE refreshes),
   * attemptId and caseId of the specific bar that was clicked.
   *
   * - `stepId` is the panel key so the same step stays selected after an
   *   SSE reload (attempt retries do not reset the panel).
   * - `attemptId` + `caseId` scope the Events panel and Case link to the
   *   exact retry the user clicked — an older retry does NOT show the
   *   latest case's events.
   */
  protected readonly selection = this.pageState.selection

  // Declared AFTER `selection`: toSignal subscribes synchronously and the `tap`
  // below writes to it, so it must already be initialised (field order matters).
  private readonly routeRunId = toSignal(
    combineLatest([this.route.paramMap, this.route.queryParamMap]).pipe(
      map(([params, query]) => ({ runId: params.get('runId') ?? '', namespaceId: query.get('namespaceId') ?? '' })),
      distinctUntilChanged(
        (previous, current) => previous.runId === current.runId && previous.namespaceId === current.namespaceId
      ),
      tap(({ runId, namespaceId }) => {
        this.pageState.selectSession(runId, namespaceId || undefined)
      }),
      map(({ runId }) => runId),
      takeUntilDestroyed(this.destroyRef)
    ),
    { initialValue: '' }
  )

  /** Stable logical step id for step-scoped actions and graph selection. */
  protected readonly selectedStepId = this.pageState.selectedStepId

  /**
   * Phase detail for the currently selected step, falling back to the
   * session's default "active" phase when no step is selected or found.
   */
  protected readonly selectedPhase = this.pageState.selectedPhase

  /**
   * The caseId for the currently selected attempt, used for the Case link
   * in the detail panel.
   *
   * Priority:
   *  1. `caseId` carried by the selection itself (from the clicked block).
   *  2. `caseId` from the phase detail (last attempt of the step).
   *
   * This ensures that clicking an older retry bar shows THAT retry's case,
   * not the latest one.
   */
  protected readonly selectedAttemptCaseId = this.pageState.selectedAttemptCaseId
  protected readonly selectedCaseCost = this.pageState.selectedCaseCost

  /**
   * The `AgentAttempt` for the currently selected attempt, looked up from
   * `session.attempts` using the selection's `attemptId`.
   *
   * Used to pass attempt timestamps (`startedAt`, `completedAt`) to the
   * Events panel for attempt-duration display without an extra HTTP call.
   *
   * Returns `null` when:
   *  - nothing is selected,
   *  - the selection has no `attemptId` (e.g. human/workspace block),
   *  - or the attempt is not yet in the loaded list.
   */
  protected readonly selectedAttempt = this.pageState.selectedAttempt

  /**
   * Events scoped to the current selection.
   *
   * - When an attempt is selected: events from `eventsByAttemptId`.
   * - When only a step is selected (no attemptId, e.g. human/workspace):
   *   events from `eventsByStepId` (all attempts of that step).
   * - When nothing is selected: the full global event list (`s.events`).
   *
   * Returns `null` when a selection exists but the evidence maps have not
   * been populated yet (evidence still loading). The template shows an
   * explicit loading state — never silently falls back to global events.
   */
  protected readonly selectedEvents = this.pageState.selectedEvents

  /** Inline rename of the run: edit mode, the name being typed and whether a save is awaiting its answer. */
  protected readonly renaming = signal(false)
  protected readonly renameDraft = signal('')
  private readonly renameSubmitted = signal(false)
  protected readonly renameError = computed(() => {
    const feedback = this.store.renameFeedback()
    return feedback && feedback.workflowId === this.effectiveRunId() ? feedback.message : null
  })

  /** The last refused, unreachable or unconfirmed Stop, when it targets the run shown here. */
  protected readonly sessionStopFeedback = computed(() => {
    const feedback = this.store.stopFeedback()
    return feedback && feedback.workflowId === this.effectiveRunId() ? feedback : null
  })

  constructor() {
    effect(() => {
      // A save closes the edit mode once it is answered successfully; a failure keeps it open with its message.
      if (this.renameSubmitted() && !this.store.renamingRunId()) {
        this.renameSubmitted.set(false)
        if (!this.renameError()) this.renaming.set(false)
      }
    })
    effect(() => {
      // Component input binding may supply the id without a paramMap emission.
      const boundRunId = this.runId()
      if (boundRunId && !this.routeRunId()) this.pageState.selectSession(boundRunId)
    })
    effect(() => {
      const s = this.session()
      // Follow the backend's active phase after every SSE-driven projection
      // refresh until the user explicitly selects a diagram node or timeline
      // block. The page state keeps that explicit selection pinned.
      if (s?.phase.stepId) {
        this.pageState.selectDefaultStep()
      }
      this.pageState.reconcileSelection()
      const run = this.run()
      const namespaceId = run?.namespaceId
      const workstreamName = namespaceId
        ? (this.store.namespaces().get(namespaceId) ?? namespaceId)
        : (s?.sandbox ?? '…')
      this.shell.crumbs.set([
        { label: 'Workstreams', link: '/workstreams' },
        {
          label: namespaceId && workstreamName !== namespaceId ? capitalizeFirstLetter(workstreamName) : workstreamName,
          link: '/workstreams',
          queryParams: namespaceId ? { namespaceId } : undefined,
          mono: !namespaceId || workstreamName === namespaceId,
        },
        { label: run?.title || this.effectiveRunId(), mono: !run?.title },
      ])
    })
  }

  ngOnDestroy(): void {
    this.pageState.destroy()
  }

  protected openRelaunch(run: FactoryRun): void {
    this.dialog
      .open(RelaunchRunDialogComponent, {
        ...dsDialogSize('md'),
        data: { workflowId: run.id, namespaceId: run.namespaceId },
      })
      .afterClosed()
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((result: RelaunchRunDialogResult | undefined) => {
        if (result)
          void this.router.navigate(['/sessions', result.workflowId], {
            queryParams: { namespaceId: result.namespaceId },
          })
      })
  }

  protected startRename(currentTitle: string): void {
    this.renameDraft.set(currentTitle)
    this.renaming.set(true)
  }

  protected cancelRename(): void {
    this.renaming.set(false)
    this.renameSubmitted.set(false)
  }

  /** Saves the trimmed name through the store; the edit mode closes once it is accepted. */
  protected saveRename(currentTitle: string): void {
    const id = this.effectiveRunId()
    const name = this.renameDraft().trim()
    if (!id || !name || name === currentTitle.trim() || this.store.renamingRunId()) return
    this.renameSubmitted.set(true)
    this.store.renameRun(id, name, this.currentNamespaceId() || undefined)
  }

  protected selectRoutingStep(stepId: string): void {
    this.pageState.selectStep(stepId)
  }

  protected selectBlock(b: TimelineBlock): void {
    // Build a full selection from the clicked block so that attemptId and
    // caseId are captured alongside the stable stepId.
    // Falls back to the block label as stepId for non-step blocks (e.g.
    // the human request block which carries no stepId).
    this.pageState.selectBlock(b)
  }

  protected caseLink(caseId: string): string {
    return this.pageState.caseLink(caseId)
  }

  /**
   * Resolve the namespace id to pass in AgentOS deep-link URLs.
   *
   * Priority (most reliable → least reliable):
   *  1. `run.namespaceId` — the canonical workstream namespace, always set by
   *     the backend on the workflow snapshot. This is the same namespace used
   *     for all enrichment API calls and is the one AgentOS expects.
   *  2. `agentQuestions[].case.namespaceId` — namespace carried by a projected
   *     question case; only present when questions are active AND the backend
   *     embeds the case object (not always the case).
   *  3. `agentQuestionsError.namespaceId` — namespace surfaced in an error
   *     payload; only present when the question projection failed with details.
   *
   * The previous implementation skipped (1) entirely, causing the link to open
   * AgentOS without a namespace whenever no agent questions were active.
   */
  protected currentNamespaceId(): string {
    return this.pageState.namespaceId()
  }

  /** True when the triggering step of the correction is a human gate: its trigger is a reviewer Reject. */
  private isHumanGate(stepId: string): boolean {
    return this.session()?.routingSteps?.find((step) => step.id === stepId)?.responsibility?.kind === 'human'
  }

  /** The wording of what returned the work: a Reject for a human gate, otherwise the historical FAIL/NEEDS_RESEARCH. */
  protected correctionTrigger(triggeringStepId: string): string {
    return this.isHumanGate(triggeringStepId) ? 'Reject' : 'FAIL/NEEDS_RESEARCH'
  }

  protected correctionHeading(triggeringStepId: string, target: string, cycle: number, max: number): string {
    return this.isHumanGate(triggeringStepId)
      ? `Sent back to ${target} (round ${cycle}/${max})`
      : `Correction cycle ${cycle} of ${max}`
  }

  protected onReply(intent: ReplyIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.replyInteraction(
      id,
      intent.interactionId,
      {
        actionId: intent.actionId,
        text: intent.text,
        expectedRevision: intent.expectedRevision,
      },
      this.currentNamespaceId()
    )
  }

  protected onAgentQuestionAnswered(intent: AgentQuestionAnswerIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.answerAgentQuestion(id, intent.question, intent.answer)
  }

  protected onRetry(intent: RetryIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.retryFailedStep(
      id,
      {
        stepId: intent.stepId,
        expectedRevision: intent.expectedRevision,
        additionalContext: intent.additionalContext,
      },
      this.currentNamespaceId()
    )
  }

  protected onCorrectionDecision(intent: CorrectionDecisionIntent): void {
    const id = this.effectiveRunId()
    if (id) this.store.decideCorrection(id, intent, this.currentNamespaceId())
  }

  protected onSubCaseRetry(intent: RetryIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.retryFailedStepInSubCase(id, intent, this.currentNamespaceId())
  }

  protected onResearchResumption(intent: ResearchResumptionIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.resumeResearch(id, intent, this.currentNamespaceId())
  }

  protected onContinueAgent(intent: ContinueAgentIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.continueAgent(id, intent, this.currentNamespaceId())
  }

  protected onCancelAttempt(intent: CancelIntent): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.cancelAttempt(id, intent.attemptId, {
      expectedRevision: intent.expectedRevision,
      reason: intent.reason,
    })
  }

  protected onContinueCost(): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.continueCost(id)
  }

  protected onStopCost(): void {
    const id = this.effectiveRunId()
    if (!id) return
    this.store.stopCost(id)
  }

  protected onReplyRunEscalation(selectedOption: string): void {
    const parent = this.parentRun()
    const esc = parent?.activeEscalation
    if (!parent || !esc) return
    this.store.replyParentRunEscalation(
      parent.runId,
      esc.escalationId,
      selectedOption,
      undefined,
      parent.namespaceId || this.currentNamespaceId()
    )
  }
}

function capitalizeFirstLetter(value: string): string {
  return value ? value[0]!.toUpperCase() + value.slice(1) : value
}
