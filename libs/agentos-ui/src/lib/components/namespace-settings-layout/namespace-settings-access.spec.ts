import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NamespaceRole } from '../../services/namespace-role-state.service'
import { canOpenSection, hasAtLeastRole, landingFor, NAMESPACE_SECTION_MINIMUM_ROLE } from './namespace-settings-access'

const { MEMBER, MAINTAINER, ADMIN } = MemberItemRoleEnum

describe('namespace settings access', () => {
  // [segment, member, maintainer, admin/super-admin, unknown role]
  const matrix: Array<[string, boolean, boolean, boolean, boolean]> = [
    ['agent-configs', true, true, true, true],
    ['prompts', true, true, true, true],
    ['skills', true, true, true, true],
    ['auth-settings', true, true, true, true],
    ['integrations', true, true, true, true],
    ['scheduled-prompts', false, true, true, false],
    ['files', false, true, true, false],
    ['tool-invoke', false, true, true, false],
    ['edit', false, false, true, false],
    ['members', false, false, true, false],
    ['user-groups', false, false, true, false],
    ['git', false, false, true, false],
    ['ai-providers', false, false, true, false],
    ['ai-models', false, false, true, false],
    ['usage', false, false, true, false],
    ['cost', false, false, true, false],
  ]

  it('covers every segment of the table', () => {
    expect(matrix.map(([segment]) => segment).sort()).toEqual([...NAMESPACE_SECTION_MINIMUM_ROLE.keys()].sort())
  })

  it.each(matrix)('%s: member=%s maintainer=%s admin=%s unknown=%s', (segment, member, maintainer, admin, unknown) => {
    expect(canOpenSection(MEMBER, segment)).toBe(member)
    expect(canOpenSection(MAINTAINER, segment)).toBe(maintainer)
    expect(canOpenSection(ADMIN, segment)).toBe(admin)
    expect(canOpenSection(null, segment)).toBe(unknown)
  })

  it('raises the bar of a section with a route minimum, never lowers it', () => {
    expect(canOpenSection(MEMBER, 'skills', MAINTAINER)).toBe(false)
    expect(canOpenSection(null, 'skills', MAINTAINER)).toBe(false)
    expect(canOpenSection(MAINTAINER, 'skills', MAINTAINER)).toBe(true)
    expect(canOpenSection(ADMIN, 'skills', MAINTAINER)).toBe(true)
    expect(canOpenSection(MAINTAINER, 'members', MEMBER)).toBe(false)
    expect(canOpenSection(ADMIN, 'nope', MAINTAINER)).toBe(false)
  })

  const roles: NamespaceRole[] = [MEMBER, MAINTAINER, ADMIN, null]
  const unlistedSegments = [undefined, '', 'unknown', 'constructor', 'admin', 'Edit']

  it.each(unlistedSegments.flatMap((segment) => roles.map((role) => [role, segment] as const)))(
    'never opens for %p the unlisted segment %p',
    (role, segment) => {
      expect(canOpenSection(role, segment)).toBe(false)
    }
  )

  it('orders the roles Member < Maintainer < Admin, an unknown role being a Member', () => {
    expect(hasAtLeastRole(MEMBER, MAINTAINER)).toBe(false)
    expect(hasAtLeastRole(MAINTAINER, MAINTAINER)).toBe(true)
    expect(hasAtLeastRole(MAINTAINER, ADMIN)).toBe(false)
    expect(hasAtLeastRole(ADMIN, MAINTAINER)).toBe(true)
    expect(hasAtLeastRole(null, MEMBER)).toBe(true)
    expect(hasAtLeastRole(null, MAINTAINER)).toBe(false)
  })

  it.each([
    [ADMIN, 'edit'],
    [MAINTAINER, 'agent-configs'],
    [MEMBER, 'agent-configs'],
    [null, 'agent-configs'],
  ])('lands a %s on %s', (role, landing) => {
    expect(landingFor(role)).toBe(landing)
  })

  it.each(roles)('lands %p on a page it may open', (role) => {
    expect(canOpenSection(role, landingFor(role))).toBe(true)
  })

  // The TypeScript enum does not protect the runtime: a newer server may send a role this client does not know.
  describe.each([null, 'OWNER', '', 'member'])('a role value the client does not know: %p', (value) => {
    const role = value as unknown as NamespaceRole

    it.each(['agent-configs', 'prompts', 'skills', 'auth-settings', 'integrations'])(
      'ranks as a Member: opens %s',
      (segment) => {
        expect(canOpenSection(role, segment)).toBe(true)
      }
    )

    it.each(['edit', 'members', 'files', 'scheduled-prompts'])('ranks as a Member: does not open %s', (segment) => {
      expect(canOpenSection(role, segment)).toBe(false)
    })

    it('lands on a page it may open (no redirect loop)', () => {
      expect(landingFor(role)).toBe('agent-configs')
      expect(canOpenSection(role, landingFor(role))).toBe(true)
    })
  })
})
