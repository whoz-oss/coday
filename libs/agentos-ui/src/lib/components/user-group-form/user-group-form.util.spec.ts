import { UserGroupMemberRoleEnum as Role } from '@whoz-oss/agentos-api-client'
import {
  computeAdminDelta,
  computeMemberDiff,
  describeLimitOverflows,
  memberLabel,
  mergeMemberPage,
  SelectedMember,
  orderAgentsForGroup,
} from './user-group-form.util'

const row = (externalId: string, role: Role, roleEdited?: boolean): SelectedMember => ({
  externalId,
  label: externalId,
  role,
  roleEdited,
})
const server = (externalId: string, role: Role) => ({ externalId, userId: `id-${externalId}`, role })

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

describe('mergeMemberPage', () => {
  it('records every page row in the baseline but never duplicates a displayed row', () => {
    const rows = [row('bob', Role.MEMBER)]
    const { rows: merged, baseline } = mergeMemberPage(rows, new Map(), [
      server('bob', Role.ADMIN),
      server('carol', Role.MEMBER),
    ])

    expect(merged.map((r) => r.externalId)).toEqual(['bob', 'carol'])
    expect(baseline.get('bob')).toBe(Role.ADMIN)
    expect(baseline.get('carol')).toBe(Role.MEMBER)
  })

  it('shows the server role of a locally added member unless the user edited it', () => {
    const rows = [row('bob', Role.MEMBER), row('dave', Role.ADMIN, true)]
    const { rows: merged } = mergeMemberPage(rows, new Map(), [server('bob', Role.ADMIN), server('dave', Role.MEMBER)])

    expect(merged.map((r) => r.role)).toEqual([Role.ADMIN, Role.ADMIN])
  })

  it('keeps the baseline of a member removed locally, so it is neither re-displayed nor forgotten', () => {
    const first = mergeMemberPage([], new Map(), [server('alice', Role.ADMIN)])
    const afterRemoval = first.rows.filter((r) => r.externalId !== 'alice')
    const { rows, baseline } = mergeMemberPage(afterRemoval, first.baseline, [server('bob', Role.MEMBER)])

    expect(rows.map((r) => r.externalId)).toEqual(['bob'])
    expect(baseline.has('alice')).toBe(true)
  })

  it('shows the server role of a typed-in member whose page loads later, and sends no demotion', () => {
    const typedIn = [row('zed', Role.MEMBER)]
    const { rows, baseline } = mergeMemberPage(typedIn, new Map(), [server('zed', Role.ADMIN)])

    expect(rows[0]!.role).toBe(Role.ADMIN)
    expect(computeAdminDelta(baseline, rows)).toEqual({ toAdd: [], toRemove: [] })
  })

  it('keeps an explicit role change on a typed-in member when its page loads later', () => {
    const typedIn = [row('zed', Role.MEMBER, true)]
    const { rows, baseline } = mergeMemberPage(typedIn, new Map(), [server('zed', Role.ADMIN)])

    expect(rows[0]!.role).toBe(Role.MEMBER)
    expect(computeAdminDelta(baseline, rows)).toEqual({ toAdd: [], toRemove: ['zed'] })
  })
})

describe('computeAdminDelta', () => {
  const baseline = new Map([
    ['alice', Role.ADMIN],
    ['bob', Role.MEMBER],
  ])

  it('promotes and demotes against the server roles, leaving unchanged loaded members alone', () => {
    const delta = computeAdminDelta(baseline, [
      row('alice', Role.MEMBER),
      row('bob', Role.ADMIN),
      row('new', Role.ADMIN),
      row('same', Role.MEMBER),
    ])

    expect(delta).toEqual({ toAdd: ['bob', 'new'], toRemove: ['alice'] })
  })

  it('leaves loaded members untouched when their role did not change', () => {
    expect(computeAdminDelta(baseline, [row('alice', Role.ADMIN), row('bob', Role.MEMBER)])).toEqual({
      toAdd: [],
      toRemove: [],
    })
  })

  it('never demotes a MEMBER row the form has not loaded as ADMIN', () => {
    expect(computeAdminDelta(baseline, [row('unloaded', Role.MEMBER), row('bob', Role.MEMBER, true)])).toEqual({
      toAdd: [],
      toRemove: [],
    })
  })

  it('promotes a typed-in member picked as ADMIN', () => {
    expect(computeAdminDelta(baseline, [row('unloaded', Role.ADMIN)])).toEqual({
      toAdd: ['unloaded'],
      toRemove: [],
    })
  })

  it('demotes a loaded admin explicitly set to MEMBER', () => {
    expect(computeAdminDelta(baseline, [row('alice', Role.MEMBER, true)]).toRemove).toEqual(['alice'])
  })
})

describe('describeLimitOverflows', () => {
  const ids = (count: number) => Array.from({ length: count }, (_, i) => `id${i}`)
  const leaveOut = (excess: number) => `Leave out ${excess}.`

  it('accepts exactly 200 ids and nothing', () => {
    expect(describeLimitOverflows([{ label: 'members to add', ids: ids(200), remedy: leaveOut }])).toBeNull()
    expect(describeLimitOverflows([])).toBeNull()
  })

  it('names the set, the excess and the set remedy for 201 ids', () => {
    expect(describeLimitOverflows([{ label: 'members to add', ids: ids(201), remedy: leaveOut }])).toBe(
      'Too many members to add: 201, 1 over the limit of 200. Leave out 1.'
    )
  })

  it('only asks to deselect when the set has no remedy', () => {
    expect(describeLimitOverflows([{ label: 'agents', ids: ids(250) }])).toBe(
      'Too many agents: 250, 50 over the limit of 200. Deselect 50.'
    )
  })

  it('reports every set over the limit and skips those within it', () => {
    const message = describeLimitOverflows([
      { label: 'members to add', ids: ids(201), remedy: leaveOut },
      { label: 'members to remove', ids: ids(200), remedy: leaveOut },
      { label: 'admin demotions', ids: ids(203), remedy: leaveOut },
    ])

    expect(message).toContain('Too many members to add: 201')
    expect(message).not.toContain('members to remove')
    expect(message).toContain('Too many admin demotions: 203, 3 over')
  })
})
