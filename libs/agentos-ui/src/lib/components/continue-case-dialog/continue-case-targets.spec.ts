import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { continueTargets } from './continue-case-targets'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const names = (list: NamespaceListItem[]): string[] => list.map((item) => item.name)

describe('continueTargets', () => {
  it('puts the personal namespace first and the others in alphabetical order', () => {
    const targets = continueTargets(
      [ns('c', 'Charlie'), ns('me', 'Zed', { personal: true }), ns('a', 'Alpha'), ns('b', 'bravo')],
      null
    )

    expect(names(targets)).toEqual(['Zed', 'Alpha', 'bravo', 'Charlie'])
  })

  it('leaves the namespace of the case out', () => {
    const targets = continueTargets([ns('a', 'Alpha'), ns('b', 'Bravo'), ns('c', 'Charlie')], 'b')

    expect(names(targets)).toEqual(['Alpha', 'Charlie'])
  })

  it('leaves it out even when it is the personal namespace', () => {
    const targets = continueTargets([ns('me', 'Me', { personal: true }), ns('a', 'Alpha')], 'me')

    expect(names(targets)).toEqual(['Alpha'])
  })

  it('orders numbers numerically and ignores case and accents, like the namespace menu', () => {
    const targets = continueTargets([ns('10', 'ns 10'), ns('2', 'ns 2'), ns('e', 'Équipe'), ns('f', 'foo')], null)

    expect(names(targets)).toEqual(['Équipe', 'foo', 'ns 2', 'ns 10'])
  })

  it('is empty when the case namespace is the only one, or there is none', () => {
    expect(continueTargets([ns('a', 'Alpha')], 'a')).toEqual([])
    expect(continueTargets([], 'a')).toEqual([])
  })

  it('does not mutate the list it is given', () => {
    const list = [ns('b', 'Bravo'), ns('a', 'Alpha')]

    continueTargets(list, null)

    expect(names(list)).toEqual(['Bravo', 'Alpha'])
  })
})
