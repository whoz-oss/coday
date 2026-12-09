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
  it('puts the personal namespace first and the others in alphabetical order when the case namespace is unknown', () => {
    const targets = continueTargets(
      [ns('c', 'Charlie'), ns('me', 'Zed', { personal: true }), ns('a', 'Alpha'), ns('b', 'bravo')],
      null
    )

    expect(names(targets)).toEqual(['Zed', 'Alpha', 'bravo', 'Charlie'])
  })

  it('puts the namespace of the case first', () => {
    const targets = continueTargets([ns('a', 'Alpha'), ns('b', 'Bravo'), ns('c', 'Charlie')], 'b')

    expect(names(targets)).toEqual(['Bravo', 'Alpha', 'Charlie'])
  })

  it('puts the personal namespace second, then the others alphabetically', () => {
    const targets = continueTargets(
      [ns('c', 'Charlie'), ns('me', 'Me', { personal: true }), ns('a', 'Alpha'), ns('s', 'Source')],
      's'
    )

    expect(names(targets)).toEqual(['Source', 'Me', 'Alpha', 'Charlie'])
  })

  it('lists the case namespace once, first, when it is the personal one', () => {
    const targets = continueTargets([ns('a', 'Alpha'), ns('me', 'Me', { personal: true })], 'me')

    expect(names(targets)).toEqual(['Me', 'Alpha'])
  })

  it('gives a one-item list when the case namespace is the only one', () => {
    expect(names(continueTargets([ns('a', 'Alpha')], 'a'))).toEqual(['Alpha'])
  })

  it('keeps the personal namespace first then alphabetical when the case namespace is not in the list', () => {
    const list = [ns('b', 'Bravo'), ns('me', 'Me', { personal: true }), ns('a', 'Alpha')]

    expect(names(continueTargets(list, null))).toEqual(['Me', 'Alpha', 'Bravo'])
    expect(names(continueTargets(list, 'unknown'))).toEqual(['Me', 'Alpha', 'Bravo'])
  })

  it('orders numbers numerically and ignores case and accents, like the namespace menu', () => {
    const targets = continueTargets([ns('10', 'ns 10'), ns('2', 'ns 2'), ns('e', 'Équipe'), ns('f', 'foo')], null)

    expect(names(targets)).toEqual(['Équipe', 'foo', 'ns 2', 'ns 10'])
  })

  it('is empty when there is no namespace', () => {
    expect(continueTargets([], 'a')).toEqual([])
  })

  it('does not mutate the list it is given', () => {
    const list = [ns('b', 'Bravo'), ns('a', 'Alpha')]

    continueTargets(list, 'a')

    expect(names(list)).toEqual(['Bravo', 'Alpha'])
  })
})
