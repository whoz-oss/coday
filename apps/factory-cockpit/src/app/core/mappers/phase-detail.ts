/**
 * Phase detail construction: builds the detail panel content for the active
 * or a specific step. Eliminates the duplication between buildPhaseDetail
 * and buildPhaseDetailForStep by using an optional targetStepId parameter.
 */

import {
  AgentAttempt,
  HumanInteraction,
  HumanWait,
  PhaseDetail,
  PhaseSection,
  PhaseSectionItem,
  RunEvent,
  RunEventType,
  RunStatus,
} from '../models'
import { asObject, getString, formatClock } from './utils'
import { classifyActorKind, actorName, resolveStepState, stepDurationSec } from './step-classification'
import { mapWorkflowStateToRunStatus } from './timeline'

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function pickCurrentAttempt(stepAttempts: AgentAttempt[]): AgentAttempt | undefined {
  if (stepAttempts.length === 0) return undefined
  return stepAttempts.reduce((latest, attempt) => (attempt.attemptNumber >= latest.attemptNumber ? attempt : latest))
}

function interactionToItems(interactions: HumanInteraction[]): PhaseSectionItem[] {
  return interactions.map((interaction) => {
    const item: PhaseSectionItem = { title: interaction.interactionType, status: interaction.status }
    if (interaction.prompt) item.subtitle = interaction.prompt
    if (interaction.actions) item.actions = interaction.actions
    return item
  })
}

function evidenceToItems(evidenceItems: unknown[]): PhaseSectionItem[] {
  return evidenceItems.map((entry, index) => {
    const obj = asObject(entry) ?? {}
    const facts = asObject(obj['facts']) ?? {}
    const kind = getString(obj, 'kind') ?? getString(obj, 'evidenceId') ?? `output-${index + 1}`
    if (kind === CI_CHECKS_KIND) return ciChecksToItem(obj, facts)
    const item: PhaseSectionItem = { title: kind }
    const outcome = getString(obj, 'outcome')
    if (outcome) item.status = outcome
    const message = getString(facts, 'message') ?? getString(facts, 'text') ?? getString(facts, 'summary') ?? outcome
    if (message) item.subtitle = message
    return item
  })
}

const CI_CHECKS_KIND = 'ci-checks'
const SHORT_SHA = 8
const MAX_CI_FAILED_NAMES = 20
const MERGE_CONFLICT_CATEGORY = 'merge_conflict'

/**
 * Machine-readable wait / verdict categories produced by the `github-pr-checks` step (WZ-36790),
 * with the label the cockpit displays. An unknown code is displayed raw.
 */
export const WAIT_CATEGORY_LABELS: Readonly<Record<string, string>> = {
  merge_conflict: 'Merge conflicts to resolve',
  ci_failed: 'CI checks failed',
  approval_required: 'Approval awaited',
  github_computing: 'GitHub state being computed',
  ci_running: 'CI checks running',
  github_unavailable: 'GitHub temporarily unavailable',
}

export function waitCategoryLabel(code: string): string {
  // Own keys only: a code such as `constructor` must be displayed raw.
  return Object.entries(WAIT_CATEGORY_LABELS).find(([key]) => key === code)?.[1] ?? code
}

function stringList(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) return undefined
  return value.filter((entry): entry is string => typeof entry === 'string' && entry.length > 0)
}

/**
 * Verdict, PR, wait category, failure reasons, conflict refs and failed check names of a `ci-checks` evidence.
 * The log excerpts are never read here.
 */
function ciChecksFacts(obj: Record<string, unknown>, facts: Record<string, unknown>) {
  const verdict = getString(facts, 'verdict') ?? getString(obj, 'outcome') ?? 'pending'
  const prNumber = typeof facts['prNumber'] === 'number' ? facts['prNumber'] : undefined
  const headSha = getString(facts, 'headSha')
  const failed = (Array.isArray(facts['failedChecks']) ? facts['failedChecks'] : [])
    .map((raw) => asObject(raw))
    .filter((check): check is Record<string, unknown> => check !== undefined && getString(check, 'name') !== undefined)
    .slice(0, MAX_CI_FAILED_NAMES)
    .map((check) => ({ name: getString(check, 'name') ?? '', conclusion: getString(check, 'conclusion') }))
  const category = getString(facts, 'category')
  // Legacy evidence carries no `failureReasons`: a failed verdict then means a red CI, shown exactly as before.
  const recordedReasons = verdict === 'failed' ? stringList(facts['failureReasons']) : undefined
  const failureReasons = recordedReasons ?? (verdict === 'failed' ? ['ci_failed'] : [])
  const conflictFacts = asObject(facts['conflict'])
  const conflict = {
    headRef: getString(conflictFacts, 'headRef'),
    baseRef: getString(conflictFacts, 'baseRef'),
    baseSha: getString(conflictFacts, 'baseSha'),
  }
  return { verdict, prNumber, headSha, failed, category, recordedReasons, failureReasons, conflict }
}

