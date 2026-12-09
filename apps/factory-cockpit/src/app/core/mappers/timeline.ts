/**
 * Timeline lane construction, phase-bar segments and run summary mapping.
 * Transforms a workflow projection snapshot into visual timeline lanes.
 */

import {
  AgentAttempt,
  HumanWait,
  PhaseSegment,
  RunStatus,
  RunSummary,
  TimelineBlock,
  TimelineLane,
  TimelineStepStatus,
  Tone,
  StepExecution,
} from '../models'
import { asArray, asObject, getString, getNumber, toEpochMs } from './utils'
import {
  classifyActorKind,
  classifyLane,
  actorName,
  explicitActorName,
  resolveStepState,
  stepDurationSec,
  toneForActor,
} from './step-classification'
import { extractAttempts, extractRealCost } from './actions'

const MIN_BLOCK_SEC = 2
const TERMINAL_ATTEMPT_STATUSES = new Set([
  'succeeded',
  'completed',
  'failed',
  'indeterminate',
  'interrupted',
  'superseded',
  'cancelled',
])

// ---------------------------------------------------------------------------
// Run status
// ---------------------------------------------------------------------------

function deriveStatusFromSteps(steps: unknown[]): RunStatus {
  if (steps.length === 0) return 'queued'
  const states = steps.map((step) => resolveStepState(step))
  if (states.some((state) => state === 'failed' || state === 'indeterminate' || state === 'cancelled')) return 'failed'
  if (states.some((state) => state === 'running' || state === 'waiting_human' || state === 'waiting_external'))
    return 'running'
  if (states.every((state) => state === 'completed' || state === 'skipped')) return 'succeeded'
  return 'queued'
}

/**
 * Map the backend workflow/step status to the cockpit {@link RunStatus}.
 */
export function mapWorkflowStateToRunStatus(state?: string, steps?: unknown[]): RunStatus {
  const normalized = (state ?? '').toLowerCase()
  switch (normalized) {
    case 'running':
    case 'waiting_human':
    case 'waiting_external':
    case 'needs_research':
      return 'running'
    case 'ready':
      return 'queued'
    case 'active':
    case 'existing':
      return deriveStatusFromSteps(asArray(steps))
    case 'completed':
    case 'succeeded':
      return 'succeeded'
    case 'failed':
    case 'indeterminate':
    case 'cancelled':
      return 'failed'
    case 'pending':
    case 'queued':
      return 'queued'
    default:
      return deriveStatusFromSteps(asArray(steps))
  }
}

// ---------------------------------------------------------------------------
// Normalized engineer request
// ---------------------------------------------------------------------------

export interface ControllerRequest {
  text?: string
  prompt?: string
  namespaceId?: string
  observedAt?: string
  actorId?: string
  source?: string
}

export function readControllerRequest(
  snapshot: Record<string, unknown>,
  projection: Record<string, unknown>
): ControllerRequest | undefined {
  const instance = asObject(snapshot['instance'])
  const raw = snapshot['controllerRequest'] ?? projection['controllerRequest'] ?? instance?.['controllerRequest']
  if (typeof raw === 'string' && raw.length > 0) return { text: raw }
  const obj = asObject(raw)
  if (!obj) return undefined
  const request: ControllerRequest = {}
  const text = getString(obj, 'text')
  if (text) request.text = text
  const prompt = getString(obj, 'prompt')
  if (prompt) request.prompt = prompt
  const namespaceId = getString(obj, 'namespaceId')
  if (namespaceId) request.namespaceId = namespaceId
  const observedAt = getString(obj, 'observedAt')
  if (observedAt) request.observedAt = observedAt
  const actorId = getString(obj, 'actorId')
  if (actorId) request.actorId = actorId
  const source = getString(obj, 'source')
  if (source) request.source = source
  const hasContent =
    request.text !== undefined ||
    request.prompt !== undefined ||
    request.actorId !== undefined ||
    request.observedAt !== undefined
  return hasContent ? request : undefined
}

// ---------------------------------------------------------------------------
// Attempt comparison & status
// ---------------------------------------------------------------------------

