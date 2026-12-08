import type { NotificationItem } from '@whoz-oss/agentos-api-client'
import { toCompanionNotification } from './companion-notification-mapper'

function item(
  typeId: string,
  variables: Record<string, unknown>,
  overrides: Partial<NotificationItem> = {}
): NotificationItem {
  return {
    id: 'n-1',
    typeId,
    title: typeId,
    createdAt: '2026-12-02T10:00:00Z',
    expiresAt: '2027-01-01T10:00:00Z',
    entity: { type: 'Case', id: 'case-1' },
    variables: { namespaceId: 'ns-1', caseId: 'case-1', ...variables },
    ...overrides,
  }
}

describe('toCompanionNotification', () => {
  it('maps a question to a blocking card keyed by the notification id, carrying the source event id', () => {
    const card = toCompanionNotification(
      item('agent.question', {
        sourceEventId: 'q-9',
        agentName: 'Archay',
        question: 'Proceed?',
        questionType: 'OPEN_CHOICE',
        options: ['Yes', 'No'],
      })
    )

    expect(card).toEqual({
      id: 'n-1',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      kind: 'question',
      blocking: true,
      sourceEventId: 'q-9',
      agentName: 'Archay',
      question: 'Proceed?',
      options: ['Yes', 'No'],
    })
  })

  it('gives a free-text question no options', () => {
    const card = toCompanionNotification(
      item('agent.question', { sourceEventId: 'q-9', question: 'Why?', questionType: 'FREE_TEXT', options: ['x'] })
    )

    expect(card).toMatchObject({ kind: 'question', options: [] })
  })

  it('maps a confirmation to a blocking card with the tool and the preview', () => {
    const card = toCompanionNotification(
      item('agent.confirmation_required', {
        sourceEventId: 'p-3',
        toolName: 'FILES__remove',
        inputPreview: '{"path":"a"}',
      })
    )

    expect(card).toEqual({
      id: 'n-1',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      kind: 'confirmation',
      blocking: true,
      sourceEventId: 'p-3',
      toolName: 'FILES__remove',
      inputPreview: '{"path":"a"}',
    })
  })

  it('maps a finished agent to a non-blocking card', () => {
    expect(toCompanionNotification(item('agent.finished', { agentName: 'Sway' }))).toEqual({
      id: 'n-1',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      kind: 'finished',
      blocking: false,
      agentName: 'Sway',
    })
  })

  it('gives an error the agent, and nothing of the variables, whatever they hold', () => {
    expect(
      toCompanionNotification(item('agent.error', { agentName: 'Sway', message: 'token sk-123 rejected' }))
    ).toEqual({
      id: 'n-1',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      kind: 'error',
      blocking: false,
      agentName: 'Sway',
    })
  })

  it('maps a mention to a non-blocking card, its snippet truncated at 160 characters', () => {
    const card = toCompanionNotification(item('case.mention', { byName: 'Bob', snippet: 'x'.repeat(200) }))

    expect(card).toMatchObject({ kind: 'mention', blocking: false, byName: 'Bob' })
    expect((card as { snippet: string }).snippet).toBe('x'.repeat(160) + '\u2026')
  })

  it('shows nothing for case.added, which the bell lists and the Companion does not', () => {
    expect(toCompanionNotification(item('case.added', { caseTitle: 'Plan' }))).toBeNull()
  })

  it('shows nothing for a type the client does not know', () => {
    expect(toCompanionNotification(item('plugin.type', {}))).toBeNull()
  })

  it('shows nothing for a resolved entry', () => {
    expect(
      toCompanionNotification(item('agent.question', { sourceEventId: 'q-9' }, { resolvedAt: '2026-12-02T10:05:00Z' }))
    ).toBeNull()
  })

  it('shows nothing for an entry that lost its entity or its variables', () => {
    expect(toCompanionNotification(item('agent.finished', {}, { entity: undefined }))).toBeNull()
    expect(toCompanionNotification(item('agent.finished', {}, { variables: {} }))).toBeNull()
    expect(toCompanionNotification(item('agent.finished', {}, { variables: null }))).toBeNull()
  })

  it('shows nothing for an entry without a namespace', () => {
    expect(toCompanionNotification(item('agent.finished', { namespaceId: '' }))).toBeNull()
  })

  it('shows nothing for a question or a confirmation that has no source event to answer', () => {
    expect(toCompanionNotification(item('agent.question', { question: 'Why?' }))).toBeNull()
    expect(toCompanionNotification(item('agent.confirmation_required', { toolName: 'x' }))).toBeNull()
  })
})