function mergeConflictLine(conflict: { headRef?: string; baseRef?: string; baseSha?: string }): string {
  const label = waitCategoryLabel(MERGE_CONFLICT_CATEGORY)
  if (!conflict.headRef || !conflict.baseRef) return label
  const base = conflict.baseSha ? ` (${conflict.baseSha.slice(0, SHORT_SHA)})` : ''
  return `${label}: ${conflict.headRef} ← ${conflict.baseRef}${base}`
}

function ciChecksToItem(obj: Record<string, unknown>, facts: Record<string, unknown>): PhaseSectionItem {
  const { verdict, prNumber, headSha, failed, category, recordedReasons, failureReasons, conflict } = ciChecksFacts(
    obj,
    facts
  )
  const item: PhaseSectionItem = { title: 'CI checks', status: verdict }
  const waitLabel =
    verdict === 'failed'
      ? recordedReasons?.map(waitCategoryLabel).join(', ')
      : category
        ? waitCategoryLabel(category)
        : undefined
  const subtitle = [
    prNumber !== undefined ? `PR #${prNumber}` : undefined,
    headSha?.slice(0, SHORT_SHA),
    waitLabel || undefined,
  ]
    .filter((part): part is string => part !== undefined)
    .join(' · ')
  if (subtitle) item.subtitle = subtitle
  const lines = failed.map((check) => (check.conclusion ? `${check.name}: ${check.conclusion}` : check.name))
  if (failureReasons.includes(MERGE_CONFLICT_CATEGORY)) lines.unshift(mergeConflictLine(conflict))
  if (lines.length > 0) item.details = lines.join('\n')
  return item
}

/** One short line per `ci-checks` evidence; the failure log excerpts are deliberately not inlined. */
function ciChecksEventText(obj: Record<string, unknown>, facts: Record<string, unknown>): string {
  const { verdict, prNumber, failed, category, failureReasons } = ciChecksFacts(obj, facts)
  const head = `CI checks ${verdict}${prNumber !== undefined ? ` on PR #${prNumber}` : ''}`
  const names = failed.map((check) => check.name).join(', ')
  if (verdict === 'failed' && failureReasons.includes(MERGE_CONFLICT_CATEGORY)) {
    const reason = waitCategoryLabel(MERGE_CONFLICT_CATEGORY)
    return `${head}: ${reason}${names ? `; ${names}` : ''}`
  }
  if (verdict !== 'failed' && category) return `${head}: ${waitCategoryLabel(category)}`
  return names ? `${head}: ${names}` : head
}

/** Polling state of a step parked in `waiting_external` (CI checks, agent IN_PROGRESS). */
export function buildExternalWaitSection(obj: Record<string, unknown>): PhaseSection | null {
  const poll = asObject(obj['poll'])
  if (!poll) return null
  const items: PhaseSectionItem[] = []
  const count = poll['pollCount']
  if (typeof count === 'number') items.push({ title: 'Poll', subtitle: `#${count}` })
  const lastPollAt = getString(poll, 'lastPollAt')
  if (lastPollAt) items.push({ title: 'Last check', subtitle: lastPollAt })
  const nextPollAt = getString(poll, 'nextPollAt')
  if (nextPollAt) items.push({ title: 'Next check', subtitle: nextPollAt })
  const deadlineAt = getString(poll, 'deadlineAt')
  if (deadlineAt) items.push({ title: 'Deadline', subtitle: deadlineAt })
  const category = getString(poll, 'category')
  if (category) items.push({ title: 'Waiting on', subtitle: waitCategoryLabel(category) })
  const reason = getString(poll, 'reason')
  if (reason) items.push({ title: 'Reason', subtitle: reason })
  const source = getString(poll, 'source')
  if (source) items.push({ title: 'Source', subtitle: source })
  return { label: 'External wait', items }
}

