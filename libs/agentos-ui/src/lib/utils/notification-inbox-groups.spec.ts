import { NotificationItem } from '@whoz-oss/agentos-api-client'
import { groupNotifications } from './notification-inbox-groups'

describe('groupNotifications', () => {
  const item = (id: string, overrides: Partial<NotificationItem> = {}): NotificationItem => ({
    id,
    typeId: 'case.added',
    title: 'Added to a case',
    createdAt: '2026-12-01T10:00:00Z',
    expiresAt: '2026-12-31T10:00:00Z',
    variables: {},
    ...overrides,
  })
  const view = (entry: NotificationItem) => ({ item: entry, unread: !entry.readAt })

  it('puts the entries of one root case in one group, with the root title and target', () => {
    const root = item('a', {
      entity: { type: 'Case', id: 'root-1' },
      variables: { rootCaseId: 'root-1', rootCaseTitle: 'Plan', caseTitle: 'Plan', namespaceId: 'ns-1' },
    })
    const sub = item('b', {
      entity: { type: 'Case', id: 'sub-1' },
      variables: { rootCaseId: 'root-1', rootCaseTitle: 'Plan', caseTitle: 'Sub task', namespaceId: 'ns-1' },
    })

    const groups = groupNotifications([view(root), view(sub)])

    expect(groups).toHaveLength(1)
    expect(groups[0].key).toBe('case:root-1')
    expect(groups[0].title).toBe('Plan')
    expect(groups[0].target).toEqual({ namespaceId: 'ns-1', caseId: 'root-1' })
    expect(groups[0].entries.map((entry) => entry.item.id)).toEqual(['a', 'b'])
  })

  it('groups a notification with no rootCaseId by its Case entity, titled by the case title', () => {
    const added = item('a', {
      entity: { type: 'Case', id: 'case-1' },
      variables: { caseTitle: 'Roadmap', namespaceId: 'ns-1' },
    })

    const groups = groupNotifications([view(added)])

    expect(groups[0].key).toBe('case:case-1')
    expect(groups[0].title).toBe('Roadmap')
    expect(groups[0].target).toEqual({ namespaceId: 'ns-1', caseId: 'case-1' })
  })

  it('falls back to the start of the root id when no title is known', () => {
    const untitled = item('a', {
      entity: { type: 'Case', id: '12345678-aaaa' },
      variables: { namespaceId: 'ns-1' },
    })

    expect(groupNotifications([view(untitled)])[0].title).toBe('12345678')
  })

  it('keeps an entry that names no readable case alone, with no title and no target', () => {
    const lost = item('a', { entity: undefined, variables: {} })
    const other = item('b', { entity: undefined, variables: {} })

    const groups = groupNotifications([view(lost), view(other)])

    expect(groups.map((group) => group.key)).toEqual(['item:a', 'item:b'])
    expect(groups[0].title).toBeNull()
    expect(groups[0].target).toBeNull()
  })

  it('keeps an entry alone when its namespace is unknown, even with a case', () => {
    const noNamespace = item('a', { entity: { type: 'Case', id: 'case-1' }, variables: { caseTitle: 'Plan' } })

    const groups = groupNotifications([view(noNamespace)])

    expect(groups[0].key).toBe('item:a')
    expect(groups[0].target).toBeNull()
  })

  it('orders the groups by their first entry, and keeps the order of the entries inside a group', () => {
    const make = (id: string, caseId: string) =>
      item(id, { entity: { type: 'Case', id: caseId }, variables: { rootCaseId: caseId, namespaceId: 'ns-1' } })

    const groups = groupNotifications([view(make('1', 'x')), view(make('2', 'y')), view(make('3', 'x'))])

    expect(groups.map((group) => group.key)).toEqual(['case:x', 'case:y'])
    expect(groups[0].entries.map((entry) => entry.item.id)).toEqual(['1', '3'])
  })

  it('counts the unread entries of a group', () => {
    const make = (id: string, readAt?: string) =>
      item(id, {
        readAt,
        entity: { type: 'Case', id: 'x' },
        variables: { rootCaseId: 'x', namespaceId: 'ns-1' },
      })

    const groups = groupNotifications([view(make('1')), view(make('2', '2026-12-01T10:05:00Z')), view(make('3'))])

    expect(groups[0].unreadCount).toBe(2)
  })

  it('returns nothing for an empty inbox', () => {
    expect(groupNotifications([])).toEqual([])
  })
})
