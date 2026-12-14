import { FactoryApiError } from './factory-api.service'
import { isIdempotencyKeyCollision, stepCommandFeedback } from './step-command-feedback'

function apiError(code: string, status: number, message = 'boom'): FactoryApiError {
  return { code, status, message, raw: null }
}

describe('step command feedback', () => {
  it('detects a key collision by its machine code, never by the message', () => {
    expect(isIdempotencyKeyCollision(apiError('IDEMPOTENCY_KEY_COLLISION', 409))).toBe(true)
    expect(isIdempotencyKeyCollision(apiError('REVISION_CONFLICT', 409, 'idempotency key reused'))).toBe(false)
    expect(isIdempotencyKeyCollision(apiError('HTTP_500', 500, 'IDEMPOTENCY_KEY_COLLISION'))).toBe(false)
  })

  it('words the collision with the subject of the command', () => {
    expect(stepCommandFeedback('build', apiError('IDEMPOTENCY_KEY_COLLISION', 409), 'retry')).toEqual({
      stepId: 'build',
      kind: 'collision',
      message: 'The submission key already exists with different content. The retry was not resent.',
    })
    expect(stepCommandFeedback('build', apiError('IDEMPOTENCY_KEY_COLLISION', 409), 'resumption').message).toContain(
      'The resumption was not resent.'
    )
  })

  it('explains why sub-case recovery was refused, with a fallback for an invalid reason', () => {
    const error = apiError('SUB_CASE_RECOVERY_REFUSED', 409)
    expect(stepCommandFeedback('build', { ...error, details: { reason: 'ROOT_NOT_IDLE' } }, 'sub-case retry')).toEqual({
      stepId: 'build',
      kind: 'conflict',
      message: 'Sub-case recovery refused (ROOT_NOT_IDLE). Manual intervention is required.',
    })
    expect(stepCommandFeedback('build', { ...error, details: { reason: 1 } }, 'sub-case retry').message).toContain(
      '(unknown reason)'
    )
  })

  it('shows the backend reason when a continuation is refused as stale, then asks to review the new state', () => {
    const observed = apiError('AGENT_CONTINUATION_STALE', 409, 'The agent pause cannot be verified for this attempt.')
    expect(stepCommandFeedback('build', observed, 'continuation')).toEqual({
      stepId: 'build',
      kind: 'conflict',
      message:
        'The continuation was refused: The agent pause cannot be verified for this attempt. Allowed actions have been refreshed; review the new state.',
    })
  })

  it('shows the backend reason when a continuation is not allowed', () => {
    const error = apiError('AGENT_CONTINUATION_NOT_ALLOWED', 409, 'The agent is waiting for a tool confirmation.')
    expect(stepCommandFeedback('build', error, 'continuation')).toEqual({
      stepId: 'build',
      kind: 'conflict',
      message:
        'The continuation was refused: The agent is waiting for a tool confirmation. Allowed actions have been refreshed; review the new state.',
    })
  })

  it('falls back on a neutral reason when a refused continuation carries no message', () => {
    expect(stepCommandFeedback('build', apiError('AGENT_CONTINUATION_STALE', 409, '  '), 'continuation').message).toBe(
      'The continuation was refused: no reason given. Allowed actions have been refreshed; review the new state.'
    )
  })

  it('reports any other 409 as a conflict and the rest as the backend error', () => {
    expect(stepCommandFeedback('build', apiError('REVISION_CONFLICT', 409), 'retry')).toEqual({
      stepId: 'build',
      kind: 'conflict',
      message: 'The workflow has changed. Allowed actions have been refreshed; review the new state.',
    })
    expect(stepCommandFeedback('build', apiError('INVALID_REQUEST', 400, 'Bad input'), 'retry')).toEqual({
      stepId: 'build',
      kind: 'error',
      message: 'Bad input',
    })
  })
})