/** Presentation of routing facts; status codes remain machine-readable. */
export function buildRoutingSection(obj: Record<string, unknown>): PhaseSection | null {
  const decision = asObject(obj['decision'])
  const accepted = asObject(obj['routeDecision'])
  const activation = getString(obj, 'activation')
  const join = getString(obj, 'join')
  if (!decision && !accepted && !activation && !join) return null

  const items: PhaseSectionItem[] = []
  if (decision) {
    const mode = getString(decision, 'mode')
    items.push({ title: 'Selection mode', subtitle: mode === 'single' ? 'One route' : 'One or more routes' })
    const routes = Array.isArray(decision['routes']) ? decision['routes'] : []
    const selectedRoutes = accepted?.['selectedRoutes']
    const selected = Array.isArray(selectedRoutes) ? selectedRoutes : []
    for (const raw of routes) {
      const route = asObject(raw)
      const name = getString(route, 'name') ?? '?'
      let status = 'undecided'
      if (accepted) status = selected.includes(name) ? 'selected' : 'not_selected'
      items.push({ title: name, subtitle: getString(route, 'target'), status })
    }
  }
  if (activation) {
    items.push({
      title: 'Activation',
      subtitle: activation === 'selected' ? 'Selected' : 'Not selected',
      status: getString(obj, 'status'),
    })
    items.push({ title: 'Executed', subtitle: obj['executed'] === true ? 'Yes' : 'No' })
  }
  if (join) items.push({ title: 'Convergence decision', subtitle: join })
  if (accepted) {
    items.push({ title: 'Selected attempt', subtitle: getString(accepted, 'attemptId') })
    items.push({ title: 'Selected result', subtitle: getString(accepted, 'resultId') })
  }
  return { label: 'Conditional routing', items }
}

/** Configured prose only; never reconstruct an attempt's dispatched mandate. */
export function stepContractSections(step: Record<string, unknown>): PhaseSection[] {
  const mission = getString(step, 'mission')
  if (!mission) {
    return [
      {
        label: 'Preparation / Mission / Deliverables',
        body: 'No configured step contract is recorded. Consult the attempt mandate for instructions actually dispatched.',
      },
    ]
  }
  const lines = (value: unknown): string =>
    Array.isArray(value)
      ? value
          .filter((line): line is string => typeof line === 'string')
          .map((line) => `• ${line}`)
          .join('\n') || 'No configured requirements.'
      : 'Not recorded'
  return [
    { label: 'Preparation (configured)', body: lines(step['entry']) },
    { label: 'Mission (configured)', body: mission },
    { label: 'Deliverables (configured)', body: lines(step['exit']) },
  ]
}

// ---------------------------------------------------------------------------
// Core builder
// ---------------------------------------------------------------------------

export interface LaunchRequestDetailInput {
  title: string
  createdAt: string
  namespaceId?: string
  workflowId: string
  workflowType?: string
  author?: string
  text?: string
}

export function buildHumanWaitDetail(wait: HumanWait, frozenOpenWaitEndMs?: number): PhaseDetail {
  const waiting = wait.state === 'waiting'
  const answered = wait.state === 'answered'
  const unconfirmed = waiting && frozenOpenWaitEndMs !== undefined
  const endMs = waiting ? (frozenOpenWaitEndMs ?? Date.now()) : Date.parse(wait.endedAt ?? '')
  const attempt = `#${wait.attemptNumber}`
  const state = unconfirmed
    ? 'awaiting answer (not confirmed)'
    : waiting
      ? 'awaiting answer'
      : answered
        ? 'answered'
        : 'interrupted without answer'
  return {
    name: `Awaiting answer · ${wait.agentName}`,
    stepId: wait.stepId,
    stepStatus: waiting ? 'waiting_human' : answered ? 'completed' : 'cancelled',
    status: waiting ? 'running' : 'succeeded',
    durationSec: Number.isFinite(endMs) ? Math.max(Math.round((endMs - Date.parse(wait.startedAt)) / 1000), 0) : 0,
    owner: 'engineer',
    kind: 'human wait',
    attempt,
    agentName: wait.agentName,
    caseId: wait.caseId,
    sections: [
      { label: 'Question', body: wait.question || 'No question text recorded.' },
      {
        label: 'Wait',
        items: [
          { title: 'State', subtitle: state },
          { title: 'Asked at', subtitle: wait.startedAt },
          { title: answered ? 'Answered at' : 'Ended at', subtitle: wait.endedAt ?? 'Not recorded' },
          { title: 'Agent', subtitle: wait.agentName },
          { title: 'Step', subtitle: wait.stepId },
          { title: 'Attempt', subtitle: attempt },
          { title: 'Case', subtitle: wait.caseId },
          ...(wait.executionId ? [{ title: 'Execution', subtitle: wait.executionId }] : []),
        ],
      },
    ],
  }
}

