import { FactoryApiError } from './factory-api.service'

/** What went wrong with a governed step command (retry, research resumption). */
export type StepFeedbackKind = 'conflict' | 'collision' | 'error'

/** One feedback line shown under the form of the step it concerns. */
export interface StepFeedback {
  stepId: string
  kind: StepFeedbackKind
  message: string
}

/** The idempotency key was already used for a different request (HTTP 409, machine code of the backend). */
export function isIdempotencyKeyCollision(error: FactoryApiError): boolean {
  return error.code === 'IDEMPOTENCY_KEY_COLLISION'
}

/**
 * Business refusals of an agent continuation (HTTP 409): their backend message is the reason, so it is shown
 * instead of the generic "workflow has changed" sentence.
 */
const CONTINUATION_REFUSAL_CODES: ReadonlySet<string> = new Set([
  'AGENT_CONTINUATION_STALE',
  'AGENT_CONTINUATION_NOT_ALLOWED',
])

/**
 * Classify a failed step command: a key collision, a refused continuation (with its reason), a stale/conflicting
 * state (any other 409) or a plain error.
 * `subject` completes the collision and refusal sentences ("The retry was not resent.").
 */
export function stepCommandFeedback(stepId: string, error: FactoryApiError, subject: string): StepFeedback {
  if (isIdempotencyKeyCollision(error)) {
    return {
      stepId,
      kind: 'collision',
      message: `The submission key already exists with different content. The ${subject} was not resent.`,
    }
  }
  if (error.code === 'SUB_CASE_RECOVERY_REFUSED') {
    const reason = error.details?.['reason']
    return {
      stepId,
      kind: 'conflict',
      message: `Sub-case recovery refused (${typeof reason === 'string' ? reason : 'unknown reason'}). Manual intervention is required.`,
    }
  }
  if (error.status === 409 && CONTINUATION_REFUSAL_CODES.has(error.code)) {
    const reason = error.message.trim()
    return {
      stepId,
      kind: 'conflict',
      message: `The ${subject} was refused: ${reason || 'no reason given.'} Allowed actions have been refreshed; review the new state.`,
    }
  }
  if (error.status === 409) {
    return {
      stepId,
      kind: 'conflict',
      message: 'The workflow has changed. Allowed actions have been refreshed; review the new state.',
    }
  }
  return { stepId, kind: 'error', message: error.message }
}
