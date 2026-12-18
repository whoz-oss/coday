import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { buildNamespaceMenu } from './namespace-menu'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const ids = (groups: NamespaceListItem[][]): string[][] => groups.map((group) => group.map((item) => item.id))

/** Six namespaces, one over the threshold: Me (personal), Alpha (favorite), then Bravo..Echo. */
const six = (): NamespaceListItem[] => [
  ns('e', 'Echo'),
  ns('me', 'Me', { personal: true }),
  ns('d', 'Delta'),
  ns('a', 'Alpha', { favorite: true }),
  ns('c', 'Charlie'),
  ns('b', 'Bravo'),
]

describe('buildNamespaceMenu', () => {
  describe('up to the threshold', () => {
    it('groups every namespace: favorite, personal, then the others, alphabetically', () => {
      const menu = buildNamespaceMenu(
        [
          ns('c', 'Charlie'),
          ns('s', 'Starred', { favorite: true }),
          ns('me', 'Zed', { personal: true }),
          ns('a', 'Alpha'),
        ],
        '',
        null,
        false
      )

      expect(ids(menu.groups)).toEqual([['s'], ['me'], ['a', 'c']])
      expect(menu.hidden).toEqual([])
      expect(menu.collapsible).toBe(false)
      expect(menu.filtering).toBe(false)
    })

    it('keeps every namespace when a first one is starred (nothing disappears)', () => {
      const menu = buildNamespaceMenu([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')], '', null, false)

      expect(ids(menu.groups)).toEqual([['a'], ['b']])
    })

    it('treats a platform admin like anybody else', () => {
      const SUPER = NamespaceListItemRoleEnum.SUPER_ADMIN
      const menu = buildNamespaceMenu(
        [ns('a', 'Alpha', { role: SUPER }), ns('b', 'Bravo', { role: SUPER })],
        '',
        null,
        false
      )

      expect(ids(menu.groups)).toEqual([['a', 'b']])
    })

    it('drops the empty groups', () => {
      expect(ids(buildNamespaceMenu([ns('me', 'Me', { personal: true })], '', null, false).groups)).toEqual([['me']])
      expect(buildNamespaceMenu([], '', null, false).groups).toEqual([])
    })

    it('does not duplicate a personal namespace that is starred or open', () => {
      const menu = buildNamespaceMenu(
        [ns('me', 'Me', { personal: true, favorite: true }), ns('a', 'Alpha')],
        '',
        'me',
        false
      )

      expect(ids(menu.groups)).toEqual([['me'], ['a']])
    })

    it('does not mutate the list it is given', () => {
      const list = [ns('b', 'Bravo'), ns('a', 'Alpha')]

      buildNamespaceMenu(list, '', null, false)

      expect(list.map((item) => item.id)).toEqual(['b', 'a'])
    })
  })

  describe('above the threshold', () => {
    it('collapsed: shows the favorite, personal and open namespaces, and counts the others as hidden', () => {
      const menu = buildNamespaceMenu(six(), '', 'c', false)

      expect(ids(menu.groups)).toEqual([['a'], ['me'], ['c']])
      expect(menu.hidden.map((item) => item.id).sort()).toEqual(['b', 'd', 'e'])
      expect(menu.collapsible).toBe(true)
      expect(menu.filtering).toBe(false)
    })

    it('expanded: shows every namespace, hides none, stays collapsible', () => {
      const menu = buildNamespaceMenu(six(), '', null, true)

      expect(ids(menu.groups)).toEqual([['a'], ['me'], ['b', 'c', 'd', 'e']])
      expect(menu.hidden).toEqual([])
      expect(menu.collapsible).toBe(true)
    })
  })

  describe('with a query', () => {
    const all = [
      ns('me', 'Marie', { personal: true }),
      ns('a', 'Équipe produit', { favorite: true }),
      ns('b', 'Equipement'),
      ns('c', 'Finance'),
      ns('d', 'Design'),
      ns('e', 'Data'),
    ]

    it('searches every namespace, collapsed or expanded, grouped and sorted, with nothing hidden', () => {
      for (const showAll of [false, true]) {
        const menu = buildNamespaceMenu(all, 'equip', null, showAll)

        expect(ids(menu.groups)).toEqual([['a'], ['b']])
        expect(menu.hidden).toEqual([])
        expect(menu.filtering).toBe(true)
      }
    })

    it('is accent and case insensitive in both directions', () => {
      // 'equipe p' only matches the accented name: 'Equipement' has no space after 'equipe'.
      expect(ids(buildNamespaceMenu(all, 'ÉQUIPE P', null, false).groups)).toEqual([['a']])
      expect(ids(buildNamespaceMenu(all, 'equipe p', null, false).groups)).toEqual([['a']])
      expect(ids(buildNamespaceMenu(all, 'equipe', null, false).groups)).toEqual([['a'], ['b']])
    })

    it('ignores the spaces around the query', () => {
      expect(ids(buildNamespaceMenu(all, '  finance  ', null, false).groups)).toEqual([['c']])
    })

    it('treats a blank query as no query', () => {
      const menu = buildNamespaceMenu(all, '   ', null, false)

      expect(menu.filtering).toBe(false)
      expect(ids(menu.groups)).toEqual([['a'], ['me']])
      expect(menu.hidden).toHaveLength(4)
    })

    it('keeps the favorite first under a filter it matches', () => {
      const menu = buildNamespaceMenu(
        [ns('a', 'Alpha'), ns('b', 'Bravo'), ns('z', 'Brasserie', { favorite: true })],
        'bra',
        null,
        false
      )

      expect(ids(menu.groups)).toEqual([['z'], ['b']])
    })

    it('keeps the personal namespace first when it matches', () => {
      expect(ids(buildNamespaceMenu(all, 'mar', null, false).groups)).toEqual([['me']])
    })

    it('finds nothing when nothing matches', () => {
      const menu = buildNamespaceMenu(all, 'zzz', null, false)

      expect(menu.groups).toEqual([])
      expect(menu.filtering).toBe(true)
    })
  })
})