function compareAttempts(left: AgentAttempt, right: AgentAttempt): number {
  const numberOrder = left.attemptNumber - right.attemptNumber
  if (numberOrder !== 0) return numberOrder
  const leftTime = toEpochMs(left.startedAt ?? left.createdAt ?? left.completedAt) ?? Number.POSITIVE_INFINITY
  const rightTime = toEpochMs(right.startedAt ?? right.createdAt ?? right.completedAt) ?? Number.POSITIVE_INFINITY
  return leftTime - rightTime || left.attemptId.localeCompare(right.attemptId)
}

function attemptStepStatus(attempt: AgentAttempt): TimelineStepStatus {
  const status = attempt.status.toLowerCase()
  if (attempt.failureCode?.toUpperCase() === 'AGENT_NEEDS_RESEARCH') return 'waiting_human'
  // An accepted IN_PROGRESS closes the attempt as indeterminate but is a poll, never a failure.
  if (attempt.failureCode?.toUpperCase() === 'AGENT_IN_PROGRESS') return 'waiting_external'
  if (status === 'succeeded' || status === 'completed' || status === 'superseded') return 'completed'
  if (status === 'starting' || status === 'running') return 'running'
  if (status === 'interrupted' || status === 'cancelled') return 'cancelled'
  if (status === 'failed' || status === 'indeterminate' || status === 'waiting_human') return status
  return 'pending'
}

/**
 * Replace agent steps with their durable execution attempts for the timeline.
 * Also appends attempts whose `stepId` is not declared by the projection (historical runs recorded such
 * attempts), rendered defensively from the agent name they recorded.
 */
