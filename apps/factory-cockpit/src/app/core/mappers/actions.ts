/**
 * Extraction of governed actions, blockers, interactions and attempts
 * from backend payloads. Pure, defensive, no Angular.
 */

import {
  AgentAttempt,
  AllowedAction,
  AllowedActionType,
  BlockerCode,
  CheckpointCommentRule,
  CheckpointSubmission,
  HumanInteraction,
  HumanInteractionAction,
  HumanWait,
  HumanWaitsResult,
  WorkflowBlocker,
} from '../models'
import { asObject, getString, getNumber, getBoolean, asList } from './utils'
import type { CaseCost } from '../models'

export function extractHumanWaits(payload: unknown): Omit<HumanWaitsResult, 'fetchedAt'> {
  const envelope = asObject(payload)
  const data = asObject(envelope?.['data']) ?? envelope
  const rows = data?.['waits']
  const unreadable = data?.['unreadableCaseIds']
  const waits = (Array.isArray(rows) ? rows : []).flatMap((row: unknown): HumanWait[] => {
    const item = asObject(row)
    const questionEventId = getString(item, 'questionEventId')
    const caseId = getString(item, 'caseId')
    const attemptId = getString(item, 'attemptId')
    const stepId = getString(item, 'stepId')
    const startedAt = getString(item, 'startedAt')
    const state = getString(item, 'state')
    const attemptNumber = getNumber(item, 'attemptNumber')
    const agentName = getString(item, 'agentName')
    const questionType = getString(item, 'questionType')
    const question = item?.['question']
    if (
      !questionEventId ||
      !caseId ||
      !attemptId ||
      !stepId ||
      !startedAt ||
      !Number.isFinite(Date.parse(startedAt)) ||
      (state !== 'waiting' && state !== 'answered' && state !== 'interrupted') ||
      attemptNumber === undefined ||
      agentName === undefined ||
      questionType === undefined ||
      typeof question !== 'string'
    )
      return []
    const executionId = getString(item, 'executionId')
    const endedAt = getString(item, 'endedAt')
    const answerEventId = getString(item, 'answerEventId')
    return [
      {
        questionEventId,
        caseId,
        attemptId,
        stepId,
        startedAt,
        state,
        attemptNumber,
        agentName,
        questionType,
        question,
        ...(executionId ? { executionId } : {}),
        ...(endedAt && Number.isFinite(Date.parse(endedAt)) ? { endedAt } : {}),
        ...(answerEventId ? { answerEventId } : {}),
      },
    ]
  })
  return {
    waits,
    unreadableCaseIds: Array.isArray(unreadable)
      ? unreadable.filter((id): id is string => typeof id === 'string' && id.length > 0)
      : [],
  }
}

export function extractCaseCosts(metrics: unknown): Record<string, CaseCost> | null | undefined {
  const payload = asObject(metrics)
  if (!payload || !Object.hasOwn(payload, 'caseCosts')) return undefined
  const cases = asObject(payload['caseCosts'])
  if (!cases) return null
  return Object.fromEntries(
    Object.entries(cases).map(([id, value]) => {
      const entry = asObject(value)
      return [
        id,
        {
          cost: getNumber(entry, 'cost') ?? null,
          unknownCostCount: getNumber(entry, 'unknownCostCount') ?? null,
          totalTokens: getNumber(entry, 'totalTokens') ?? null,
        },
      ]
    })
  )
}

// ---------------------------------------------------------------------------
// Real cost
// ---------------------------------------------------------------------------

/**
 * Additive real-cost block exposed by `factory-service` under
 * `metrics.realCost`. Every field is optional for robustness.
 */
export interface RealCost {
  /** Undefined means no realCost block; null means analytics explicitly unavailable. */
  cost?: number | null
  unknownCostCount?: number | null
  liveTokens?: number | null
  /** Run-wide cumulative token totals. `liveTokens` is intentionally not used for these. */
  totalTokens?: number | null
  inputTokens?: number | null
  outputTokens?: number | null
  cacheReadTokens?: number | null
  cacheWriteTokens?: number | null
  paused?: boolean
  active?: boolean
  runCostThreshold?: number | null
}

/**
 * Defensively extract the `realCost` block from a metrics payload.
 */
