import { ChangeDetectionStrategy, Component, computed, input, output, signal } from '@angular/core'
import { MatIconModule } from '@angular/material/icon'
import {
  ButtonDirective,
  ControlDirective,
  FormFieldComponent,
  NoticeComponent,
  SurfaceDirective,
  SurfaceHeaderDirective,
} from '@whoz-oss/design-system'

import {
  AgentQuestion,
  AllowedAction,
  CheckpointCommentRule,
  CorrectionCycle,
  CorrectionDecision,
  HumanInteraction,
  HumanInteractionAction,
  StopFeedback,
  WorkflowBlocker,
} from '../../../core/models'
import { blockerGroupTitle, blockerIcon, classifyBlockers } from '../../../core/blocker-classification'
import { buildAgentOsCaseUrl } from '../../../core/factory.store'
import { linkify } from '../../../core/linkify'
import { StepFeedback } from '../../../core/step-command-feedback'
import { StepContextFormComponent } from '../step-context-form/step-context-form.component'

/** The action types that belong to a correction budget decision card. */
const CORRECTION_ACTION_TYPES: readonly string[] = ['continue_correction', 'stop_correction', 'recheck_ci']

/** Maximum length of the optional guidance, mirrored by the backend. */
const CORRECTION_GUIDANCE_MAX_LENGTH = 4000

export interface CorrectionDecisionIntent {
  interactionId: string
  stepId: string
  expectedRevision: number
  decision: CorrectionDecision
  guidance?: string
}

export interface ReplyIntent {
  interactionId: string
  actionId?: string
  text?: string
  expectedRevision?: number
}

export interface AgentQuestionAnswerIntent {
  question: AgentQuestion
  answer: string
}

export interface RetryIntent {
  stepId: string
  expectedRevision: number
  additionalContext: string
}

export interface ResearchResumptionIntent {
  stepId: string
  expectedRevision: number
  additionalContext: string
}

export interface CancelIntent {
  attemptId: string
  expectedRevision?: number
  reason?: string
}

/** Intent to continue an agent paused on its iteration limit, fenced on the pause event and the attempt revision. */
export interface ContinueAgentIntent {
  stepId: string
  pauseEventId: string
  expectedRevision: number
}

export interface ContinueCostIntent {
  expectedThreshold?: number
}

/**
 * Backend-driven action bar.
 *
 * INVARIANT: every button rendered here exists ONLY because the corresponding
 * action is present in `allowedActions` (the backend's single authority). The
 * component never derives an action, an identity or a revision on its own: it
 * echoes the target ids/revisions carried by the action, and emits intents for
 * the page/store to execute.
 */
