import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import {
  compareNamespaceNames,
  NAMESPACE_VISIBILITY_THRESHOLD,
  visibleNamespaces,
  NamespaceVisibility,
} from './namespace-visibility'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const ids = (list: NamespaceListItem[]): string[] => list.map((item) => item.id)

/** `count` plain namespaces n1..n<count>, plus the given overrides by id. */
const many = (count: number, overrides: Record<string, Partial<NamespaceListItem>> = {}): NamespaceListItem[] =>
  Array.from({ length: count }, (_, i) => ns(`n${i + 1}`, `Namespace ${i + 1}`, overrides[`n${i + 1}`]))

const allIds = (result: NamespaceVisibility): string[] => [...ids(result.shown), ...ids(result.hidden)].sort()

describe('visibleNamespaces', () => {
  it('has a threshold of 5', () => {
    expect(NAMESPACE_VISIBILITY_THRESHOLD).toBe(5)
  })

  describe('up to the threshold', () => {
    it('shows every namespace and is not collapsible, for a member and for a platform admin alike', () => {
      for (const role of [NamespaceListItemRoleEnum.MEMBER, NamespaceListItemRoleEnum.SUPER_ADMIN]) {
        const list = many(3, { n1: { role }, n2: { role, favorite: true }, n3: { role } })

        const result = visibleNamespaces(list, null, '', false)

        expect(ids(result.shown)).toEqual(['n1', 'n2', 'n3'])
        expect(result.hidden).toEqual([])
        expect(result.collapsible).toBe(false)
      }
    })

    it('shows every namespace when there are exactly 5', () => {
      const result = visibleNamespaces(many(5), null, '', false)

      expect(result.shown).toHaveLength(5)
      expect(result.hidden).toEqual([])
      expect(result.collapsible).toBe(false)
    })

    it('is empty for an empty list', () => {
      expect(visibleNamespaces([], null, '', false)).toEqual({ shown: [], hidden: [], collapsible: false })
    })

    it('is not changed by starring a first namespace (a member keeps seeing every namespace)', () => {
      const before = visibleNamespaces(many(4), null, '', false)
      const after = visibleNamespaces(many(4, { n2: { favorite: true } }), null, '', false)

      expect(ids(after.shown)).toEqual(ids(before.shown))
      expect(after.hidden).toEqual([])
    })
  })

  describe('above the threshold', () => {
    const list = many(6, { n1: { personal: true }, n2: { favorite: true } })

    it('collapsed: shows the personal, starred and open namespaces, hides the rest', () => {
      const result = visibleNamespaces(list, 'n3', '', false)

      expect(ids(result.shown)).toEqual(['n1', 'n2', 'n3'])
      expect(ids(result.hidden)).toEqual(['n4', 'n5', 'n6'])
      expect(result.collapsible).toBe(true)
    })

    it('collapsed without any pin: nothing but the open namespace is shown', () => {
      const result = visibleNamespaces(many(6), 'n4', '', false)

      expect(ids(result.shown)).toEqual(['n4'])
      expect(result.hidden).toHaveLength(5)
    })

    it('collapsed, nothing pinned nor open: everything is hidden', () => {
      const result = visibleNamespaces(many(6), null, '', false)

      expect(result.shown).toEqual([])
      expect(result.hidden).toHaveLength(6)
      expect(result.collapsible).toBe(true)
    })

    it('expanded: shows every namespace and stays collapsible', () => {
      const result = visibleNamespaces(list, null, '', true)

      expect(ids(result.shown)).toEqual(['n1', 'n2', 'n3', 'n4', 'n5', 'n6'])
      expect(result.hidden).toEqual([])
      expect(result.collapsible).toBe(true)
    })

    it('ignores the role: a platform admin gets the same result as a member', () => {
      const admin = list.map((item) => ({ ...item, role: NamespaceListItemRoleEnum.SUPER_ADMIN }))

      expect(ids(visibleNamespaces(admin, null, '', false).shown)).toEqual(
        ids(visibleNamespaces(list, null, '', false).shown)
      )
    })

    it('unstarring a namespace moves it to the hidden ones, unless it is open', () => {
      const unstarred = many(6, { n1: { personal: true } })

      const closed = visibleNamespaces(unstarred, null, '', false)
      const open = visibleNamespaces(unstarred, 'n2', '', false)

      expect(ids(closed.hidden)).toContain('n2')
      expect(closed.hidden).toHaveLength(5)
      expect(ids(open.shown)).toContain('n2')
    })

    it('starring a namespace moves it from hidden to shown, without hiding any other one', () => {
      const before = visibleNamespaces(many(6), null, '', false)
      const after = visibleNamespaces(many(6, { n4: { favorite: true } }), null, '', false)

      expect(ids(after.shown)).toEqual(['n4'])
      expect(after.hidden).toHaveLength(before.hidden.length - 1)
    })
  })

  describe('with a query', () => {
    const list = [
      ns('a', 'Équipe produit', { favorite: true }),
      ns('b', 'Equipement'),
      ns('c', 'Finance'),
      ns('d', 'Design'),
      ns('e', 'Data'),
      ns('f', 'Legal'),
    ]

    it('filters the whole list, collapsed or expanded, and hides nothing', () => {
      for (const showAll of [false, true]) {
        const result = visibleNamespaces(list, null, 'equip', showAll)

        expect(ids(result.shown)).toEqual(['a', 'b'])
        expect(result.hidden).toEqual([])
      }
    })

    it('ignores case, accents and the spaces around the query', () => {
      expect(ids(visibleNamespaces(list, null, 'ÉQUIPE P', false).shown)).toEqual(['a'])
      expect(ids(visibleNamespaces(list, null, '  finance  ', false).shown)).toEqual(['c'])
    })

    it('filters a short list too', () => {
      expect(ids(visibleNamespaces(list.slice(0, 3), null, 'fin', false).shown)).toEqual(['c'])
    })

    it('stays collapsible whatever the query', () => {
      expect(visibleNamespaces(list, null, 'fin', false).collapsible).toBe(true)
      expect(visibleNamespaces(list.slice(0, 3), null, 'fin', false).collapsible).toBe(false)
    })

    it('finds nothing when nothing matches', () => {
      expect(visibleNamespaces(list, null, 'zzz', false).shown).toEqual([])
    })

    it('treats a blank query as no query', () => {
      const result = visibleNamespaces(list, null, '   ', false)

      expect(ids(result.shown)).toEqual(['a'])
      expect(result.hidden).toHaveLength(5)
    })
  })

  it('honours a custom threshold', () => {
    const list = many(3, { n1: { favorite: true } })

    expect(visibleNamespaces(list, null, '', false, 3).collapsible).toBe(false)
    const result = visibleNamespaces(list, null, '', false, 2)
    expect(result.collapsible).toBe(true)
    expect(ids(result.shown)).toEqual(['n1'])
    expect(ids(result.hidden)).toEqual(['n2', 'n3'])
  })

  it('keeps the input order in shown and hidden', () => {
    const list = [
      ns('z', 'Zed', { favorite: true }),
      ns('y', 'Yak'),
      ns('a', 'Alpha', { favorite: true }),
      ns('b', 'Bravo'),
      ns('c', 'Charlie'),
      ns('d', 'Delta'),
    ]

    const result = visibleNamespaces(list, null, '', false)

    expect(ids(result.shown)).toEqual(['z', 'a'])
    expect(ids(result.hidden)).toEqual(['y', 'b', 'c', 'd'])
  })

  it('loses and duplicates no namespace without a query', () => {
    const list = many(8, { n1: { personal: true }, n3: { favorite: true } })

    for (const showAll of [false, true]) {
      expect(allIds(visibleNamespaces(list, 'n5', '', showAll))).toEqual(ids(list).sort())
    }
  })

  it('does not mutate its input', () => {
    const list = [ns('b', 'Bravo', { favorite: true }), ns('a', 'Alpha'), ...many(5)]
    const snapshot = list.map((item) => ({ ...item }))

    visibleNamespaces(list, null, '', false)
    visibleNamespaces(list, null, 'alp', true)

    expect(list).toEqual(snapshot)
  })
})

describe('compareNamespaceNames', () => {
  it('orders numbers numerically', () => {
    expect(compareNamespaceNames(ns('2', 'ns 2'), ns('10', 'ns 10'))).toBeLessThan(0)
    expect(
      [ns('10', 'ns 10'), ns('2', 'ns 2'), ns('1', 'ns 1')].sort(compareNamespaceNames).map((n) => n.name)
    ).toEqual(['ns 1', 'ns 2', 'ns 10'])
  })

  it('ignores case and accents', () => {
    const sorted = [ns('z', 'Zèbre'), ns('e', 'Équipe'), ns('f', 'foo'), ns('b', 'Bar')].sort(compareNamespaceNames)

    expect(sorted.map((n) => n.name)).toEqual(['Bar', 'Équipe', 'foo', 'Zèbre'])
  })
})