/** Build the real run-creation request detail without borrowing step/attempt data. */
export function buildLaunchRequestDetail(input: LaunchRequestDetailInput): PhaseDetail {
  const identityItems: PhaseSectionItem[] = [
    { title: 'Type', subtitle: 'launch request' },
    { title: 'Run', subtitle: input.title },
    { title: 'Created', subtitle: input.createdAt },
    { title: 'Namespace', subtitle: input.namespaceId ?? 'Not recorded' },
    { title: 'Workflow', subtitle: input.workflowType ?? input.workflowId },
    { title: 'Author', subtitle: input.author ?? 'Not recorded' },
  ]
  return {
    name: input.title,
    status: 'succeeded',
    stepStatus: 'completed',
    durationSec: 0,
    owner: input.author ?? 'Not recorded',
    kind: 'launch request',
    attempt: '—',
    sections: [
      { label: 'Launch request', items: identityItems },
      { label: 'Initial comment', body: input.text ?? 'No initial comment recorded.' },
    ],
  }
}

/**
 * Build a {@link PhaseDetail} for a step.
 *
 * When `targetStepId` is provided, the detail is built for that specific step.
 * When omitted, the "active" step (running/waiting_human/ready or last) is used.
 * Falls back to the active step when the target is not found.
 */
export function buildPhaseDetail(
  steps: unknown[],
  fallbackStatus: RunStatus,
  interactions: HumanInteraction[] = [],
  attempts: AgentAttempt[] = [],
  evidenceItems: unknown[] = [],
  targetStepId?: string,
  targetAttemptId?: string,
  attemptsLoadError?: string
): PhaseDetail {
  // Resolve the target step
  let active: unknown
  if (targetStepId) {
    active = steps.find((step) => {
      const obj = asObject(step)
      return getString(obj, 'id') === targetStepId || getString(obj, 'key') === targetStepId
    })
  }
  // Fall back to the "active" step (running/waiting_human/ready) or the last one
  if (!active) {
    active =
      steps.find((step) => ['running', 'waiting_human', 'ready'].includes(resolveStepState(step))) ??
      steps[steps.length - 1]
  }

  const obj = asObject(active) ?? {}
  const responsibility = asObject(obj['responsibility'])
  const duration = stepDurationSec(obj) ?? 0
  const description = getString(obj, 'description')
  const stepId = getString(obj, 'id') ?? getString(obj, 'key')
  const owner = getString(responsibility, 'name') ?? actorName(obj)
  const kind = getString(responsibility, 'kind') ?? classifyActorKind(obj)

  const stepAttempts = stepId ? attempts.filter((attempt) => attempt.stepId === stepId) : []
  const currentAttempt = targetAttemptId
    ? stepAttempts.find((attempt) => attempt.attemptId === targetAttemptId)
    : pickCurrentAttempt(stepAttempts)

  const detail: PhaseDetail = {
    name: getString(obj, 'name') ?? getString(obj, 'id') ?? 'phase',
    status: getString(obj, 'status') ? mapWorkflowStateToRunStatus(getString(obj, 'status'), [obj]) : fallbackStatus,
    stepStatus: resolveStepState(obj),
    durationSec: Math.round(duration),
    owner,
    kind,
    attempt: 'No attempt recorded',
    ...(attemptsLoadError ? { attemptsLoadError } : {}),
    sections: [],
  }

  if (stepId) detail.stepId = stepId

  if (stepAttempts.length > 0 && currentAttempt) {
    detail.attempt = `${currentAttempt.attemptNumber}/${stepAttempts.length}`
    detail.currentAttemptNumber = currentAttempt.attemptNumber
    detail.totalAttempts = stepAttempts.length
    detail.attempts = stepAttempts
    detail.agentName = currentAttempt.agentName
    detail.attemptStatus = currentAttempt.status
    detail.caseId = currentAttempt.caseId
    if (currentAttempt.failureCode) detail.failureCode = currentAttempt.failureCode
  } else {
    detail.attempt = attemptsLoadError
      ? 'Attempts unavailable'
      : ['pending', 'ready'].includes(detail.stepStatus)
        ? 'Not dispatched'
        : 'No attempt recorded'
  }

  // Gates
  const stepInteractions = stepId ? interactions.filter((interaction) => interaction.stepId === stepId) : interactions
  const gates: PhaseSection = {
    label: 'Validations',
    count: stepInteractions.length,
    items: interactionToItems(stepInteractions),
  }
  if (stepInteractions.length === 0) gates.body = 'No interaction validation recorded for this phase.'

  // Sorties
  const stepEvidence = evidenceItems.filter((entry) => {
    const evidenceObj = asObject(entry) ?? {}
    const evidenceStepId = getString(evidenceObj, 'stepId')
    const evidenceId = getString(evidenceObj, 'evidenceId') ?? getString(evidenceObj, 'id')
    const matchesStep = stepId !== undefined && evidenceStepId === stepId
    const matchesAttempt =
      currentAttempt?.resultEvidenceId !== undefined && evidenceId === currentAttempt.resultEvidenceId
    return matchesStep || matchesAttempt
  })
  const outputs: PhaseSection = { label: 'Outputs', count: stepEvidence.length, items: evidenceToItems(stepEvidence) }
  if (stepEvidence.length === 0) outputs.body = 'No output recorded for this phase.'

  // Agent configuration
  const agentItems: PhaseSectionItem[] = []
  if (detail.agentName ?? owner) agentItems.push({ title: 'Agent', subtitle: detail.agentName ?? owner })
  if (owner) agentItems.push({ title: 'Role', subtitle: `${owner} (${kind})` })
  if (detail.caseId) agentItems.push({ title: 'Case', subtitle: detail.caseId })
  if (detail.totalAttempts) agentItems.push({ title: 'Attempts', subtitle: detail.attempt })
  const agentConfig: PhaseSection = { label: 'Agent configuration', items: agentItems }
  if (agentItems.length === 0) agentConfig.body = 'No agent configuration recorded.'

  detail.sections = [...stepContractSections(obj), gates, outputs, agentConfig]
  const externalWait = buildExternalWaitSection(obj)
  if (externalWait) detail.sections.unshift(externalWait)
  const routing = buildRoutingSection(obj)
  if (routing) detail.sections.unshift(routing)
  if (description) detail.sections.push({ label: 'Description', body: description })
  detail.sections.push(
    {
      label: 'Attempt mandate',
      notAvailable: !currentAttempt?.effectiveMandate,
      body: currentAttempt
        ? (currentAttempt.effectiveMandate ?? 'Not recorded for this attempt.')
        : attemptsLoadError
          ? 'Unavailable because attempts could not be loaded.'
          : detail.attempt === 'Not dispatched'
            ? 'No attempt has been dispatched for this step.'
            : 'No attempt is recorded for this step.',
    },
    {
      label: 'Resolved LLM model',
      notAvailable: !currentAttempt?.resolvedModel,
      body: currentAttempt?.resolvedModel
        ? `${currentAttempt.resolvedModel.provider} / ${currentAttempt.resolvedModel.model}`
        : currentAttempt
          ? 'Not recorded for this attempt.'
          : 'No attempt is available to resolve a model.',
    }
  )

  return detail
}