export function timelineSteps(steps: unknown[], attempts: AgentAttempt[], executions: StepExecution[] = []): unknown[] {
  const byStep = new Map<string, AgentAttempt[]>()
  for (const attempt of attempts) {
    if (!attempt.stepId) continue
    const history = byStep.get(attempt.stepId) ?? []
    history.push(attempt)
    byStep.set(attempt.stepId, history)
  }

  const knownStepIds = new Set<string>()
  const executionStepIds = new Set(executions.map((execution) => execution.stepId))
  const mappedSteps = steps.flatMap((step) => {
    const obj = asObject(step) ?? {}
    const stepId = getString(obj, 'id')
    if (stepId) knownStepIds.add(stepId)
    const history = stepId ? byStep.get(stepId) : undefined
    // Outcome-managed projections own a ledger entry for every responsibility.
    // Render that ledger once, enriching it from its linked attempt below.
    if (executionStepIds.has(stepId ?? '')) return []
    if (classifyActorKind(obj) !== 'agent' || !history?.length) return [step]

    const ordered = [...history].sort(compareAttempts)
    return ordered.map((attempt, index) => {
      const previousCaseId = ordered[index - 1]?.caseId
      const terminal = TERMINAL_ATTEMPT_STATUSES.has(attempt.status.toLowerCase())
      return {
        ...obj,
        id: `${stepId}:attempt:${attempt.attemptId}`,
        sourceStepId: stepId,
        name:
          ordered.length > 1
            ? `${getString(obj, 'name') ?? stepId} \u00b7 attempt ${attempt.attemptNumber || '?'}`
            : (getString(obj, 'name') ?? stepId),
        agentName: attempt.agentName || getString(obj, 'agentName'),
        attemptId: attempt.attemptId,
        attemptNumber: attempt.attemptNumber,
        caseId: attempt.caseId || undefined,
        subCase: Boolean(attempt.caseId && previousCaseId && attempt.caseId !== previousCaseId),
        failureCode: attempt.failureCode || undefined,
        responsibility: {
          ...(asObject(obj['responsibility']) ?? {}),
          kind: 'agent',
          name: attempt.agentName || actorName(obj),
        },
        status: attemptStepStatus(attempt),
        startedAt: attempt.startedAt ?? attempt.activeSince ?? attempt.createdAt,
        completedAt: terminal ? attempt.completedAt : undefined,
        activeDurationMs: attempt.activeDurationMs,
        activeSince: attempt.activeSince,
        waitingDurationMs: attempt.waitingDurationMs,
        waitingSince: attempt.waitingSince,
        durationMs: undefined,
      }
    })
  })

  // Include historical attempts whose `stepId` is not declared as a static step in the workflow projection.
  const syntheticSteps: unknown[] = []
  for (const [stepId, history] of byStep.entries()) {
    if (knownStepIds.has(stepId) || !history.length) continue
    const ordered = [...history].sort(compareAttempts)
    for (const [index, attempt] of ordered.entries()) {
      const previousCaseId = ordered[index - 1]?.caseId
      const terminal = TERMINAL_ATTEMPT_STATUSES.has(attempt.status.toLowerCase())
      const baseLabel = attempt.agentName || stepId
      syntheticSteps.push({
        id: `${stepId}:attempt:${attempt.attemptId}`,
        sourceStepId: stepId,
        name: ordered.length > 1 ? `${baseLabel} \u00b7 attempt ${attempt.attemptNumber || '?'}` : baseLabel,
        agentName: attempt.agentName || undefined,
        attemptId: attempt.attemptId,
        attemptNumber: attempt.attemptNumber,
        caseId: attempt.caseId || undefined,
        subCase: Boolean(attempt.caseId && previousCaseId && attempt.caseId !== previousCaseId),
        failureCode: attempt.failureCode || undefined,
        responsibility: {
          kind: 'agent',
          name: attempt.agentName || stepId,
        },
        status: attemptStepStatus(attempt),
        startedAt: attempt.startedAt ?? attempt.activeSince ?? attempt.createdAt,
        completedAt: terminal ? attempt.completedAt : undefined,
        activeDurationMs: attempt.activeDurationMs,
        activeSince: attempt.activeSince,
        waitingDurationMs: attempt.waitingDurationMs,
        waitingSince: attempt.waitingSince,
      })
    }
  }

  const previousExecutionCases = new Map<string, string>()
  const executionSteps = executions.map((execution) => {
    const declared = steps.find((step) => getString(asObject(step), 'id') === execution.stepId)
    const base = asObject(declared) ?? {}
    const attempt = execution.attemptId
      ? attempts.find((candidate) => candidate.attemptId === execution.attemptId)
      : undefined
    const previousCaseId = previousExecutionCases.get(execution.stepId)
    if (attempt?.caseId) previousExecutionCases.set(execution.stepId, attempt.caseId)
    return {
      ...base,
      id: `${execution.stepId}:execution:${execution.executionId}`,
      sourceStepId: execution.stepId,
      name: `${getString(base, 'name') ?? execution.stepId} · execution ${execution.executionNumber}`,
      status: attempt ? attemptStepStatus(attempt) : execution.status,
      attemptId: execution.attemptId,
      attemptNumber: attempt?.attemptNumber,
      agentName: attempt?.agentName,
      caseId: attempt?.caseId,
      subCase: Boolean(attempt?.caseId && previousCaseId && attempt.caseId !== previousCaseId),
      failureCode: attempt?.failureCode,
      startedAt: execution.startedAt ?? attempt?.startedAt ?? attempt?.activeSince ?? attempt?.createdAt,
      completedAt: execution.completedAt ?? attempt?.completedAt,
      executionId: execution.executionId,
      executionNumber: execution.executionNumber,
      cycleNumber: execution.cycleNumber,
      triggeringExecutionId: execution.triggeringExecutionId,
      resultEvidenceId: execution.resultEvidenceId,
    }
  })
  return [...mappedSteps, ...syntheticSteps, ...executionSteps]
}

// ---------------------------------------------------------------------------
// Phase segments (phase bar)
// ---------------------------------------------------------------------------

function phaseSegmentStatus(step: unknown): PhaseSegment['status'] {
  const state = resolveStepState(step)
  if (state === 'skipped') return 'skipped'
  if (state === 'waiting_human') return 'waiting_human'
  if (state === 'waiting_external') return 'waiting_external'
  if (state === 'running') return 'running'
  if (state === 'pending' || state === 'ready') return 'pending'
  if (state === 'failed') return 'failed'
  if (state === 'cancelled') return 'cancelled'
  if (state === 'indeterminate') return 'indeterminate'
  return 'done'
}

