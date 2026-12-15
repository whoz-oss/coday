import type { NotificationItem } from '@whoz-oss/agentos-api-client'

/** Longest snippet or preview a notification shows. */
export const NOTIFICATION_PREVIEW_MAX_CHARS = 160

/** What an error says: the notification carries no error text, by design (it could quote a secret). */
export const NOTIFICATION_ERROR_DETAIL = 'The run stopped on an error.'

/**
 * What a notification is about, read once from its type and its semantic variables. The bell, the Companion and the
 * browser pop-up all word a notification from this, so that they cannot disagree.
 */
export type NotificationContent =
  | { kind: 'question'; agentName: string; question: string; options: string[]; sourceEventId: string | null }
  | { kind: 'confirmation'; toolName: string; inputPreview: string; sourceEventId: string | null }
  | { kind: 'finished'; agentName: string }
  | { kind: 'error'; agentName: string | null }
  | { kind: 'mention'; byName: string; snippet: string }
  | { kind: 'added'; byName: string }
  /** A type the client has no wording for: the title the server gave it is all there is. */
  | { kind: 'generic'; title: string }

export type NotificationContentKind = NotificationContent['kind']

/** What a notification says: a title, and a detail when there is something more to read. */
export interface NotificationPresentation {
  readonly title: string
  readonly detail: string | null
}

const UNKNOWN_AGENT = 'The agent'
const UNKNOWN_PERSON = 'Someone'

function truncate(text: string, maxChars: number): string {
  return text.length > maxChars ? `${text.slice(0, maxChars)}\u2026` : text
}

function text(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null
}

/**
 * The content of an in-app notification. Never throws and never returns null: an entry whose case the user can no
 * longer read (no entity, no variables) keeps its kind, with fallback names.
 */
export function toNotificationContent(item: NotificationItem): NotificationContent {
  const variables = (item.variables ?? {}) as Record<string, unknown>

  switch (item.typeId) {
    case 'agent.question': {
      const options = Array.isArray(variables['options']) ? (variables['options'] as unknown[]) : []
      return {
        kind: 'question',
        agentName: text(variables['agentName']) ?? UNKNOWN_AGENT,
        question: text(variables['question']) ?? '',
        // A free-text question has none; the server sends none either.
        options:
          variables['questionType'] === 'FREE_TEXT' ? [] : options.filter((o): o is string => typeof o === 'string'),
        sourceEventId: text(variables['sourceEventId']),
      }
    }
    case 'agent.confirmation_required':
      return {
        kind: 'confirmation',
        toolName: text(variables['toolName']) ?? '',
        inputPreview: text(variables['inputPreview']) ?? '',
        sourceEventId: text(variables['sourceEventId']),
      }
    case 'agent.finished':
      return { kind: 'finished', agentName: text(variables['agentName']) ?? UNKNOWN_AGENT }
    case 'agent.error':
      // Nothing else is read: the notification carries no error text.
      return { kind: 'error', agentName: text(variables['agentName']) }
    case 'case.mention':
      return {
        kind: 'mention',
        byName: text(variables['byName']) ?? UNKNOWN_PERSON,
        snippet: truncate(text(variables['snippet']) ?? '', NOTIFICATION_PREVIEW_MAX_CHARS),
      }
    case 'case.added':
      return { kind: 'added', byName: text(variables['initiatorName']) ?? UNKNOWN_PERSON }
    default:
      return { kind: 'generic', title: item.title }
  }
}

/** The one wording of a notification, for every surface that shows it. An empty detail is null. */
export function presentNotification(content: NotificationContent): NotificationPresentation {
  switch (content.kind) {
    case 'question':
      return { title: `${content.agentName} asks`, detail: content.question || null }
    case 'confirmation':
      return {
        title: content.toolName ? `Confirmation needed \u2014 ${content.toolName}` : 'Confirmation needed',
        detail: content.inputPreview || null,
      }
    case 'finished':
      return { title: `${content.agentName} finished`, detail: null }
    case 'error':
      return {
        title: content.agentName ? `Error \u2014 ${content.agentName}` : 'Error',
        detail: NOTIFICATION_ERROR_DETAIL,
      }
    case 'mention':
      return { title: `${content.byName} mentioned you`, detail: content.snippet || null }
    case 'added':
      return { title: `${content.byName} added you to a case`, detail: null }
    case 'generic':
      return { title: content.title, detail: null }
  }
}