/**
 * Build a map from stepId to {@link PhaseDetail} for every step in the projection.
 * Used so the session-page can display the correct detail panel for any selected step.
 */
export function mapProjectionToPhaseByStepId(
  steps: unknown[],
  fallbackStatus: RunStatus,
  interactions: HumanInteraction[] = [],
  attempts: AgentAttempt[] = [],
  evidenceItems: unknown[] = [],
  attemptsLoadError?: string
): Map<string, PhaseDetail> {
  const result = new Map<string, PhaseDetail>()
  for (const step of steps) {
    const obj = asObject(step)
    const stepId = getString(obj, 'id') ?? getString(obj, 'key')
    if (!stepId) continue
    result.set(
      stepId,
      buildPhaseDetail(
        steps,
        fallbackStatus,
        interactions,
        attempts,
        evidenceItems,
        stepId,
        undefined,
        attemptsLoadError
      )
    )
  }
  return result
}

/** Build exact attempt details without falling back to another attempt. */
export function mapProjectionToPhaseByAttemptId(
  steps: unknown[],
  fallbackStatus: RunStatus,
  interactions: HumanInteraction[] = [],
  attempts: AgentAttempt[] = [],
  evidenceItems: unknown[] = [],
  attemptsLoadError?: string
): Map<string, PhaseDetail> {
  const result = new Map<string, PhaseDetail>()
  for (const attempt of attempts) {
    if (!attempt.attemptId || !attempt.stepId) continue
    result.set(
      attempt.attemptId,
      buildPhaseDetail(
        steps,
        fallbackStatus,
        interactions,
        attempts,
        evidenceItems,
        attempt.stepId,
        attempt.attemptId,
        attemptsLoadError
      )
    )
  }
  return result
}