export function extractRealCost(metrics: unknown): RealCost | undefined {
  const metricsObj = asObject(metrics)
  if (!metricsObj) return undefined
  const explicitRealCost = asObject(metricsObj['realCost'])
  const source = explicitRealCost ?? metricsObj

  const nullableNumber = (key: string): number | null | undefined =>
    source[key] === null ? null : getNumber(source, key)
  const cost = nullableNumber('cost')
  const unknownCostCount = nullableNumber('unknownCostCount')
  const liveTokens = nullableNumber('liveTokens')
  const totalTokens = nullableNumber('totalTokens')
  const inputTokens = nullableNumber('inputTokens')
  const outputTokens = nullableNumber('outputTokens')
  const cacheReadTokens = nullableNumber('cacheReadTokens')
  const cacheWriteTokens = nullableNumber('cacheWriteTokens')
  if (
    cost === undefined &&
    unknownCostCount === undefined &&
    liveTokens === undefined &&
    totalTokens === undefined &&
    inputTokens === undefined &&
    outputTokens === undefined &&
    cacheReadTokens === undefined &&
    cacheWriteTokens === undefined
  )
    return explicitRealCost ? { cost: null, unknownCostCount: null } : undefined

  const thresholdRaw = source['runCostThreshold']
  const runCostThreshold = thresholdRaw === null ? null : (getNumber(source, 'runCostThreshold') ?? null)

  return {
    cost,
    unknownCostCount,
    liveTokens,
    totalTokens,
    inputTokens,
    outputTokens,
    cacheReadTokens,
    cacheWriteTokens,
    paused: getBoolean(source, 'paused'),
    active: getBoolean(source, 'active'),
    runCostThreshold,
  }
}

// ---------------------------------------------------------------------------
// Interactions
// ---------------------------------------------------------------------------

function asInteractionArray(payload: unknown): unknown[] {
  if (Array.isArray(payload)) return payload
  const obj = asObject(payload)
  if (!obj) return []
  if (Array.isArray(obj['items'])) return obj['items'] as unknown[]
  if (Array.isArray(obj['data'])) return obj['data'] as unknown[]
  return []
}

/**
 * A gate opened before the labels were translated still holds the French ones. Only the two historical default
 * labels are rewritten, and only for the approve / reject ids: a label a workflow chose is never touched.
 */
const LEGACY_LABELS: Record<string, Record<string, string>> = {
  approve: { Approuver: 'Approve' },
  reject: { Rejeter: 'Reject' },
}

export function displayActionLabel(id: string, label: string): string {
  return LEGACY_LABELS[id]?.[label] ?? label
}

function extractActions(value: unknown): HumanInteractionAction[] | undefined {
  if (!Array.isArray(value)) return undefined
  const actions: HumanInteractionAction[] = []
  value.forEach((entry, index) => {
    if (typeof entry === 'string' && entry.length > 0) {
      actions.push({ id: entry, label: displayActionLabel(entry, entry) })
      return
    }
    const obj = asObject(entry)
    if (!obj) return
    const id = getString(obj, 'id') ?? getString(obj, 'actionId') ?? String(index + 1)
    const label = getString(obj, 'label') ?? getString(obj, 'name') ?? getString(obj, 'title') ?? id
    const comment = getString(obj, 'comment')
    const rule: CheckpointCommentRule | undefined =
      comment === 'none' || comment === 'optional' || comment === 'required' ? comment : undefined
    actions.push({ id, label: displayActionLabel(id, label), ...(rule ? { comment: rule } : {}) })
  })
  return actions.length > 0 ? actions : undefined
}

function extractSubmission(value: unknown): CheckpointSubmission | undefined {
  const obj = asObject(value)
  if (!obj) return undefined
  const items = (Array.isArray(obj['items']) ? obj['items'] : []).flatMap((raw: unknown) => {
    const item = asObject(raw)
    const stepId = getString(item, 'stepId')
    if (!item || !stepId) return []
    const summary = getString(item, 'summary')
    const artifacts = (Array.isArray(item['artifacts']) ? item['artifacts'] : []).flatMap((entry: unknown) => {
      const artifact = asObject(entry)
      const content = getString(artifact, 'content')
      if (!content) return []
      const kind = getString(artifact, 'kind')
      return [{ ...(kind ? { kind } : {}), content }]
    })
    const attemptId = getString(item, 'attemptId')
    const caseId = getString(item, 'caseId')
    return [
      {
        stepId,
        ...(attemptId ? { attemptId } : {}),
        ...(caseId ? { caseId } : {}),
        ...(summary ? { summary } : {}),
        artifacts,
      },
    ]
  })
  const instructions = getString(obj, 'instructions')
  if (items.length === 0 && !instructions) return undefined
  return { items, ...(instructions ? { instructions } : {}) }
}

