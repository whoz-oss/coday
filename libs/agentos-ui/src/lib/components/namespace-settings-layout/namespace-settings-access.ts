import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import type { NamespaceRole } from '../../services/namespace-role-state.service'

const { MEMBER, MAINTAINER, ADMIN } = MemberItemRoleEnum

/** Minimum role per first path segment under `/:namespaceId` (sub-routes inherit their page's minimum). */
export const NAMESPACE_SECTION_MINIMUM_ROLE: ReadonlyMap<string, MemberItemRoleEnum> = new Map([
  ['agent-configs', MEMBER],
  ['prompts', MEMBER],
  ['skills', MEMBER],
  ['auth-settings', MEMBER],
  ['integrations', MEMBER],
  ['scheduled-prompts', MAINTAINER],
  ['files', MAINTAINER],
  ['tool-invoke', MAINTAINER],
  ['edit', ADMIN],
  ['members', ADMIN],
  ['user-groups', ADMIN],
  ['git', ADMIN],
  ['ai-providers', ADMIN],
  ['ai-models', ADMIN],
  ['usage', ADMIN],
  ['cost', ADMIN],
])

/** Route `data` key raising the minimum role of one sub-route above the one of its section (form, launch). */
export const ROUTE_MINIMUM_ROLE = 'minimumRole'

const RANK: Readonly<Record<MemberItemRoleEnum, number>> = { [MEMBER]: 0, [MAINTAINER]: 1, [ADMIN]: 2 }

/**
 * Super-admin is an ADMIN here; no role (`null`) and any role string this client does not know (a newer server) is a
 * Member, the lowest: the landing page must stay openable, or the guard would redirect to it forever.
 */
export function hasAtLeastRole(role: NamespaceRole, minimum: MemberItemRoleEnum): boolean {
  return (RANK[role ?? MEMBER] ?? RANK[MEMBER]) >= RANK[minimum]
}

/** Fails closed: a segment missing from the table is never open. `routeMinimum` can only raise the section's bar. */
export function canOpenSection(
  role: NamespaceRole,
  segment: string | undefined,
  routeMinimum: MemberItemRoleEnum = MEMBER
): boolean {
  const minimum = segment === undefined ? undefined : NAMESPACE_SECTION_MINIMUM_ROLE.get(segment)
  return minimum !== undefined && hasAtLeastRole(role, minimum) && hasAtLeastRole(role, routeMinimum)
}

/** First page of the namespace settings: the edit form for an Admin, otherwise a page every role may open. */
export function landingFor(role: NamespaceRole): string {
  return hasAtLeastRole(role, ADMIN) ? 'edit' : 'agent-configs'
}