function phaseTone(step: unknown): Tone {
  return ['failed', 'indeterminate'].includes(resolveStepState(step)) ? 'red' : toneForActor(classifyActorKind(step))
}

/** Derive the phase-bar segments from the projection steps. */
export function mapStepsToPhaseSegments(steps: unknown[], totalDurationSec = 0): PhaseSegment[] {
  const list = Array.isArray(steps) ? steps : []
  if (list.length === 0) return []
  const durations = list.map((step) => stepDurationSec(step) ?? 0)
  const summed = durations.reduce((sum, d) => sum + d, 0)
  const total = totalDurationSec > 0 ? totalDurationSec : summed
  return list.map((step, index) => {
    const obj = asObject(step)
    const id = getString(obj, 'id') ?? getString(obj, 'name') ?? `step-${index + 1}`
    const name = getString(obj, 'name')
    const duration = durations[index] ?? 0
    const segment: PhaseSegment = {
      key: id,
      ratio: total > 0 ? duration / total : 1 / list.length,
      tone: phaseTone(step),
      status: phaseSegmentStatus(step),
    }
    if (name && name !== id) segment.label = name
    return segment
  })
}

/**
 * Short label of who is currently working: the actor/agent name of the active
 * (else last) step. Step names can be long sentences, so they are only a
 * fallback when the step declares no explicit actor.
 */
function stepBadgeLabel(step: unknown): string | undefined {
  const obj = asObject(step)
  return explicitActorName(step) ?? getString(obj, 'name') ?? getString(obj, 'id')
}

export function currentPhaseName(steps: unknown[]): string | undefined {
  const active = steps.find((step) =>
    ['running', 'waiting_human', 'waiting_external', 'ready'].includes(resolveStepState(step))
  )
  if (active) return stepBadgeLabel(active)
  const last = steps[steps.length - 1]
  return last ? stepBadgeLabel(last) : undefined
}

// ---------------------------------------------------------------------------
// Timeline lanes
// ---------------------------------------------------------------------------

export function resolveTimelineOriginMs(
  input: unknown,
  timing?: unknown,
  attempts?: unknown,
  executions: StepExecution[] = []
): number {
  const snapshot = asObject(input) ?? {}
  const projection = asObject(snapshot['projection']) ?? snapshot
  const rawSteps = asArray(projection['steps'])
  const steps = timelineSteps(rawSteps, extractAttempts(attempts), executions)
  const controllerRequest = readControllerRequest(snapshot, projection)
  const starts = [...rawSteps, ...steps]
    .map((step) => toEpochMs(asObject(step)?.['startedAt']))
    .filter((value): value is number => value !== null)
  const requestStartMs = toEpochMs(controllerRequest?.observedAt)
  if (requestStartMs !== null) starts.push(requestStartMs)
  const creationMs = workflowCreationMs(snapshot, projection)
  if (creationMs !== null) starts.push(creationMs)
  if (starts.length > 0) return Math.min(...starts)
  return toEpochMs(asObject(timing)?.['startedAt']) ?? Date.now()
}

function workflowCreationMs(snapshot: Record<string, unknown>, projection: Record<string, unknown>): number | null {
  const instance = asObject(snapshot['instance'])
  return toEpochMs(snapshot['createdAt'] ?? projection['createdAt'] ?? instance?.['createdAt'])
}

/** Persisted terminal end priority: finishedAt → completedAt → endedAt. */
function terminalEndMs(step: Record<string, unknown>): number | null {
  const persisted = toEpochMs(step['finishedAt'] ?? step['completedAt'] ?? step['endedAt'])
  if (persisted !== null) return persisted
  // A polling step ends at its last observation, never at the wall clock.
  return getString(step, 'status') === 'waiting_external' ? toEpochMs(asObject(step['poll'])?.['lastPollAt']) : null
}