/**
 * Defensively extract the human interactions from a `getInteractions` payload.
 */
export function extractInteractions(payload: unknown): HumanInteraction[] {
  return asInteractionArray(payload).map((item, index) => {
    const obj = asObject(item) ?? {}
    const payloadObj = asObject(obj['payload']) ?? {}
    const interaction: HumanInteraction = {
      interactionId: getString(obj, 'interactionId') ?? getString(obj, 'id') ?? `interaction-${index + 1}`,
      stepId: getString(obj, 'stepId') ?? getString(payloadObj, 'stepId') ?? '',
      interactionType: getString(obj, 'interactionType') ?? getString(obj, 'type') ?? 'unknown',
      status: getString(obj, 'status') ?? 'unknown',
    }
    const workflowId = getString(obj, 'workflowId')
    if (workflowId) interaction.workflowId = workflowId
    const revision = getNumber(obj, 'revision')
    if (revision !== undefined) interaction.revision = revision
    const prompt = getString(payloadObj, 'prompt') ?? getString(payloadObj, 'question') ?? getString(obj, 'prompt')
    if (prompt) interaction.prompt = prompt
    const questionType =
      getString(obj, 'questionType') ?? getString(payloadObj, 'questionType') ?? getString(payloadObj, 'type')
    if (questionType) interaction.questionType = questionType
    const rawOptions = payloadObj['options'] ?? obj['options']
    if (Array.isArray(rawOptions)) interaction.options = rawOptions.filter((o): o is string => typeof o === 'string')
    const actions = extractActions(payloadObj['actions'] ?? obj['actions'])
    if (actions) interaction.actions = actions
    const recipient = getString(payloadObj, 'recipient') ?? getString(obj, 'recipient')
    if (recipient) interaction.recipient = recipient
    const recipientRole = getString(obj, 'recipientRole') ?? getString(payloadObj, 'recipientRole')
    if (recipientRole) interaction.recipientRole = recipientRole
    const namespaceId = getString(obj, 'namespaceId') ?? getString(payloadObj, 'namespaceId')
    if (namespaceId) interaction.namespaceId = namespaceId
    const executionId = getString(obj, 'executionId') ?? getString(payloadObj, 'executionId')
    if (executionId) interaction.executionId = executionId
    const createdAt = getString(obj, 'createdAt') ?? getString(payloadObj, 'createdAt')
    if (createdAt) interaction.createdAt = createdAt
    const submission = extractSubmission(obj['submission'] ?? payloadObj['submission'])
    if (submission) interaction.submission = submission
    return interaction
  })
}

// ---------------------------------------------------------------------------
// Attempts
// ---------------------------------------------------------------------------

function asAttemptArray(payload: unknown): unknown[] {
  if (Array.isArray(payload)) return payload
  const obj = asObject(payload)
  if (!obj) return []
  if (Array.isArray(obj['items'])) return obj['items'] as unknown[]
  if (Array.isArray(obj['data'])) return obj['data'] as unknown[]
  return []
}

/**
 * Defensively extract the real agent execution attempts from a `getAttempts` payload.
 */