// ---------------------------------------------------------------------------
// Events (needed by workflow.ts)
// ---------------------------------------------------------------------------

function eventTypeFor(kind: string): RunEventType {
  const normalized = kind.toLowerCase()
  if (normalized.includes('tool')) return 'tool_call'
  if (normalized.includes('think')) return 'thinking'
  if (normalized.includes('human') || normalized.includes('decision') || normalized.includes('agent'))
    return 'agent_message'
  if (normalized.includes('phase')) return 'phase_start'
  return 'log'
}

const MAX_EVENT_TEXT = 2_000
const MAX_COMMAND = 2_048
const MAX_STREAM = 8_192
const MAX_TASKS = 20
const ANSI =
  /[\u001B\u009B][[\]()#;?]*(?:(?:(?:[a-zA-Z\d]*(?:;[-a-zA-Z\d/#&.:=?%@~_]+)*)?\u0007)|(?:(?:\d{1,4}(?:[;:]\d{0,4})*)?[\dA-PR-TZcf-nq-uy=><~]))/g

function clean(value: unknown, limit: number): string | undefined {
  if (typeof value !== 'string') return undefined
  return value
    .replace(ANSI, '')
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, '')
    .slice(0, limit)
}

function streamFact(value: unknown): { excerpt: string; truncated: boolean; sha256?: string } | undefined {
  if (typeof value === 'string')
    return { excerpt: clean(value, MAX_STREAM) ?? '', truncated: value.length > MAX_STREAM }
  const obj = asObject(value)
  if (!obj) return undefined
  const source = typeof obj['excerpt'] === 'string' ? obj['excerpt'] : ''
  const excerpt = clean(source, MAX_STREAM) ?? ''
  const result: { excerpt: string; truncated: boolean; sha256?: string } = {
    excerpt,
    truncated: obj['truncated'] === true || source.length > MAX_STREAM,
  }
  const hash = clean(obj['sha256'], 128)
  if (hash) result.sha256 = hash
  return result
}

function failedNxTasks(...streams: Array<{ excerpt: string } | undefined>): string[] {
  const output = streams.map((stream) => stream?.excerpt ?? '').join('\n')
  const found = new Set<string>()
  const patterns = [/Running target \S+ for project ([A-Za-z0-9._-]+) failed/gi, /Failed tasks?:\s*([^\n]+)/gi]
  for (const pattern of patterns) {
    for (const match of output.matchAll(pattern)) {
      clean(match[1], 256)
        ?.split(/[,\s]+/)
        .filter(Boolean)
        .forEach((task) => found.add(task))
      if (found.size >= MAX_TASKS) break
    }
  }
  return [...found].slice(0, MAX_TASKS)
}

