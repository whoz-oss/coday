import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { buildNamespaceGroups, namespaceInitials, sidebarNamespaces } from './namespace-order'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const ids = (groups: NamespaceListItem[][]): string[][] => groups.map((group) => group.map((item) => item.id))

describe('buildNamespaceGroups', () => {
  it('puts the personal namespace first, then the starred ones, then the others', () => {
    const groups = buildNamespaceGroups([
      ns('o', 'Other'),
      ns('s', 'Starred', { favorite: true }),
      ns('me', 'Me', { personal: true }),
    ])

    expect(ids(groups)).toEqual([['me'], ['s'], ['o']])
  })

  it('sorts the starred and the others alphabetically, with numbers in numeric order', () => {
    const groups = buildNamespaceGroups([
      ns('s2', 'Star 10', { favorite: true }),
      ns('s1', 'star 2', { favorite: true }),
      ns('o3', 'ns 10'),
      ns('o1', 'ns 2'),
      ns('o2', 'Ns 3'),
    ])

    expect(ids(groups)).toEqual([
      ['s1', 's2'],
      ['o1', 'o2', 'o3'],
    ])
  })

  it('drops the empty groups', () => {
    expect(ids(buildNamespaceGroups([ns('a', 'Alpha'), ns('b', 'Bravo')]))).toEqual([['a', 'b']])
    expect(ids(buildNamespaceGroups([ns('me', 'Me', { personal: true })]))).toEqual([['me']])
    expect(buildNamespaceGroups([])).toEqual([])
  })

  it('keeps a personal namespace out of the starred group even when it is starred', () => {
    const groups = buildNamespaceGroups([ns('me', 'Me', { personal: true, favorite: true }), ns('a', 'Alpha')])

    expect(ids(groups)).toEqual([['me'], ['a']])
  })

  it('handles a list with no personal namespace', () => {
    const groups = buildNamespaceGroups([ns('b', 'Bravo'), ns('a', 'Alpha', { favorite: true })])

    expect(ids(groups)).toEqual([['a'], ['b']])
  })

  it('loses and duplicates no namespace', () => {
    const input = [
      ns('me', 'Me', { personal: true }),
      ns('me2', 'Me too', { personal: true }),
      ns('a', 'Alpha', { favorite: true }),
      ns('b', 'Bravo'),
      ns('c', 'Charlie', { favorite: true }),
    ]

    const flat = buildNamespaceGroups(input)
      .flat()
      .map((item) => item.id)

    expect([...flat].sort()).toEqual(['a', 'b', 'c', 'me', 'me2'])
  })

  it('does not mutate its input', () => {
    const input = [ns('b', 'Bravo'), ns('a', 'Alpha')]

    buildNamespaceGroups(input)

    expect(input.map((item) => item.id)).toEqual(['b', 'a'])
  })
})

describe('sidebarNamespaces', () => {
  const SUPER = NamespaceListItemRoleEnum.SUPER_ADMIN
  const shownIds = (result: ReturnType<typeof sidebarNamespaces>) => result.shown.map((item) => item.id)
  const hiddenIds = (result: ReturnType<typeof sidebarNamespaces>) => result.hidden.map((item) => item.id)

  it('shows every namespace of a regular user, starred or not', () => {
    const result = sidebarNamespaces([ns('a', 'Alpha'), ns('b', 'Bravo', { favorite: true })], null)

    expect(shownIds(result)).toEqual(['a', 'b'])
    expect(result.hidden).toEqual([])
  })

  it('shows a platform admin the personal, starred and open namespaces, and hides the others', () => {
    const result = sidebarNamespaces(
      [
        ns('me', 'Me', { personal: true, role: SUPER }),
        ns('s', 'Starred', { favorite: true, role: SUPER }),
        ns('open', 'Open', { role: SUPER }),
        ns('x', 'Other', { role: SUPER }),
        ns('y', 'Yet another', { role: SUPER }),
      ],
      'open'
    )

    expect(shownIds(result)).toEqual(['me', 's', 'open'])
    expect(hiddenIds(result)).toEqual(['x', 'y'])
  })

  it('shows a platform admin who starred nothing the open namespace only (and the personal one, if any)', () => {
    const result = sidebarNamespaces([ns('a', 'Alpha', { role: SUPER }), ns('b', 'Bravo', { role: SUPER })], 'a')

    expect(shownIds(result)).toEqual(['a'])
    expect(hiddenIds(result)).toEqual(['b'])
  })

  it('adds the hidden namespaces whose name the search contains, case-insensitively', () => {
    const all = [
      ns('a', 'Alpha', { role: SUPER }),
      ns('b', 'Bravo team', { role: SUPER }),
      ns('c', 'Charlie', { role: SUPER }),
    ]

    const result = sidebarNamespaces(all, 'a', 'TEAM')

    expect(shownIds(result)).toEqual(['a', 'b'])
    expect(hiddenIds(result)).toEqual(['c'])
  })

  it('loses and duplicates no namespace', () => {
    const all = [ns('a', 'Alpha', { role: SUPER }), ns('b', 'Bravo', { role: SUPER, favorite: true })]
    const result = sidebarNamespaces(all, null)

    expect([...shownIds(result), ...hiddenIds(result)].sort()).toEqual(['a', 'b'])
  })
})

describe('namespaceInitials', () => {
  it.each([
    ['whoz-sprint', 'WS'],
    ['Core', 'CO'],
    ['my team', 'MT'],
    ['snake_case_name', 'SC'],
    ['a.b', 'AB'],
    ['X', 'X'],
    ['  padded  ', 'PA'],
    ['', '?'],
    ['   ', '?'],
  ])('gives the initials of %j: %s', (name, expected) => {
    expect(namespaceInitials(name)).toBe(expected)
  })

  it('gives ? for a missing name', () => {
    expect(namespaceInitials(null)).toBe('?')
    expect(namespaceInitials(undefined)).toBe('?')
  })
})
