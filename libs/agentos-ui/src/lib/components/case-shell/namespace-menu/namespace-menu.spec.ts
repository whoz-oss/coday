import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { buildNamespaceMenu, compareNamespaceNames } from './namespace-menu'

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
  const all = [
    ns('c', 'Finance'),
    ns('b', 'Equipement'),
    ns('me', 'Marie', { personal: true }),
    ns('a', 'Équipe produit', { favorite: true }),
  ]

  it('pins the favorite and lists every other namespace, personal first then alphabetical', () => {
    const menu = buildNamespaceMenu(all, '')
    expect(menu.favorite?.id).toBe('a')
    expect(names(menu.others)).toEqual(['Marie', 'Equipement', 'Finance'])
  })

  it('does not repeat a favorite that is personal', () => {
    const me = ns('me', 'Marie', { personal: true, favorite: true })
    expect(buildNamespaceMenu([me], '')).toEqual({ favorite: me, others: [] })
  })

  it('lists all namespaces with no pinned entry when there is no favorite', () => {
    const menu = buildNamespaceMenu(all.filter((item) => !item.favorite), '')
    expect(menu.favorite).toBeNull()
    expect(names(menu.others)).toEqual(['Marie', 'Equipement', 'Finance'])
  })

  it('is empty for an empty list', () => {
    expect(buildNamespaceMenu([], '')).toEqual({ favorite: null, others: [] })
  })

  it('does not mutate the list it is given', () => {
    const list = [ns('b', 'Bravo'), ns('a', 'Alpha')]
    buildNamespaceMenu(list, '')
    expect(names(list)).toEqual(['Bravo', 'Alpha'])
  })

  describe('sorting', () => {
    it('ignores case', () => {
      const menu = buildNamespaceMenu([ns('b', 'bravo'), ns('a', 'Alpha'), ns('c', 'CHARLIE')], '')
      expect(names(menu.others)).toEqual(['Alpha', 'bravo', 'CHARLIE'])
    })

    it('ignores accents', () => {
      const menu = buildNamespaceMenu([ns('z', 'Zèbre'), ns('e', 'Équipe'), ns('f', 'Foo')], '')
      expect(names(menu.others)).toEqual(['Équipe', 'Foo', 'Zèbre'])
    })

    it('orders numbers numerically', () => {
      const menu = buildNamespaceMenu([ns('10', 'ns 10'), ns('2', 'ns 2'), ns('1', 'ns 1')], '')
      expect(names(menu.others)).toEqual(['ns 1', 'ns 2', 'ns 10'])
      expect(compareNamespaceNames(ns('2', 'ns 2'), ns('10', 'ns 10'))).toBeLessThan(0)
    })
  })

  it.each(['equip', 'ÉQUIPE', '  equipe  '])('pins the matching favorite for query %s', (query) => {
    const menu = buildNamespaceMenu(all, query)
    expect(menu.favorite?.id).toBe('a')
    expect(names(menu.others)).toEqual(['Equipement'])
  })

  it('hides the favorite when it does not match', () => {
    const menu = buildNamespaceMenu(all, 'fin')
    expect(menu.favorite).toBeNull()
    expect(names(menu.others)).toEqual(['Finance'])
  })

  it('treats a blank query as no query', () => {
    expect(buildNamespaceMenu(all, '   ')).toEqual(buildNamespaceMenu(all, ''))
  })

  it('finds nothing when nothing matches', () => {
    expect(buildNamespaceMenu(all, 'zzz')).toEqual({ favorite: null, others: [] })
  })
})
