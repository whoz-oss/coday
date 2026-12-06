import { NotificationItem } from '@whoz-oss/agentos-api-client'

/** One header of the inbox: the entries about the same root case, or one entry that names no case. */
export interface NotificationGroup<T> {
  /** `case:<rootCaseId>`, or `item:<id>` for an entry with no readable case. */
  readonly key: string
  /** Root case title; null for an ungrouped entry. */
  readonly title: string | null
  /** Where "Open case" leads; null when there is no case to open. */
  readonly target: { namespaceId: string; caseId: string } | null
  readonly entries: readonly T[]
  readonly unreadCount: number
}

const SHORT_ID_LENGTH = 8

function text(variables: Record<string, unknown>, key: string): string | null {
  const value = variables[key]
  return typeof value === 'string' && value.trim() ? value : null
}

/**
 * Groups inbox entries by root case, like the Companion does: `variables.rootCaseId`, else the Case entity of the
 * notification. An entry with no root case or no namespace (access lost, no entity) stays alone, with no header.
 *
 * Groups keep the order of their first entry, which is the server order (unread first, then newest); entries keep their
 * order inside a group. Pure: it reads the items the server already gave, no call.
 */
export function groupNotifications<T extends { item: NotificationItem; unread: boolean }>(
  views: readonly T[]
): NotificationGroup<T>[] {
  const groups = new Map<string, { title: string | null; target: NotificationGroup<T>['target']; entries: T[] }>()

  for (const view of views) {
    const variables = (view.item.variables ?? {}) as Record<string, unknown>
    const entityCaseId = view.item.entity?.type === 'Case' ? view.item.entity.id : null
    const rootCaseId = text(variables, 'rootCaseId') ?? entityCaseId
    const namespaceId = text(variables, 'namespaceId')

    if (!rootCaseId || !namespaceId) {
      groups.set(`item:${view.item.id}`, { title: null, target: null, entries: [view] })
      continue
    }

    const key = `case:${rootCaseId}`
    const existing = groups.get(key)
    if (existing) {
      existing.entries.push(view)
    } else {
      groups.set(key, {
        title: text(variables, 'rootCaseTitle') ?? text(variables, 'caseTitle') ?? rootCaseId.slice(0, SHORT_ID_LENGTH),
        target: { namespaceId, caseId: rootCaseId },
        entries: [view],
      })
    }
  }

  return [...groups.entries()].map(([key, group]) => ({
    key,
    title: group.title,
    target: group.target,
    entries: group.entries,
    unreadCount: group.entries.filter((entry) => entry.unread).length,
  }))
}
