import { formatDate } from '@angular/common'
import { buildAgentOsCaseUrl } from '../../../core/factory.store'
import { AllowedActionType, FactoryRun, PhaseSegment, SessionDetail, StopFeedback } from '../../../core/models'
import { formatDuration, formatTokens, formatUsd } from '../../../shared/pipes/format.pipes'
import { RunSegment, RunSegmentState } from '../../../shared/ui/run-progress.component'
import { RUN_STATUS_LABELS, RunStatusKey, runStatusKey } from '../run-status-filter'

export type { RunSegment, RunSegmentState }

/** The single tone of a card, derived from its state. */
export type RunCardTone = 'accent' | 'amber' | 'red' | 'green' | 'neutral'

export type RunCardContextualAction =
  /** Navigates to the run page, where the backend-allowed decision/reply controls live. */
  | { kind: 'attention'; label: 'Reply' | 'Decide' }
  | { kind: 'emit'; action: 'stop' | 'relaunch' | 'restore'; label: string }

export type RunCardMenuItem = 'trace' | 'relaunch' | 'copy-id' | 'remove'

export interface RunCardReason {
  kind: 'stop' | 'failure' | 'budget' | 'question'
  text: string
}

export interface RunCardView {
  statusKey: RunStatusKey
  tone: RunCardTone
  stateIcon: string
  stateLabel: string
  spinning: boolean
  /** "3/5 implement" */
  stepLabel?: string
  /** ISO creation date, rendered through the `relativeTime` pipe (the age itself is not part of the view). */
  createdAt?: string
  /** Absolute date for the tooltip. */
  createdAtTitle?: string
  segments: RunSegment[]
  /** Accessible name of the progress bar. */
  progressLabel: string
  reason?: RunCardReason
  /** [ticket › branch, workflow type, cost, duration]; a missing ticket/branch or workflow type is omitted. */
  meta: string[]
  /** Tooltip of the meta line: tokens (never the namespace id). */
  metaTitle: string
  conversationUrl: string | null
  contextualAction?: RunCardContextualAction
  /** Items of the ⋮ menu; empty for a destroyed run. */
  menuItems: RunCardMenuItem[]
}

interface StatePresentation {
  tone: RunCardTone
  icon: string
}

const STATE_PRESENTATION: Record<RunStatusKey, StatePresentation> = {
  running: { tone: 'accent', icon: 'progress_activity' },
  waiting_human: { tone: 'amber', icon: 'person_alert' },
  blocked: { tone: 'amber', icon: 'block' },
  failed: { tone: 'red', icon: 'close' },
  succeeded: { tone: 'green', icon: 'check' },
  pending: { tone: 'neutral', icon: 'schedule' },
  destroyed: { tone: 'neutral', icon: 'delete' },
}

const NEEDS_YOU_LABEL = 'Needs you'

const STEP_STATUS_LABELS: Record<PhaseSegment['status'], string> = {
  done: 'completed',
  failed: 'failed',
  blocked: 'blocked',
  indeterminate: 'indeterminate',
  cancelled: 'cancelled',
  running: 'running',
  waiting_human: 'waiting for human',
  waiting_external: 'polling an external condition',
  pending: 'waiting',
  skipped: 'skipped, not executed',
}

/** Steps that are the current focus of the run: the bar highlights them and the state line names the first one. */
const CURRENT_STEP_STATUSES: ReadonlySet<PhaseSegment['status']> = new Set([
  'running',
  'waiting_human',
  'waiting_external',
  'blocked',
  'failed',
  'indeterminate',
])

/** Backend-allowed actions that mean "a human must decide or answer" (the run page renders their controls). */
const HUMAN_DECISION_ACTIONS: ReadonlySet<AllowedActionType> = new Set([
  'reply',
  'continue_correction',
  'stop_correction',
  'recheck_ci',
  'resume_research',
  'continue_agent',
  'continue_cost',
  'stop_cost',
])

function segmentState(status: PhaseSegment['status']): RunSegmentState {
  if (status === 'done') return 'done'
  if (status === 'skipped') return 'skipped'
  return CURRENT_STEP_STATUSES.has(status) ? 'current' : 'todo'
}

function segmentLabel(phase: PhaseSegment): string {
  // Prefer the readable name (from the backend, or a synthetic label) over the raw id key.
  return `${phase.label ?? phase.key}: ${STEP_STATUS_LABELS[phase.status]}`
}

function absoluteDate(iso: string): string | undefined {
  return Number.isNaN(Date.parse(iso)) ? undefined : formatDate(iso, "MMM d, yyyy 'at' HH:mm", 'en-US')
}

function computeReason(
  run: FactoryRun,
  statusKey: RunStatusKey,
  session: SessionDetail | undefined,
  stopFeedback: StopFeedback | null | undefined
): RunCardReason | undefined {
  if (stopFeedback) return { kind: 'stop', text: stopFeedback.message }
  const summary = run.run
  if (summary?.failureReason) return { kind: 'failure', text: summary.failureReason }
  const exhausted = summary?.correctionExhausted
  if (exhausted) {
    return {
      kind: 'budget',
      text: `Correction budget exhausted (${exhausted.cycleNumber}/${exhausted.maxCycles}) · decision required · ${exhausted.triggeringStepId}`,
    }
  }
  if (statusKey === 'waiting_human') {
    const question = unansweredQuestion(session)
    if (question) return { kind: 'question', text: question }
  }
  return undefined
}

function unansweredQuestion(session: SessionDetail | undefined): string | undefined {
  return session?.agentQuestions?.find((candidate) => !candidate.answered && candidate.question)?.question
}

