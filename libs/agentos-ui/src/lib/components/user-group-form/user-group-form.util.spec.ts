import { computeMemberDiff, memberLabel, orderAgentsForGroup } from './user-group-form.util'

describe('computeMemberDiff', () => {
  it('splits into additions and removals', () => {
    const { toAdd, toRemove } = computeMemberDiff(['alice', 'bob'], ['bob', 'carol'])

    expect(toAdd).toEqual(['carol'])
    expect(toRemove).toEqual(['alice'])
  })

  it('returns empty lists when unchanged', () => {
    const { toAdd, toRemove } = computeMemberDiff(['alice', 'bob'], ['alice', 'bob'])

    expect(toAdd).toEqual([])
    expect(toRemove).toEqual([])
  })

  it('treats a fresh selection as all additions', () => {
    const { toAdd, toRemove } = computeMemberDiff([], ['alice', 'bob'])

    expect(toAdd).toEqual(['alice', 'bob'])
    expect(toRemove).toEqual([])
  })
})

describe('memberLabel', () => {
  it('prefers the full name', () => {
    expect(memberLabel({ firstname: 'Alice', lastname: 'Adams', externalId: 'alice@example.com' })).toBe('Alice Adams')
  })

  it('falls back to first or last name alone', () => {
    expect(memberLabel({ firstname: 'Alice', externalId: 'alice@example.com' })).toBe('Alice')
    expect(memberLabel({ lastname: 'Adams', externalId: 'alice@example.com' })).toBe('Adams')
  })

  it('falls back to the external id when no name is set', () => {
    expect(memberLabel({ externalId: 'alice@example.com' })).toBe('alice@example.com')
  })
})

describe('orderAgentsForGroup', () => {
  const agent = (id: string, name: string) => ({ id, name })

  it('lists the agents already in the group first, each part A to Z', () => {
    const agents = [agent('1', 'Zeta'), agent('2', 'Alpha'), agent('3', 'Mid'), agent('4', 'Beta')]

    const ordered = orderAgentsForGroup(agents, new Set(['1', '3']))

    expect(ordered.map((a) => a.name)).toEqual(['Mid', 'Zeta', 'Alpha', 'Beta'])
  })

  it('ignores case and accents when sorting', () => {
    const agents = [agent('1', 'zeta'), agent('2', 'Écho'), agent('3', 'alpha')]

    const ordered = orderAgentsForGroup(agents, new Set())

    expect(ordered.map((a) => a.name)).toEqual(['alpha', 'Écho', 'zeta'])
  })

  it('sorts numbers numerically', () => {
    const agents = [agent('1', 'ns 10'), agent('2', 'ns 2')]

    expect(orderAgentsForGroup(agents, new Set()).map((a) => a.name)).toEqual(['ns 2', 'ns 10'])
  })

  it('sorts plain A to Z when nothing is added yet', () => {
    const agents = [agent('1', 'Gamma'), agent('2', 'Alpha')]

    expect(orderAgentsForGroup(agents, new Set()).map((a) => a.name)).toEqual(['Alpha', 'Gamma'])
  })
})
