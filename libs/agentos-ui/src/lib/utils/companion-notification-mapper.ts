import type { NotificationItem } from '@whoz-oss/agentos-api-client'
import type { CompanionNotification } from '../services/companion-state.service'
import { toNotificationContent } from './notification-content'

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
 * What a card says is the content of the notification (see `toNotificationContent`); this only decides whether there
 * is a card.
 *
 * Null for a type the Companion has no card for (`case.added`, and any type the client does not know), for an entry
 * already resolved, and for one that lost its entity or its variables (the caller can no longer read the case) or
 * that misses what a card needs.
 */
export function toCompanionNotification(item: NotificationItem): CompanionNotification | null {
  const variables = (item.variables ?? {}) as Record<string, unknown>
  const caseId = item.entity?.type === 'Case' ? item.entity.id : null
  const namespaceId = text(variables['namespaceId'])
  if (item.resolvedAt || !caseId || !namespaceId) return null

  const base = { id: item.id, caseId, namespaceId }
  const content = toNotificationContent(item)

  switch (content.kind) {
    case 'question':
    case 'confirmation':
      if (!content.sourceEventId) return null
      return { ...base, ...content, sourceEventId: content.sourceEventId, blocking: true }
    case 'finished':
    case 'error':
    case 'mention':
      return { ...base, ...content, blocking: false }
    case 'added':
    case 'generic':
      return null
  }
}
