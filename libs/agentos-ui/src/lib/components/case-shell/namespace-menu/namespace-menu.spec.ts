import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { buildNamespaceMenu, compareNamespaceNames, isPlatformAdminList, pinnedNamespaces } from './namespace-menu'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const names = (list: NamespaceListItem[]): string[] => list.map((item) => item.name)

describe('buildNamespaceMenu', () => {
  describe('without a query', () => {
    it('puts the personal namespace first and never among the others', () => {
      const menu = buildNamespaceMenu(
        [ns('a', 'Alpha', { favorite: true }), ns('me', 'Zed', { personal: true, favorite: true })],
        '',
        null
      )

      expect(menu.personal?.id).toBe('me')
      expect(names(menu.others)).toEqual(['Alpha'])
    })

    it('lists only the starred namespaces, in alphabetical order', () => {
      const menu = buildNamespaceMenu(
        [ns('c', 'Charlie', { favorite: true }), ns('b', 'Bravo'), ns('a', 'Alpha', { favorite: true })],
        '',
        null
      )

      expect(names(menu.others)).toEqual(['Alpha', 'Charlie'])
    })

    it('keeps the open namespace visible even when it is not starred', () => {
      const menu = buildNamespaceMenu([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')], '', 'b')

      expect(names(menu.others)).toEqual(['Alpha', 'Bravo'])
    })

    it('does not duplicate the open namespace when it is starred', () => {
      const menu = buildNamespaceMenu([ns('a', 'Alpha', { favorite: true })], '', 'a')

      expect(names(menu.others)).toEqual(['Alpha'])
    })

    it('does not list the open namespace twice when it is the personal one', () => {
      const menu = buildNamespaceMenu(
        [ns('me', 'Me', { personal: true }), ns('a', 'Alpha', { favorite: true })],
        '',
        'me'
      )

      expect(menu.personal?.id).toBe('me')
      expect(names(menu.others)).toEqual(['Alpha'])
    })

    it('lists every namespace alphabetically when nothing is starred', () => {
      const menu = buildNamespaceMenu(
        [ns('me', 'Me', { personal: true }), ns('b', 'Bravo'), ns('a', 'Alpha')],
        '',
        null
      )

      expect(menu.personal?.id).toBe('me')
      expect(names(menu.others)).toEqual(['Alpha', 'Bravo'])
    })

    it('has no personal entry when there is none', () => {
      const menu = buildNamespaceMenu([ns('b', 'Bravo'), ns('a', 'Alpha')], '', null)

      expect(menu.personal).toBeNull()
      expect(names(menu.others)).toEqual(['Alpha', 'Bravo'])
    })

    it('is empty for an empty list', () => {
      expect(buildNamespaceMenu([], '', null)).toEqual({ personal: null, others: [] })
    })

    it('does not mutate the list it is given', () => {
      const list = [ns('b', 'Bravo'), ns('a', 'Alpha')]

      buildNamespaceMenu(list, '', null)

      expect(names(list)).toEqual(['Bravo', 'Alpha'])
    })
  })

  describe('sorting', () => {
    it('ignores case', () => {
      const menu = buildNamespaceMenu([ns('b', 'bravo'), ns('a', 'Alpha'), ns('c', 'CHARLIE')], '', null)

      expect(names(menu.others)).toEqual(['Alpha', 'bravo', 'CHARLIE'])
    })

    it('ignores accents', () => {
      const menu = buildNamespaceMenu([ns('z', 'Zèbre'), ns('e', 'Équipe'), ns('f', 'Foo')], '', null)

      expect(names(menu.others)).toEqual(['Équipe', 'Foo', 'Zèbre'])
    })

    it('orders numbers numerically', () => {
      const menu = buildNamespaceMenu([ns('10', 'ns 10'), ns('2', 'ns 2'), ns('1', 'ns 1')], '', null)

      expect(names(menu.others)).toEqual(['ns 1', 'ns 2', 'ns 10'])
      expect(compareNamespaceNames(ns('2', 'ns 2'), ns('10', 'ns 10'))).toBeLessThan(0)
    })
  })

  describe('with a query', () => {
    const all = [
      ns('me', 'Marie', { personal: true }),
      ns('a', 'Équipe produit', { favorite: true }),
      ns('b', 'Equipement'),
      ns('c', 'Finance'),
    ]

    it('searches across starred and non-starred namespaces, sorted', () => {
      const menu = buildNamespaceMenu(all, 'equip', null)

      expect(menu.personal).toBeNull()
      expect(names(menu.others)).toEqual(['Équipe produit', 'Equipement'])
    })

    it('is accent and case insensitive in both directions', () => {
      // 'equipe p' only matches the accented name: 'Equipement' has no space after 'equipe'.
      expect(names(buildNamespaceMenu(all, 'ÉQUIPE P', null).others)).toEqual(['Équipe produit'])
      expect(names(buildNamespaceMenu(all, 'equipe p', null).others)).toEqual(['Équipe produit'])
      expect(names(buildNamespaceMenu(all, 'equipe', null).others)).toEqual(['Équipe produit', 'Equipement'])
    })

    it('ignores the spaces around the query', () => {
      expect(names(buildNamespaceMenu(all, '  finance  ', null).others)).toEqual(['Finance'])
    })

    it('treats a blank query as no query', () => {
      const menu = buildNamespaceMenu(all, '   ', null)

      expect(menu.personal?.id).toBe('me')
      expect(names(menu.others)).toEqual(['Équipe produit'])
    })

    it('keeps the personal namespace first when it matches', () => {
      const menu = buildNamespaceMenu(all, 'mar', null)

      expect(menu.personal?.id).toBe('me')
      expect(menu.others).toEqual([])
    })

    it('hides the personal namespace when it does not match', () => {
      expect(buildNamespaceMenu(all, 'finance', null).personal).toBeNull()
    })

    it('finds nothing when nothing matches', () => {
      expect(buildNamespaceMenu(all, 'zzz', null)).toEqual({ personal: null, others: [] })
    })
  })
})

describe('platform admin lists', () => {
  const SUPER = NamespaceListItemRoleEnum.SUPER_ADMIN

  it('tells a platform admin list by the SUPER-ADMIN role', () => {
    expect(isPlatformAdminList([ns('a', 'Alpha')])).toBe(false)
    expect(isPlatformAdminList([ns('a', 'Alpha'), ns('b', 'Bravo', { role: SUPER })])).toBe(true)
    expect(isPlatformAdminList([])).toBe(false)
  })

  it('gives a platform admin who starred nothing the personal and the open namespace only, not the platform', () => {
    const menu = buildNamespaceMenu(
      [
        ns('me', 'Me', { personal: true, role: SUPER }),
        ns('a', 'Alpha', { role: SUPER }),
        ns('b', 'Bravo', { role: SUPER }),
      ],
      '',
      'b'
    )

    expect(menu.personal?.id).toBe('me')
    expect(names(menu.others)).toEqual(['Bravo'])
  })

  it('still finds any namespace by name for a platform admin', () => {
    const menu = buildNamespaceMenu([ns('a', 'Alpha', { role: SUPER }), ns('b', 'Bravo', { role: SUPER })], 'alp', null)

    expect(names(menu.others)).toEqual(['Alpha'])
  })
})

describe('pinnedNamespaces', () => {
  it('gives the personal namespace first, then the starred and the open one, alphabetically', () => {
    const pinned = pinnedNamespaces(
      [ns('c', 'Charlie', { favorite: true }), ns('b', 'Bravo'), ns('me', 'Me', { personal: true }), ns('a', 'Alpha')],
      'a'
    )

    expect(names(pinned)).toEqual(['Me', 'Alpha', 'Charlie'])
  })

  it('gives a regular user who starred nothing every namespace', () => {
    expect(names(pinnedNamespaces([ns('b', 'Bravo'), ns('a', 'Alpha')], null))).toEqual(['Alpha', 'Bravo'])
  })
})