export function extractAttempts(payload: unknown): AgentAttempt[] {
  return asAttemptArray(payload).map((item, index) => {
    const obj = asObject(item) ?? {}
    const attempt: AgentAttempt = {
      attemptId: getString(obj, 'attemptId') ?? getString(obj, 'id') ?? `attempt-${index + 1}`,
      stepId: getString(obj, 'stepId') ?? '',
      attemptNumber: getNumber(obj, 'attemptNumber') ?? 0,
      agentName: getString(obj, 'agentName') ?? '',
      status: getString(obj, 'status') ?? 'unknown',
      caseId: getString(obj, 'caseId') ?? '',
    }
    const effectiveMandate = getString(obj, 'effectiveMandate')
    if (effectiveMandate) attempt.effectiveMandate = effectiveMandate
    const resolvedModel = asObject(obj['resolvedModel'])
    const provider = getString(resolvedModel, 'provider')
    const model = getString(resolvedModel, 'model')
    if (provider && model) attempt.resolvedModel = { provider, model }
    const failureCode = getString(obj, 'failureCode')
    if (failureCode) attempt.failureCode = failureCode
    const resultEvidenceId = getString(obj, 'resultEvidenceId')
    if (resultEvidenceId) attempt.resultEvidenceId = resultEvidenceId
    const revision = getNumber(obj, 'revision')
    if (revision !== undefined) attempt.revision = revision
    const createdAt = getString(obj, 'createdAt')
    if (createdAt) attempt.createdAt = createdAt
    const startedAt = getString(obj, 'startedAt')
    if (startedAt) attempt.startedAt = startedAt
    const completedAt = getString(obj, 'completedAt')
    if (completedAt) attempt.completedAt = completedAt
    const activeDurationMs = getNumber(obj, 'activeDurationMs')
    if (activeDurationMs !== undefined) attempt.activeDurationMs = activeDurationMs
    const activeSince = getString(obj, 'activeSince')
    if (activeSince) attempt.activeSince = activeSince
    const waitingDurationMs = getNumber(obj, 'waitingDurationMs')
    if (waitingDurationMs !== undefined) attempt.waitingDurationMs = waitingDurationMs
    const waitingSince = getString(obj, 'waitingSince')
    if (waitingSince) attempt.waitingSince = waitingSince
    const correctionCycleId = getString(obj, 'correctionCycleId')
    if (correctionCycleId) attempt.correctionCycleId = correctionCycleId
    const correctionCycleNumber = getNumber(obj, 'correctionCycleNumber')
    if (correctionCycleNumber !== undefined) attempt.correctionCycleNumber = correctionCycleNumber
    const triggeringExecutionId = getString(obj, 'triggeringExecutionId')
    if (triggeringExecutionId) attempt.triggeringExecutionId = triggeringExecutionId
    return attempt
  })
}

// ---------------------------------------------------------------------------
// Allowed actions & blockers
// ---------------------------------------------------------------------------

/**
 * Defensively extract `allowedActions` from a `getActions` payload.
 */
export function extractAllowedActions(payload: unknown): AllowedAction[] {
  const actions: AllowedAction[] = []
  for (const item of asList(payload, 'allowedActions')) {
    const obj = asObject(item)
    if (!obj) continue
    const type = getString(obj, 'type')
    if (!type) continue
    const action: AllowedAction = { type: type as AllowedActionType }
    const stepKind = getString(obj, 'stepKind')
    if (stepKind === 'agent' || stepKind === 'code') action.stepKind = stepKind
    const label = getString(obj, 'label')
    if (label) action.label = label
    const interactionId = getString(obj, 'interactionId')
    if (interactionId) action.interactionId = interactionId
    const stepId = getString(obj, 'stepId')
    if (stepId) action.stepId = stepId
    const attemptId = getString(obj, 'attemptId')
    if (attemptId) action.attemptId = attemptId
    const caseId = getString(obj, 'caseId')
    if (caseId) action.caseId = caseId
    const questionEventId = getString(obj, 'questionEventId')
    if (questionEventId) action.questionEventId = questionEventId
    const pauseEventId = getString(obj, 'pauseEventId')
    if (pauseEventId) action.pauseEventId = pauseEventId
    const expectedRevision = getNumber(obj, 'expectedRevision')
    if (expectedRevision !== undefined) action.expectedRevision = expectedRevision
    actions.push(action)
  }
  return actions
}

/**
 * Defensively extract `blockers` from a `getActions` payload.
 */
export function extractBlockers(payload: unknown): WorkflowBlocker[] {
  const blockers: WorkflowBlocker[] = []
  for (const item of asList(payload, 'blockers')) {
    const obj = asObject(item)
    if (!obj) continue
    const code = getString(obj, 'code') ?? 'UNKNOWN_RUNTIME'
    const message = getString(obj, 'message')
    const label = getString(obj, 'label') ?? message ?? getString(obj, 'details') ?? code
    const blocker: WorkflowBlocker = { code: code as BlockerCode, label }
    const stepId = getString(obj, 'stepId')
    if (stepId) blocker.stepId = stepId
    if (message) blocker.message = message
    const details = getString(obj, 'details')
    if (details) blocker.details = details
    const decision = asObject(obj['decision'])
    const decisionActionId = getString(decision, 'actionId')
    if (decisionActionId) {
      const actorId = getString(decision, 'actorId')
      const decidedAt = getString(decision, 'decidedAt')
      const targetStepId = getString(decision, 'targetStepId')
      blocker.decision = {
        actionId: decisionActionId,
        ...(actorId ? { actorId } : {}),
        ...(decidedAt ? { decidedAt } : {}),
        ...(targetStepId ? { targetStepId } : {}),
      }
    }
    blockers.push(blocker)
  }
  return blockers
}