function normalizeTicks(values: unknown, t0: number, startSec: number, endSec: number): number[] | undefined {
  const ticks: number[] = []
  for (const value of asArray(values)) {
    let sec: number | null = null
    if (typeof value === 'number' && Number.isFinite(value)) sec = value
    else if (typeof value === 'string') {
      const epoch = toEpochMs(value)
      if (epoch !== null) sec = (epoch - t0) / 1000
    }
    if (sec !== null && sec >= startSec && sec <= endSec) ticks.push(sec)
  }
  return ticks.length > 0 ? ticks : undefined
}

/**
 * Derive the temporal lanes from a projection snapshot (+ optional timing).
 */
export function mapProjectionToLanes(
  input: unknown,
  timing?: unknown,
  attempts?: unknown,
  executions: StepExecution[] = [],
  humanWaits: HumanWait[] = [],
  options: { frozenOpenWaitEndMs?: number } = {}
): TimelineLane[] {
  const snapshot = asObject(input) ?? {}
  const projection = asObject(snapshot['projection']) ?? snapshot
  const steps = timelineSteps(asArray(projection['steps']), extractAttempts(attempts), executions)
  const controllerRequest = readControllerRequest(snapshot, projection)
  const creationMs = workflowCreationMs(snapshot, projection)
  if (steps.length === 0 && !controllerRequest && creationMs === null && humanWaits.length === 0) return []

  const stepStarts = steps
    .map((step) => toEpochMs(asObject(step)?.['startedAt']))
    .filter((value): value is number => value !== null)
  const requestStartMs = toEpochMs(controllerRequest?.observedAt)
  const t0 = resolveTimelineOriginMs(input, timing, attempts, executions)

  const syntheticEnds = new Map<string, number>()
  const dependencyEnd = (obj: Record<string, unknown>): number => {
    const dependencies: unknown[] = asArray(obj['dependsOn'])
    return dependencies.reduce<number>((end, dependency) => {
      if (typeof dependency !== 'string') return end
      return Math.max(end, syntheticEnds.get(dependency) ?? 0)
    }, 0)
  }

  const ordered = steps
    .map((step, index) => {
      const obj = asObject(step) ?? {}
      return {
        obj,
        index,
        start: toEpochMs(obj['startedAt']),
        terminalEnd: terminalEndMs(obj),
        duration: stepDurationSec(step),
      }
    })
    .sort((a, b) => {
      const aStart = a.start ?? Number.POSITIVE_INFINITY
      const bStart = b.start ?? Number.POSITIVE_INFINITY
      return aStart - bStart || a.index - b.index
    })

  const lanes = new Map<string, TimelineLane>()
  const ensureLane = (descriptor: ReturnType<typeof classifyLane>, contextPct?: number): TimelineLane => {
    let lane = lanes.get(descriptor.id)
    if (!lane) {
      lane = {
        id: descriptor.id,
        label: descriptor.label,
        subtitle: descriptor.kind === 'agent' ? descriptor.label : 'workspace',
        kind: descriptor.kind === 'human' ? 'human' : descriptor.kind === 'code' ? 'workspace' : 'agent',
        tone: toneForActor(descriptor.kind),
        blocks: [],
      }
      lanes.set(descriptor.id, lane)
    }
    if (descriptor.kind === 'agent' && contextPct !== undefined) lane.contextPct = contextPct
    return lane
  }

  let cursorSec = 0

  for (const entry of ordered) {
    const descriptor = classifyLane(entry.obj)
    const contextPct = getNumber(entry.obj, 'contextPct')
    const lane = ensureLane(descriptor, contextPct)
    const status = resolveStepState(entry.obj)
    const isAttempt = getString(entry.obj, 'attemptId') !== undefined
    const isLedgerExecution = getString(entry.obj, 'executionId') !== undefined
    const isVisibleExecution =
      status === 'running' ||
      status === 'completed' ||
      status === 'failed' ||
      status === 'indeterminate' ||
      status === 'cancelled' ||
      (status === 'waiting_human' && entry.start !== null) ||
      (status === 'waiting_external' && entry.start !== null) ||
      (status === 'pending' && (isAttempt || isLedgerExecution)) ||
      (status === 'ready' && isLedgerExecution)
    if (!isVisibleExecution) continue

    const stepIdForWindow = getString(entry.obj, 'sourceStepId') ?? getString(entry.obj, 'id')
    // Historical evidence may know only duration. Place that bounded window after
    // its dependencies; this is deterministic ordering, not a fabricated wall clock.
    const syntheticStart = Math.max(dependencyEnd(entry.obj), cursorSec)
    const startSec = entry.start !== null ? Math.max((entry.start - t0) / 1000, 0) : syntheticStart
    const persistedEndSec =
      entry.start !== null && entry.terminalEnd !== null && entry.terminalEnd >= entry.start
        ? Math.max((entry.terminalEnd - t0) / 1000, startSec)
        : null
    const activeDurationMs = getNumber(entry.obj, 'activeDurationMs')
    const waitingDurationMs = getNumber(entry.obj, 'waitingDurationMs')
    const activeSinceMs = toEpochMs(entry.obj['activeSince'])
    const waitingSinceMs = toEpochMs(entry.obj['waitingSince'])
    const hasAuthoritativeDurations = activeDurationMs !== undefined || waitingDurationMs !== undefined
    const authoritativeWallEndMs =
      status === 'running' && activeSinceMs !== null
        ? Date.now()
        : status === 'waiting_human' && waitingSinceMs !== null
          ? Date.now()
          : entry.terminalEnd
    const authoritativeWallEndSec =
      hasAuthoritativeDurations && authoritativeWallEndMs !== null
        ? Math.max((authoritativeWallEndMs - t0) / 1000, startSec)
        : null
    // A not-yet-started successor attempt must remain visible and selectable,
    // but has no elapsed time to display. Its zero-width geometry is rendered
    // by the timeline as a pending marker; never invent a minimum duration.
    const fallbackEndSec =
      status === 'pending' && entry.start === null ? startSec : startSec + Math.max(entry.duration ?? 0, MIN_BLOCK_SEC)
    // Only genuinely running work may advance from wall time. `waiting_human`
    // is a suspension state: without a persisted transition timestamp or an
    // authoritative active duration, extending it to Date.now() would count the
    // human wait as execution. Keep the durable duration lower bound instead.
    const observedRunningEndSec =
      status === 'running' && entry.start !== null ? Math.max((Date.now() - t0) / 1000, startSec) : null
    // Geometry remains wall-clock based. The authoritative active/waiting
    // counters are displayed separately and never used to shrink the bar.
    const endSec = Math.max(
      authoritativeWallEndSec ?? persistedEndSec ?? observedRunningEndSec ?? fallbackEndSec,
      startSec
    )
    cursorSec = Math.max(cursorSec, endSec)
    if (stepIdForWindow) syntheticEnds.set(stepIdForWindow, endSec)

    const block: TimelineBlock = {
      label: getString(entry.obj, 'name') ?? getString(entry.obj, 'id') ?? 'step',
      ...((getString(entry.obj, 'sourceStepId') ?? getString(entry.obj, 'id'))
        ? { stepId: getString(entry.obj, 'sourceStepId') ?? getString(entry.obj, 'id') }
        : {}),
      startSec,
      endSec,
      status,
    }
    const description = getString(entry.obj, 'description')
    if (description) block.description = description
    const ticksSec = normalizeTicks(entry.obj['ticks'], t0, startSec, endSec)
    if (ticksSec) block.ticksSec = ticksSec
    const errorTicksSec = normalizeTicks(entry.obj['errorTicks'], t0, startSec, endSec)
    if (errorTicksSec) block.errorTicksSec = errorTicksSec
    const blockAgentName = getString(entry.obj, 'agentName')
    if (blockAgentName) block.agentName = blockAgentName
    const blockAttemptId = getString(entry.obj, 'attemptId')
    if (blockAttemptId) block.attemptId = blockAttemptId
    const blockAttemptNumber = getNumber(entry.obj, 'attemptNumber')
    if (blockAttemptNumber !== undefined) block.attemptNumber = blockAttemptNumber
    const blockCaseId = getString(entry.obj, 'caseId')
    if (blockCaseId) block.caseId = blockCaseId
    if (entry.obj['subCase'] === true) block.subCase = true
    const blockFailureCode = getString(entry.obj, 'failureCode')
    if (blockFailureCode) block.failureCode = blockFailureCode
    const executionId = getString(entry.obj, 'executionId')
    if (executionId) block.executionId = executionId
    const executionNumber = getNumber(entry.obj, 'executionNumber')
    if (executionNumber !== undefined) block.executionNumber = executionNumber
    const cycleNumber = getNumber(entry.obj, 'cycleNumber')
    if (cycleNumber !== undefined) block.cycleNumber = cycleNumber
    const triggeringExecutionId = getString(entry.obj, 'triggeringExecutionId')
    if (triggeringExecutionId) block.triggeringExecutionId = triggeringExecutionId
    if (hasAuthoritativeDurations) {
      const openActiveMs = status === 'running' && activeSinceMs !== null ? Math.max(Date.now() - activeSinceMs, 0) : 0
      const openWaitingMs =
        status === 'waiting_human' && waitingSinceMs !== null ? Math.max(Date.now() - waitingSinceMs, 0) : 0
      block.activeDurationSec = Math.max((activeDurationMs ?? 0) + openActiveMs, 0) / 1000
      block.waitingDurationSec = Math.max((waitingDurationMs ?? 0) + openWaitingMs, 0) / 1000
    }

    const stepId = getString(entry.obj, 'id')
    const isRequest = stepId === 'request' || block.label === 'request'
    if (descriptor.kind === 'human' && isRequest && !lane.request) {
      lane.request = block
    } else {
      lane.blocks.push(block)
    }
  }

  if (controllerRequest || creationMs !== null) {
    let lane = lanes.get('engineer')
    if (!lane) {
      lane = {
        id: 'engineer',
        label: 'engineer',
        subtitle: controllerRequest?.actorId ?? 'human',
        kind: 'human',
        tone: 'amber',
        blocks: [],
      }
      lanes.set('engineer', lane)
    }
    if (!lane.request) {
      const requestOriginMs = requestStartMs ?? creationMs
      const firstStepStart = stepStarts.length > 0 ? Math.min(...stepStarts) : null
      const endSec =
        requestOriginMs !== null && firstStepStart !== null && firstStepStart > requestOriginMs
          ? Math.max((firstStepStart - t0) / 1000, MIN_BLOCK_SEC)
          : MIN_BLOCK_SEC
      const requestBlock: TimelineBlock = {
        label: 'launch request',
        kind: 'launch_request',
        startSec: 0,
        endSec,
        status: 'completed',
      }
      const requestText = controllerRequest?.text ?? controllerRequest?.prompt
      if (requestText) requestBlock.description = requestText
      lane.request = requestBlock
    }
    if (controllerRequest?.actorId && (!lane.subtitle || lane.subtitle === 'workspace' || lane.subtitle === 'human')) {
      lane.subtitle = controllerRequest.actorId
    }
  }

  if (humanWaits.length > 0) {
    const lane: TimelineLane = lanes.get('engineer') ?? {
      id: 'engineer',
      label: 'engineer',
      subtitle: 'human',
      kind: 'human',
      tone: 'amber',
      blocks: [],
    }
    lanes.set('engineer', lane)
    for (const wait of humanWaits) {
      const startSec = Math.max((Date.parse(wait.startedAt) - t0) / 1000, 0)
      const waiting = wait.state === 'waiting'
      const endMs = waiting ? (options.frozenOpenWaitEndMs ?? Date.now()) : Date.parse(wait.endedAt ?? '')
      const endSec = Number.isFinite(endMs) ? Math.max((endMs - t0) / 1000, startSec) : startSec
      lane.blocks.push({
        kind: 'human_wait',
        label: `Awaiting answer · ${wait.agentName}`,
        waitId: wait.questionEventId,
        waitState: wait.state,
        ...(waiting ? {} : { waitEndRecorded: Number.isFinite(endMs) }),
        ...(waiting && options.frozenOpenWaitEndMs !== undefined ? { waitUnconfirmed: true } : {}),
        question: wait.question,
        description: wait.question,
        stepId: wait.stepId,
        attemptId: wait.attemptId,
        attemptNumber: wait.attemptNumber,
        caseId: wait.caseId,
        agentName: wait.agentName,
        ...(wait.executionId ? { executionId: wait.executionId } : {}),
        startSec,
        endSec,
        status: waiting ? 'waiting_human' : wait.state === 'answered' ? 'completed' : 'cancelled',
      })
    }
  }

  const rank = (lane: TimelineLane): number => (lane.kind === 'human' ? 0 : lane.kind === 'workspace' ? 1 : 2)
  return [...lanes.values()].sort((a, b) => rank(a) - rank(b))
}

