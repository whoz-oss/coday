import type { NotificationItem } from '@whoz-oss/agentos-api-client'
import {
  NOTIFICATION_ERROR_DETAIL,
  NOTIFICATION_PREVIEW_MAX_CHARS,
  NotificationContent,
  presentNotification,
  toNotificationContent,
} from './notification-content'

function item(
  typeId: string,
  variables: Record<string, unknown> | null,
  overrides: Partial<NotificationItem> = {}
): NotificationItem {
  return {
    id: 'n-1',
    typeId,
    title: 'Server title',
    createdAt: '2026-12-02T10:00:00Z',
    expiresAt: '2027-01-01T10:00:00Z',
    entity: { type: 'Case', id: 'case-1' },
    variables: variables === null ? null : { namespaceId: 'ns-1', ...variables },
    ...overrides,
  } as NotificationItem
}

/** The parser and the presenter, as every surface chains them. */
function present(notification: NotificationItem) {
  return presentNotification(toNotificationContent(notification))
}

describe('toNotificationContent', () => {
  it('reads a question', () => {
    expect(
      toNotificationContent(
        item('agent.question', {
          sourceEventId: 'q-9',
          agentName: 'Archay',
          question: 'Proceed?',
          questionType: 'OPEN_CHOICE',
          options: ['Yes', 'No', 3],
        })
      )
    ).toEqual({
      kind: 'question',
      agentName: 'Archay',
      question: 'Proceed?',
      options: ['Yes', 'No'],
      sourceEventId: 'q-9',
    })
  })

  it('gives a free-text question no options', () => {
    expect(
      toNotificationContent(item('agent.question', { question: 'Why?', questionType: 'FREE_TEXT', options: ['x'] }))
    ).toMatchObject({ kind: 'question', options: [], sourceEventId: null })
  })

  it('reads a confirmation', () => {
    expect(
      toNotificationContent(
        item('agent.confirmation_required', {
          sourceEventId: 'p-3',
          toolName: 'FILES__remove',
          inputPreview: '{"path":"a"}',
        })
      )
    ).toEqual({
      kind: 'confirmation',
      toolName: 'FILES__remove',
      inputPreview: '{"path":"a"}',
      sourceEventId: 'p-3',
    })
  })

  it('reads a finished agent', () => {
    expect(toNotificationContent(item('agent.finished', { agentName: 'Archay' }))).toEqual({
      kind: 'finished',
      agentName: 'Archay',
    })
  })

  it('reads an error without ever reading its message', () => {
    const content = toNotificationContent(item('agent.error', { agentName: 'Sway', message: 'token sk-123 rejected' }))

    expect(content).toEqual({ kind: 'error', agentName: 'Sway' })
    expect(JSON.stringify(content)).not.toContain('sk-123')
  })

  it('reads a mention, its snippet truncated', () => {
    const content = toNotificationContent(item('case.mention', { byName: 'Bob', snippet: 'x'.repeat(200) }))

    expect(content).toEqual({
      kind: 'mention',
      byName: 'Bob',
      snippet: 'x'.repeat(NOTIFICATION_PREVIEW_MAX_CHARS) + '\u2026',
    })
  })

  it('keeps a snippet of exactly the maximum length as it is', () => {
    const snippet = 'y'.repeat(NOTIFICATION_PREVIEW_MAX_CHARS)

    expect(toNotificationContent(item('case.mention', { byName: 'Bob', snippet }))).toMatchObject({ snippet })
  })

  it('reads the author of an added-to-a-case notification from initiatorName', () => {
    expect(toNotificationContent(item('case.added', { initiatorName: 'Alice', caseTitle: 'Plan' }))).toEqual({
      kind: 'added',
      byName: 'Alice',
    })
  })

  it('gives a type it does not know the server title', () => {
    expect(toNotificationContent(item('plugin.type', {}))).toEqual({ kind: 'generic', title: 'Server title' })
  })

  it('never throws, and keeps the kind, when the variables are null or empty', () => {
    for (const variables of [null, {}]) {
      expect(toNotificationContent(item('agent.finished', variables, { entity: undefined })).kind).toBe('finished')
      expect(toNotificationContent(item('agent.question', variables)).kind).toBe('question')
      expect(toNotificationContent(item('agent.confirmation_required', variables)).kind).toBe('confirmation')
      expect(toNotificationContent(item('agent.error', variables)).kind).toBe('error')
      expect(toNotificationContent(item('case.mention', variables)).kind).toBe('mention')
      expect(toNotificationContent(item('case.added', variables)).kind).toBe('added')
    }
  })
})

describe('presentNotification', () => {
  it('words a question: the agent asks, the question is the detail', () => {
    expect(present(item('agent.question', { agentName: 'Archay', question: 'Proceed?' }))).toEqual({
      title: 'Archay asks',
      detail: 'Proceed?',
    })
  })

  it('words a confirmation with its tool and its input preview', () => {
    expect(
      present(item('agent.confirmation_required', { toolName: 'FILES__remove', inputPreview: '{"path":"a"}' }))
    ).toEqual({ title: 'Confirmation needed \u2014 FILES__remove', detail: '{"path":"a"}' })
  })

  it('words a confirmation without a tool name, with no dangling dash', () => {
    expect(present(item('agent.confirmation_required', {}))).toEqual({ title: 'Confirmation needed', detail: null })
  })

  it('words a finished agent, with no detail', () => {
    expect(present(item('agent.finished', { agentName: 'Archay' }))).toEqual({
      title: 'Archay finished',
      detail: null,
    })
  })

  it('words an error naming the agent, with the fixed sentence as the detail', () => {
    expect(present(item('agent.error', { agentName: 'Sway', message: 'secret' }))).toEqual({
      title: 'Error \u2014 Sway',
      detail: NOTIFICATION_ERROR_DETAIL,
    })
  })

  it('words an error of an unknown agent as a bare Error', () => {
    expect(present(item('agent.error', {}))).toEqual({ title: 'Error', detail: NOTIFICATION_ERROR_DETAIL })
  })

  it('words a mention with its snippet', () => {
    expect(present(item('case.mention', { byName: 'Bob', snippet: 'hello @alice' }))).toEqual({
      title: 'Bob mentioned you',
      detail: 'hello @alice',
    })
  })

  it('words an added-to-a-case notification, with no detail', () => {
    expect(present(item('case.added', { initiatorName: 'Alice' }))).toEqual({
      title: 'Alice added you to a case',
      detail: null,
    })
  })

  it('words a type it does not know with the server title and no detail', () => {
    expect(present(item('plugin.type', {}))).toEqual({ title: 'Server title', detail: null })
  })

  it('falls back to the names The agent and Someone when the variables are missing', () => {
    expect(present(item('agent.question', null, { entity: undefined }))).toEqual({
      title: 'The agent asks',
      detail: null,
    })
    expect(present(item('agent.finished', {}))).toEqual({ title: 'The agent finished', detail: null })
    expect(present(item('case.mention', {}))).toEqual({ title: 'Someone mentioned you', detail: null })
    expect(present(item('case.added', null))).toEqual({ title: 'Someone added you to a case', detail: null })
  })

  it('turns an empty detail into null', () => {
    const content: NotificationContent = { kind: 'mention', byName: 'Bob', snippet: '' }

    expect(presentNotification(content).detail).toBeNull()
  })
})
