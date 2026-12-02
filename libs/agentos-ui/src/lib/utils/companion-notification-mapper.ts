import type { NotificationItem } from '@whoz-oss/agentos-api-client'
import type { CompanionNotification } from '../services/companion-state.service'

/** Longest snippet or preview the Companion shows, as it always did. */
const PREVIEW_MAX_CHARS = 160

/** What a card says for an error: the notification carries no error text, by design (it could quote a secret). */
export const COMPANION_ERROR_MESSAGE = 'The run stopped on an error.'

function truncate(text: string, maxChars: number): string {
  return text.length > maxChars ? `${text.slice(0, maxChars)}\u2026` : text
}

function text(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null
}

/**
 * The Companion card of an in-app notification, or null when the Companion shows nothing for it.
 *
 * The card carries the id of the notification itself: it is the same record as the bell's entry, and what clears it
 * is that record being resolved. The id of the source event (the question, the pending confirmation) travels apart as
 * `sourceEventId`, and is only what an answer is posted against.
 *
 * Null for a type the Companion does not show (`case.added`), for an entry already resolved, and for one that lost its
 * entity or its variables (the caller can no longer read the case) or that misses what a card needs.
 */
export function toCompanionNotification(item: NotificationItem): CompanionNotification | null {
  const variables = (item.variables ?? {}) as Record<string, unknown>
  const caseId = item.entity?.type === 'Case' ? item.entity.id : null
  const namespaceId = text(variables['namespaceId'])
  if (item.resolvedAt || !caseId || !namespaceId) return null

  const base = { id: item.id, caseId, namespaceId }
  const sourceEventId = text(variables['sourceEventId'])

  switch (item.typeId) {
    case 'agent.question': {
      if (!sourceEventId) return null
      const options = Array.isArray(variables['options']) ? (variables['options'] as unknown[]) : []
      return {
        ...base,
        kind: 'question',
        blocking: true,
        sourceEventId,
        agentName: text(variables['agentName']) ?? '',
        question: text(variables['question']) ?? '',
        // A free-text question has none; the server sends none either.
        options:
          variables['questionType'] === 'FREE_TEXT' ? [] : options.filter((o): o is string => typeof o === 'string'),
      }
    }
    case 'agent.confirmation_required':
      if (!sourceEventId) return null
      return {
        ...base,
        kind: 'confirmation',
        blocking: true,
        sourceEventId,
        toolName: text(variables['toolName']) ?? '',
        inputPreview: text(variables['inputPreview']) ?? '',
      }
    case 'agent.finished':
      return { ...base, kind: 'finished', blocking: false, agentName: text(variables['agentName']) ?? 'The agent' }
    case 'agent.error':
      return { ...base, kind: 'error', blocking: false, message: COMPANION_ERROR_MESSAGE }
    case 'case.mention':
      return {
        ...base,
        kind: 'mention',
        blocking: false,
        byName: text(variables['byName']) ?? 'Someone',
        snippet: truncate(text(variables['snippet']) ?? '', PREVIEW_MAX_CHARS),
      }
    default:
      return null
  }
}