// ---------------------------------------------------------------------------
// Run summary
// ---------------------------------------------------------------------------

export function mapProjectionToRunSummary(
  item: unknown,
  metrics?: unknown,
  enrichedSteps?: unknown[],
  blockedStepIds: ReadonlySet<string> = new Set()
): RunSummary {
  const snapshot = asObject(item) ?? {}
  const projection = asObject(snapshot['projection']) ?? snapshot
  const relations = asObject(snapshot['relations'])
  const steps = enrichedSteps ?? asArray(projection['steps'])
  const realCost = extractRealCost(metrics)

  const durations = steps.map((step) => stepDurationSec(step)).filter((value): value is number => value !== null)
  const durationSec = Math.round(durations.reduce((sum, value) => sum + value, 0))
  const id = getString(snapshot, 'workflowId') ?? getString(projection, 'workflowId') ?? 'unknown'
  const goal =
    getString(projection, 'goal') ??
    getString(projection, 'title') ??
    getString(relations, 'ticket') ??
    getString(snapshot, 'workflowId') ??
    ''

  const stepStates = steps.map(resolveStepState)
  const waitingHuman = stepStates.some((state) => state === 'waiting_human')
  const phases = mapStepsToPhaseSegments(steps, durationSec).map((phase) =>
    blockedStepIds.has(phase.key) && phase.status === 'pending' ? { ...phase, status: 'blocked' as const } : phase
  )

  const controllerRequest = readControllerRequest(snapshot, projection)
  const hasRequestStep = phases.some((segment) => segment.key === 'request' || segment.label === 'request')
  if (controllerRequest && !hasRequestStep) {
    const hasAnyStartedStep = steps.some((step) => getString(asObject(step), 'startedAt') !== undefined)
    const requestSegment: PhaseSegment = {
      key: 'user-request',
      label: 'User request',
      ratio: phases.length > 0 ? Math.min(1 / (phases.length + 1), 0.15) : 1,
      tone: 'amber',
      status: hasAnyStartedStep ? 'done' : 'pending',
    }
    const remaining = 1 - requestSegment.ratio
    const adjusted = phases.map((segment) => ({ ...segment, ratio: segment.ratio * remaining }))
    phases.splice(0, phases.length, requestSegment, ...adjusted)
  }

  const mappedStatus = mapWorkflowStateToRunStatus(getString(projection, 'status'), steps)
  const cardState: RunSummary['cardState'] = waitingHuman
    ? 'waiting_human'
    : mappedStatus === 'failed'
      ? 'failed'
      : blockedStepIds.size > 0
        ? 'blocked'
        : mappedStatus === 'running'
          ? 'running'
          : mappedStatus === 'succeeded'
            ? 'succeeded'
            : 'pending'
  const summary: RunSummary = {
    id,
    workflow: getString(projection, 'title') ?? id,
    status: mappedStatus,
    cardState,
    currentPhase: currentPhaseName(steps),
    goal,
    // Cost is analytics-owned; projection values are legacy/budget data and
    // must not replace an unavailable analytics result.
    costUsd: realCost?.cost ?? null,
    unknownCostCount: realCost?.unknownCostCount ?? null,
    durationSec,
    // `liveTokens` is not cumulative usage. Only the run-wide realCost total
    // is safe to surface as Total tokens; otherwise keep the value unknown.
    tokens: realCost?.totalTokens ?? null,
    phases,
  }
  if (waitingHuman) summary.waitingHuman = true
  return summary
}
