import { hasProjectAdmin, rosterDelta, rosterErrorMessage, toRoster } from './project-members.util'

describe('project members util', () => {
  const member = (id: string, role: 'ADMIN' | 'MEMBER', over: Record<string, unknown> = {}) =>
    ({ id, role, email: `${id}@x.io`, externalId: `${id}@x.io`, ...over }) as never

  describe('toRoster', () => {
    it('labels a member by name, else email, and keeps the guest flag', () => {
      const roster = toRoster([
        member('a', 'ADMIN', { firstname: 'Ada', lastname: 'Lovelace' }),
        member('b', 'MEMBER'),
        member('g', 'MEMBER', { guest: true }),
      ])

      expect(roster.map((entry) => entry.label)).toEqual(['Ada Lovelace', 'b@x.io', 'g@x.io'])
      expect(roster.map((entry) => entry.guest)).toEqual([false, false, true])
      expect(roster[0]).toMatchObject({ userId: 'a', role: 'ADMIN', externalId: 'a@x.io' })
    })
  })

  describe('rosterDelta', () => {
    const original = [
      { userId: 'a', role: 'ADMIN' as const },
      { userId: 'b', role: 'MEMBER' as const },
    ]

    it('is empty when nothing changed', () => {
      expect(rosterDelta(original, original)).toEqual([])
    })

    it('carries the role of a new member and of a member whose role changed', () => {
      const edited = [
        { userId: 'a', role: 'ADMIN' as const },
        { userId: 'b', role: 'ADMIN' as const },
        { userId: 'c', role: 'MEMBER' as const },
      ]

      expect(rosterDelta(original, edited)).toEqual([
        { userId: 'b', role: 'ADMIN' },
        { userId: 'c', role: 'MEMBER' },
      ])
    })

    it('revokes a removed member with no role', () => {
      expect(rosterDelta(original, [{ userId: 'a', role: 'ADMIN' as const }])).toEqual([{ userId: 'b' }])
    })

    it('does not mention the member who is untouched', () => {
      const delta = rosterDelta(original, [...original, { userId: 'c', role: 'MEMBER' as const }])

      expect(delta.map((entry) => entry.userId)).toEqual(['c'])
    })
  })

  describe('hasProjectAdmin', () => {
    it('needs at least one ADMIN', () => {
      expect(hasProjectAdmin([{ role: 'MEMBER' }])).toBe(false)
      expect(hasProjectAdmin([{ role: 'MEMBER' }, { role: 'ADMIN' }])).toBe(true)
      expect(hasProjectAdmin([])).toBe(false)
    })
  })

  describe('rosterErrorMessage', () => {
    it('says what the server refused, without leaking a status', () => {
      expect(rosterErrorMessage(403)).toBe('You cannot change the members of this project.')
      expect(rosterErrorMessage(404)).toContain('cannot see it')
      expect(rosterErrorMessage(422, 'Not a member of the namespace: invite as a guest')).toBe(
        'Not a member of the namespace: invite as a guest'
      )
      expect(rosterErrorMessage(422)).toBe('This change is not allowed for a project.')
      expect(rosterErrorMessage(500)).toBe('The members could not be saved. Please try again.')
    })
  })
})