/** Ticket, then the branch only when it differs from the ticket (the mapper defaults branch to the ticket). */
function ticketAndBranch(run: FactoryRun): string | undefined {
  const ticket = run.ticket?.trim() || undefined
  const branch = run.branch?.trim() || undefined
  if (ticket && branch && branch !== ticket) return `${ticket} › ${branch}`
  return ticket ?? branch
}

function computeMeta(run: FactoryRun, statusKey: RunStatusKey): string[] {
  const summary = run.run
  const knownCost = summary ? summary.costUsd : run.costUsd
  // A removed run keeps the final cost of its teardown when one is known.
  const cost = statusKey === 'destroyed' && run.finalCostUsd != null ? run.finalCostUsd : knownCost
  // `null` (completeness unknown) must reach the formatter unchanged so the `?` marker survives.
  const unknownCostCount = summary ? summary.unknownCostCount : 0
  const durationSec = summary?.durationSec ?? run.durationSec
  const location = ticketAndBranch(run)
  return [
    ...(location ? [location] : []),
    ...(run.workflowType ? [run.workflowType] : []),
    formatUsd(cost, 2, unknownCostCount),
    formatDuration(durationSec),
  ]
}

function computeMetaTitle(run: FactoryRun): string {
  const tokens = run.run ? run.run.tokens : run.tokens
  return `Tokens: ${formatTokens(tokens)}`
}

function isKillUnconfirmed(session: SessionDetail | undefined): boolean {
  return Boolean(session?.blockers?.some((blocker) => blocker.code === 'AGENT_KILL_UNCONFIRMED'))
}

function needsHumanAttention(
  statusKey: RunStatusKey,
  session: SessionDetail | undefined
): 'Reply' | 'Decide' | undefined {
  if (statusKey !== 'waiting_human') return undefined
  const actions = session?.allowedActions ?? []
  const hasReply = Boolean(unansweredQuestion(session)) || actions.some((action) => action.type === 'reply')
  if (hasReply) return 'Reply'
  return actions.some((action) => HUMAN_DECISION_ACTIONS.has(action.type)) ? 'Decide' : undefined
}

/**
 * Everything the run card shows or decides, as a pure function of the run, its loaded session and the last Stop
 * feedback. The component only lays it out.
 *
 * The Stop (backend authority: an active attempt must be resolvable) and Relaunch eligibility rules are the ones the
 * card has always had; Reply / Decide is offered only when the backend exposes an unanswered question or an allowed
 * decision, and merely navigates to the run page.
 */
export function toRunCardView(
  run: FactoryRun,
  session?: SessionDetail,
  stopFeedback?: StopFeedback | null
): RunCardView {
  const statusKey = runStatusKey(run)
  const destroyed = statusKey === 'destroyed'
  const presentation = STATE_PRESENTATION[statusKey]
  const needsYou = !destroyed && Boolean(run.run?.correctionExhausted)

  const phases = run.run?.phases ?? run.phases
  const currentIndex = phases.findIndex((phase) => CURRENT_STEP_STATUSES.has(phase.status))
  const currentPhase = currentIndex >= 0 ? phases[currentIndex] : undefined
  const segments: RunSegment[] = phases.map((phase) => ({
    key: phase.key,
    state: segmentState(phase.status),
    label: segmentLabel(phase),
  }))

  const canStop = !destroyed && Boolean(run.id) && Boolean(session?.activeAttemptId)
  const stopLabel = stopFeedback?.kind === 'unconfirmed' || isKillUnconfirmed(session) ? 'Retry stop' : 'Stop'
  const canRelaunch = Boolean(run.governed) && !run.parentRunId && !destroyed
  const attention = needsHumanAttention(statusKey, session)

  let contextualAction: RunCardContextualAction | undefined
  if (destroyed) contextualAction = { kind: 'emit', action: 'restore', label: 'Restore' }
  else if (attention) contextualAction = { kind: 'attention', label: attention }
  else if (canStop) contextualAction = { kind: 'emit', action: 'stop', label: stopLabel }
  else if (statusKey === 'failed' && canRelaunch) {
    contextualAction = { kind: 'emit', action: 'relaunch', label: 'Relaunch' }
  }
  const relaunchIsContextual = contextualAction?.kind === 'emit' && contextualAction.action === 'relaunch'

  const caseId = run.mainCaseId ?? run.controllerCaseId
  const menuItems: RunCardMenuItem[] = destroyed
    ? []
    : ['trace', ...(canRelaunch && !relaunchIsContextual ? (['relaunch'] as const) : []), 'copy-id', 'remove']
  const stepLabel = currentPhase
    ? `${currentIndex + 1}/${phases.length} ${currentPhase.label ?? currentPhase.key}`
    : undefined
  // An exhausted budget waits for a human decision: it must not keep the spinner of a running run.
  const spinning = statusKey === 'running' && !needsYou

  return {
    statusKey,
    tone: needsYou ? 'amber' : presentation.tone,
    stateIcon: needsYou ? 'person_alert' : presentation.icon,
    stateLabel: needsYou ? NEEDS_YOU_LABEL : RUN_STATUS_LABELS[statusKey],
    spinning,
    ...(stepLabel ? { stepLabel } : {}),
    ...(run.createdAt ? { createdAt: run.createdAt, createdAtTitle: absoluteDate(run.createdAt) } : {}),
    segments,
    progressLabel: segments.length === 0 ? 'No steps' : `Steps: ${segments.map((segment) => segment.label).join(', ')}`,
    reason: computeReason(run, statusKey, session, stopFeedback),
    meta: computeMeta(run, statusKey),
    metaTitle: computeMetaTitle(run),
    conversationUrl: caseId ? buildAgentOsCaseUrl(caseId, run.namespaceId) : null,
    contextualAction,
    menuItems,
  }
}