function codeDiagnostic(
  obj: Record<string, unknown>,
  facts: Record<string, unknown>
): RunEvent['codeDiagnostic'] | undefined {
  const kind = getString(obj, 'kind')
  const verification = clean(facts['verification'], 256)
  const hasCodeFacts =
    kind === 'code-verification' || (kind === 'session-step' && (verification || facts['executed'] !== undefined))
  if (!hasCodeFacts) return undefined
  const timedOut = facts['timedOut'] === true
  const executed = facts['executed']
  const exitCode =
    typeof facts['exitCode'] === 'number' && Number.isFinite(facts['exitCode']) ? facts['exitCode'] : undefined
  const outcome = getString(obj, 'outcome')
  const status = clean(facts['status'], 64)
  const state =
    status === 'running' || outcome === 'running'
      ? 'running'
      : executed === false
        ? 'refused'
        : timedOut
          ? 'timed_out'
          : exitCode === 0 && outcome !== 'fail' && outcome !== 'failed'
            ? 'passed'
            : 'failed'
  const stdout = streamFact(facts['stdout'])
  const stderr = streamFact(facts['stderr'])
  const technical: Record<string, string | number | boolean> = {}
  for (const key of ['cwd', 'observedHead', 'rootIdentity', 'timeoutMs']) {
    const value = facts[key]
    if (typeof value === 'string') technical[key] = clean(value, 512) ?? ''
    else if (typeof value === 'number' && Number.isFinite(value)) technical[key] = value
  }
  if (stdout?.sha256) technical['stdoutSha256'] = stdout.sha256
  if (stderr?.sha256) technical['stderrSha256'] = stderr.sha256
  return {
    verification,
    state,
    command: clean(facts['command'], MAX_COMMAND),
    code: clean(facts['code'], 256),
    message: clean(facts['message'], MAX_EVENT_TEXT),
    exitCode,
    stdout,
    stderr,
    failedTasks: failedNxTasks(stdout, stderr),
    technical,
  }
}

export function mapEvidenceToEvents(items: unknown[], steps: unknown[]): RunEvent[] {
  const events: RunEvent[] = []
  const verificationsById = new Map<string, Record<string, unknown>>()
  for (const item of items) {
    const obj = asObject(item)
    if (getString(obj, 'kind') !== 'code-verification') continue
    const id = getString(obj, 'evidenceId') ?? getString(obj, 'id')
    if (id) verificationsById.set(id, obj ?? {})
  }

  const consumedVerificationIds = new Set<string>()
  for (const item of items) {
    const obj = asObject(item) ?? {}
    const ownFacts = asObject(obj['facts']) ?? {}
    const kind = getString(obj, 'kind') ?? 'log'
    const linkedEvidenceId = kind === 'session-step' ? getString(ownFacts, 'evidenceId') : undefined
    const linkedVerification = linkedEvidenceId ? verificationsById.get(linkedEvidenceId) : undefined
    const linkedFacts = asObject(linkedVerification?.['facts'])
    if (linkedVerification && linkedFacts) consumedVerificationIds.add(linkedEvidenceId as string)
    if (kind === 'code-verification') {
      const evidenceId = getString(obj, 'evidenceId') ?? getString(obj, 'id')
      if (evidenceId && consumedVerificationIds.has(evidenceId)) continue
      const hasLinkedTerminal = items.some((candidate) => {
        const candidateObj = asObject(candidate)
        const candidateFacts = asObject(candidateObj?.['facts'])
        return (
          getString(candidateObj, 'kind') === 'session-step' && getString(candidateFacts, 'evidenceId') === evidenceId
        )
      })
      if (hasLinkedTerminal) continue
    }
    // The capability evidence owns the verdict; the session evidence owns the
    // richer, redacted diagnostics and timing. Merge only through the explicit
    // evidence id so retries and running records from the same step stay distinct.
    const facts = linkedFacts ? { ...linkedFacts, ...ownFacts } : ownFacts
    const diagnosticSource = linkedVerification ? { ...linkedVerification, ...obj, kind: 'code-verification' } : obj
    const diagnostic = codeDiagnostic(diagnosticSource, facts)
    const event: RunEvent = {
      time: formatClock(getString(obj, 'createdAt') ?? getString(facts, 'startedAt')),
      type: eventTypeFor(kind),
      text:
        kind === CI_CHECKS_KIND
          ? ciChecksEventText(obj, facts)
          : (clean(
              diagnostic?.message ?? facts['message'] ?? facts['text'] ?? obj['outcome'] ?? kind,
              MAX_EVENT_TEXT
            ) ?? kind),
    }
    if (diagnostic) event.codeDiagnostic = diagnostic
    const tool = getString(facts, 'tool')
    if (tool) event.tool = tool
    const durationMs =
      typeof facts['durationMs'] === 'number' && Number.isFinite(facts['durationMs'])
        ? (facts['durationMs'] as number)
        : undefined
    if (durationMs !== undefined) event.durationSec = durationMs / 1000
    events.push(event)
  }

  if (events.length === 0) {
    for (const step of steps) {
      const obj = asObject(step) ?? {}
      const startedAt = getString(obj, 'startedAt')
      if (!startedAt) continue
      events.push({
        time: formatClock(startedAt),
        type: 'phase_start',
        text: getString(obj, 'name') ?? getString(obj, 'id') ?? 'step',
      })
    }
  }
  return events
}