@Component({
  selector: 'sf-action-bar',
  imports: [
    ButtonDirective,
    ControlDirective,
    FormFieldComponent,
    MatIconModule,
    NoticeComponent,
    SurfaceDirective,
    SurfaceHeaderDirective,
    StepContextFormComponent,
  ],
  templateUrl: './action-bar.component.html',
  styleUrl: './action-bar.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ActionBarComponent {
  readonly correction = input<CorrectionCycle | undefined>()
  readonly decidingCorrectionInteractionId = input<string | null>(null)
  readonly correctionDecisionFeedback = input<StepFeedback | null>(null)
  readonly correctionDecisionRequested = output<CorrectionDecisionIntent>()
  readonly allowedActions = input<AllowedAction[]>([])
  readonly blockers = input<WorkflowBlocker[]>([])
  readonly interactions = input<HumanInteraction[]>([])
  readonly agentQuestionsInput = input<AgentQuestion[]>([])
  readonly selectedStepId = input<string>('')
  readonly namespaceId = input<string>('')
  readonly agentQuestionsError = input<{
    code: string
    message: string
    caseId?: string
    namespaceId?: string
    workflowId?: string
    stepId?: string
  } | null>(null)
  readonly answeringQuestionId = input<string | null>(null)
  readonly questionFeedback = input<{ interactionId: string; kind: 'conflict' | 'error'; message: string } | null>(null)
  /** The gate and button being sent right now. It only covers the click itself: the server state wins afterwards. */
  readonly replyingInteraction = input<{ interactionId: string; actionId: string } | null>(null)
  readonly replyFeedback = input<{ interactionId: string; kind: 'conflict' | 'error'; message: string } | null>(null)
  readonly resumingResearchStepId = input<string | null>(null)
  readonly retryingStepId = input<string | null>(null)
  readonly retryFeedback = input<StepFeedback | null>(null)
  /** Steps whose agent continuation is in flight; only the matching step's Continue button is disabled. */
  readonly continuingAgentStepIds = input<ReadonlySet<string>>(new Set())
  readonly continueAgentFeedback = input<StepFeedback | null>(null)
  readonly researchResumptionFeedback = input<StepFeedback | null>(null)

  readonly reply = output<ReplyIntent>()
  /** Last refused, unreachable or unconfirmed Stop of this run. */
  readonly stopFeedback = input<StopFeedback | null>(null)
  readonly agentQuestionAnswered = output<AgentQuestionAnswerIntent>()
  readonly retryRequested = output<RetryIntent>()
  readonly subCaseRetryRequested = output<RetryIntent>()
  readonly researchResumptionRequested = output<ResearchResumptionIntent>()
  readonly continueAgentRequested = output<ContinueAgentIntent>()
  readonly cancelAttempt = output<CancelIntent>()
  readonly continueCost = output<ContinueCostIntent>()
  readonly stopCost = output<void>()

  protected readonly guidanceMaxLength = CORRECTION_GUIDANCE_MAX_LENGTH

  protected readonly correctionGroups = computed(() => {
    const order: Record<string, number> = { continue_correction: 0, recheck_ci: 1, stop_correction: 2 }
    const groups = new Map<string, AllowedAction[]>()
    for (const action of this.allowedActions()) {
      if (!action.interactionId || !CORRECTION_ACTION_TYPES.includes(action.type)) continue
      groups.set(action.interactionId, [...(groups.get(action.interactionId) ?? []), action])
    }
    return [...groups.entries()].map(([id, actions]) => ({
      id,
      actions: [...actions].sort((left, right) => (order[left.type] ?? 9) - (order[right.type] ?? 9)),
    }))
  })

  protected correctionBlocker(stepId?: string): string | undefined {
    return this.blockers().find((blocker) => blocker.stepId === stepId && blocker.details === 'CORRECTION_EXHAUSTED')
      ?.label
  }

  protected requestCorrection(action: AllowedAction): void {
    if (!action.interactionId || !action.stepId || action.expectedRevision === undefined) return
    if (this.decidingCorrectionInteractionId()) return
    const decision = action.type as CorrectionDecision
    const guidance = this.draftFor(action.interactionId).trim()
    this.correctionDecisionRequested.emit({
      interactionId: action.interactionId,
      stepId: action.stepId,
      expectedRevision: action.expectedRevision,
      decision,
      ...(decision === 'continue_correction' && guidance ? { guidance } : {}),
    })
  }

  protected readonly replyActions = computed(() =>
    this.allowedActions().filter(
      (action) => action.type === 'reply' && this.interactionFor(action)?.interactionType !== 'agent_question'
    )
  )
  protected readonly agentQuestions = computed(() =>
    this.agentQuestionsInput().filter((question) => !question.answered)
  )
  protected readonly continueAgentActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'continue_agent')
  )
  protected readonly retryActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'retry' && action.stepKind !== 'code')
  )
  protected readonly codeRetryActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'retry' && action.stepKind === 'code')
  )
  protected readonly codeRetryFailureCodes = computed(
    () =>
      new Map(
        this.blockers()
          .filter((blocker) => blocker.code === 'ATTEMPT_FAILED')
          .map((blocker) => [blocker.stepId, blocker.details])
      )
  )
  protected readonly subCaseRetryActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'retry_in_sub_case')
  )
  protected readonly researchResumptionActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'resume_research')
  )
  protected readonly cancelActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'cancel_attempt')
  )
  protected readonly continueCostActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'continue_cost')
  )
  protected readonly stopCostActions = computed(() =>
    this.allowedActions().filter((action) => action.type === 'stop_cost')
  )

  protected readonly hasActions = computed(
    () => this.allowedActions().length > 0 || this.agentQuestions().length > 0 || this.agentQuestionsError() !== null
  )
  protected readonly hasBlockers = computed(() => this.blockers().length > 0)
  protected readonly blockerGroups = computed(() => classifyBlockers(this.blockers()))
  protected readonly blockerIcon = blockerIcon
  protected readonly groupTitle = blockerGroupTitle

  /** Draft texts of the replies and agent questions, keyed by interaction or question id. */
  private readonly drafts = signal<Record<string, string>>({})

  protected draftFor(interactionId: string): string {
    return this.drafts()[interactionId] ?? ''
  }

  protected setDraft(interactionId: string, value: string): void {
    this.drafts.update((current) => ({ ...current, [interactionId]: value }))
  }

  /** Typed handler of the guidance textarea of a correction decision card. */
  protected onGuidanceInput(interactionId: string, event: Event): void {
    this.setDraft(interactionId, (event.target as HTMLTextAreaElement).value)
  }

  protected interactionFor(action: AllowedAction): HumanInteraction | undefined {
    if (!action.interactionId) return undefined
    return this.interactions().find((interaction) => interaction.interactionId === action.interactionId)
  }

  protected supportedQuestion(question: AgentQuestion): boolean {
    return ['FREE_TEXT', 'SINGLE_CHOICE', 'OPEN_CHOICE'].includes(question.questionType ?? '')
  }

  protected caseLink(caseId: string, namespaceId?: string): string {
    const namespace = namespaceId || this.namespaceId()
    return buildAgentOsCaseUrl(caseId, namespace || undefined)
  }

  protected submitAgentQuestion(question: AgentQuestion, choice?: string): void {
    if (!this.supportedQuestion(question) || this.answeringQuestionId()) return
    const answer = (choice ?? this.draftFor(question.questionEventId)).trim()
    if (!answer) return
    if (question.questionType === 'SINGLE_CHOICE' && !question.options?.includes(answer)) return
    this.agentQuestionAnswered.emit({ question, answer })
  }

  protected submitReply(action: AllowedAction, actionId?: string): void {
    if (!action.interactionId || this.replyingInteraction()) return
    const choice = this.interactionFor(action)?.actions?.find((candidate) => candidate.id === actionId)
    const rule = this.commentRule(choice)
    const text = this.draftFor(action.interactionId).trim()
    // A button that takes no comment never sends one, even if the box was filled before.
    if (rule === 'required' && !text) return
    const intent: ReplyIntent = { interactionId: action.interactionId }
    if (actionId) intent.actionId = actionId
    if (text && rule !== 'none') intent.text = text
    if (action.expectedRevision !== undefined) intent.expectedRevision = action.expectedRevision
    this.reply.emit(intent)
  }

  /** The comment rule pinned in the gate; a gate opened before the rules existed takes an optional comment. */
  protected commentRule(choice: HumanInteractionAction | undefined): CheckpointCommentRule {
    return choice?.comment ?? 'optional'
  }

  /** The comment box is hidden when no button of the gate takes a comment. */
  protected showsCommentBox(interaction: HumanInteraction | undefined): boolean {
    const choices = interaction?.actions ?? []
    return choices.length > 0 && choices.some((choice) => this.commentRule(choice) !== 'none')
  }

  protected commentPlaceholder(interaction: HumanInteraction | undefined): string {
    const rules = new Set(
      (interaction?.actions ?? []).map((choice) => this.commentRule(choice)).filter((r) => r !== 'none')
    )
    if (rules.size === 1) return rules.has('required') ? 'Comment (required)' : 'Comment (optional)'
    const required = (interaction?.actions ?? []).filter((choice) => this.commentRule(choice) === 'required')
    return `Comment (required to ${required.map((choice) => choice.label).join(', ')})`
  }

  /** A button is locked while any reply is in flight, or while its required comment is still empty. */
  protected replyDisabled(action: AllowedAction, choice: HumanInteractionAction): boolean {
    if (this.replyingInteraction() !== null) return true
    return this.commentRule(choice) === 'required' && !this.draftFor(action.interactionId ?? '').trim()
  }

  protected isSendingChoice(action: AllowedAction, choice: HumanInteractionAction): boolean {
    const sending = this.replyingInteraction()
    return sending?.interactionId === action.interactionId && sending?.actionId === choice.id
  }

  protected replyFeedbackFor(action: AllowedAction) {
    const feedback = this.replyFeedback()
    return feedback && feedback.interactionId === action.interactionId ? feedback : null
  }

  /** The submitted work shown above the buttons: text split into plain and link segments, never raw HTML. */
  protected readonly segments = linkify

  /** One read-only line for a decision that is recorded and being applied, e.g. "Approved by alice at 14:32...". */
  protected processingLine(blocker: WorkflowBlocker): string {
    const decision = blocker.decision
    if (!decision) return blocker.label
    const who = decision.actorId ? ` by ${decision.actorId}` : ''
    const parsed = decision.decidedAt ? new Date(decision.decidedAt) : null
    const at =
      parsed && !Number.isNaN(parsed.getTime())
        ? ` at ${parsed.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}`
        : ''
    return decision.actionId === 'reject'
      ? decision.targetStepId
        ? `Changes requested${who}${at}. Sending back to ${decision.targetStepId}...`
        : `Rejected${who}${at}. Stopping the run...`
      : `Approved${who}${at}. Starting next step...`
  }

  protected requestRetry(action: AllowedAction, additionalContext: string): void {
    if (!action.stepId || action.expectedRevision === undefined || this.retryingStepId()) return
    this.retryRequested.emit({ stepId: action.stepId, expectedRevision: action.expectedRevision, additionalContext })
  }

  protected requestSubCaseRetry(action: AllowedAction, additionalContext: string): void {
    if (!action.stepId || action.expectedRevision === undefined || this.retryingStepId()) return
    this.subCaseRetryRequested.emit({
      stepId: action.stepId,
      expectedRevision: action.expectedRevision,
      additionalContext,
    })
  }

  protected submitResearchResumption(action: AllowedAction, additionalContext: string): void {
    if (!action.stepId || action.expectedRevision === undefined || this.resumingResearchStepId()) return
    this.researchResumptionRequested.emit({
      stepId: action.stepId,
      expectedRevision: action.expectedRevision,
      additionalContext,
    })
  }

  protected requestContinueAgent(action: AllowedAction): void {
    if (!action.stepId || !action.pauseEventId || action.expectedRevision === undefined) return
    if (this.isContinuingAgent(action)) return
    this.continueAgentRequested.emit({
      stepId: action.stepId,
      pauseEventId: action.pauseEventId,
      expectedRevision: action.expectedRevision,
    })
  }

  /** True while the continuation of THIS action's step is in flight (another step's request never matters). */
  protected isContinuingAgent(action: AllowedAction): boolean {
    return !!action.stepId && this.continuingAgentStepIds().has(action.stepId)
  }

  /** Backend explanation of the iteration-limit pause of the action's step, with a generic fallback. */
  protected continueAgentExplanation(action: AllowedAction): string {
    const blocker = this.blockers().find(
      (candidate) => candidate.stepId === action.stepId && candidate.details === 'MAX_ITERATIONS_REACHED'
    )
    return blocker?.label ?? 'The agent is paused. Continue to let it finish.'
  }

  protected requestCancel(action: AllowedAction): void {
    if (!action.attemptId) return
    const intent: CancelIntent = { attemptId: action.attemptId }
    if (action.expectedRevision !== undefined) intent.expectedRevision = action.expectedRevision
    this.cancelAttempt.emit(intent)
  }

  protected triggerContinueCost(): void {
    this.continueCost.emit({})
  }

  protected triggerStopCost(): void {
    this.stopCost.emit()
  }
}