export function mapInteractionsToEvents(interactions: HumanInteraction[]): RunEvent[] {
  return interactions.map((interaction) => ({
    time: formatClock(interaction.createdAt),
    type: 'agent_message',
    text: `[Human validation - ${interaction.interactionType}] ${interaction.prompt ?? interaction.status}`,
  }))
}

export function sumFacts(items: unknown[], key: string): number {
  let total = 0
  for (const item of items) {
    const facts = asObject(asObject(item)?.['facts'])
    const value = facts
      ? typeof facts[key] === 'number' && Number.isFinite(facts[key])
        ? (facts[key] as number)
        : undefined
      : undefined
    if (value !== undefined) total += value
  }
  return total
}

/**
 * Filter a list of {@link RunEvent} to only those produced by a specific
 * step and, optionally, a specific attempt.
 *
 * Events are correlated via the evidence items that were the source of
 * each event. The mapping uses two complementary signals:
 *  1. `evidenceStepId` — present on most evidence items (`stepId` field);
 *  2. `evidenceId` — matched against the attempt’s `resultEvidenceId`.
 *
 * When `attemptId` is provided the filter is attempt-scoped (only evidence
 * items whose `evidenceId` matches the attempt’s `resultEvidenceId` or
 * whose `stepId` + `attemptId` match). When only `stepId` is provided the
 * filter is step-scoped (all evidence for that step, all attempts).
 *
 * Evidence items that have no `stepId` are included in the global view only
 * (when `stepId` is absent). Interaction events are always step-scoped by
 * `interaction.stepId`.
 *
 * @param allEvents    Full event list as produced by {@link mapEvidenceToEvents} +
 *                     {@link mapInteractionsToEvents}.
 * @param evidenceItems Raw evidence items (pre-map, carry `stepId` / `evidenceId`).
 * @param interactions  Raw interactions (carry `stepId`).
 * @param attempts      Mapped attempts (carry `stepId`, `attemptId`, `resultEvidenceId`).
 * @param stepId        Step to filter on. When absent, the full list is returned.
 * @param attemptId     Attempt to narrow to. When absent, all attempts of the step
 *                      are included.
 */
export function filterEventsForSelection(
  allEvents: RunEvent[],
  evidenceItems: unknown[],
  interactions: HumanInteraction[],
  attempts: AgentAttempt[],
  stepId: string | undefined,
  attemptId: string | undefined
): RunEvent[] {
  if (!stepId) return allEvents

  // Collect evidence ids that belong to the requested step/attempt.
  const matchingEvidenceIds = new Set<string>()
  for (const item of evidenceItems) {
    const obj = asObject(item) ?? {}
    const evStepId = getString(obj, 'stepId')
    const evId = getString(obj, 'evidenceId') ?? getString(obj, 'id')
    if (!evId) continue

    if (attemptId) {
      // Narrow to the specific attempt: either the item is the result evidence
      // of that attempt, or the item has both matching stepId and attemptId.
      const attempt = attempts.find((a) => a.attemptId === attemptId)
      const isResultEvidence = attempt?.resultEvidenceId === evId
      const hasMatchingAttemptId = getString(obj, 'attemptId') === attemptId
      if (isResultEvidence || (evStepId === stepId && hasMatchingAttemptId)) {
        matchingEvidenceIds.add(evId)
      }
    } else {
      // Step-scoped: any evidence for this step.
      if (evStepId === stepId) matchingEvidenceIds.add(evId)
    }
  }

  // Re-map only the matching evidence items to events.
  const filteredEvidenceItems = evidenceItems.filter((item) => {
    const obj = asObject(item) ?? {}
    const evId = getString(obj, 'evidenceId') ?? getString(obj, 'id')
    return evId !== undefined && matchingEvidenceIds.has(evId)
  })
  const evidenceEvents = mapEvidenceToEvents(filteredEvidenceItems, [])

  // Filter interactions to the step (interactions are step-scoped, not attempt-scoped).
  const stepInteractions = interactions.filter((i) => i.stepId === stepId)
  const interactionEvents = mapInteractionsToEvents(stepInteractions)

  return [...evidenceEvents, ...interactionEvents]
}
