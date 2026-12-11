import { UserGroupMember, UserGroupMemberRoleEnum } from '@whoz-oss/agentos-api-client'

/** Mirrors the server cap per request on each member, admin and agent id set, which the UI cannot import. */
const MAX_IDS_PER_REQUEST = 200

/** A user currently selected as a member, with a display label and their role in the group. */
export interface SelectedMember {
  externalId: string
  label: string
  email?: string
  role: UserGroupMemberRoleEnum
  /** True once the user explicitly changed the role; a later server page then never overrides it. */
  roleEdited?: boolean
}

/** Server-side role per external id, filled by every loaded page (the reference all diffs are computed from). */
export type MemberBaseline = ReadonlyMap<string, UserGroupMemberRoleEnum>

/**
 * Diffs the server-loaded member ids against the selected ones, producing the add/remove lists an
 * update request expects.
 */
export function computeMemberDiff(original: string[], selected: string[]): { toAdd: string[]; toRemove: string[] } {
  const originalSet = new Set(original)
  const selectedSet = new Set(selected)
  return {
    toAdd: selected.filter((id) => !originalSet.has(id)),
    toRemove: original.filter((id) => !selectedSet.has(id)),
  }
}

/**
 * Merges a server page into the displayed rows and the baseline. Rows already displayed (a locally
 * added member that arrives later) are not duplicated and take the server role unless edited
 * locally. A member loaded by an earlier page and removed locally does not come back (keyset pages
 * never repeat rows); one added locally from a not-yet-loaded page, then removed, reappears when
 * that page loads. Server membership is unaffected either way.
 */
export function mergeMemberPage(
  rows: SelectedMember[],
  baseline: MemberBaseline,
  page: UserGroupMember[]
): { rows: SelectedMember[]; baseline: MemberBaseline } {
  const serverRoles = new Map(page.map((member) => [member.externalId, member.role]))
  const displayed = new Set(rows.map((row) => row.externalId))
  const updated = rows.map((row) => {
    const serverRole = serverRoles.get(row.externalId)
    return serverRole && !row.roleEdited ? { ...row, role: serverRole } : row
  })
  const appended = page
    .filter((member) => !displayed.has(member.externalId))
    .map((member) => ({
      externalId: member.externalId,
      label: memberLabel(member),
      email: member.email,
      role: member.role,
    }))
  return { rows: [...updated, ...appended], baseline: new Map([...baseline, ...serverRoles]) }
}

/**
 * Admin changes versus the server roles loaded so far. Promote rows now ADMIN that are not loaded
 * as ADMIN (unknown included). Demote rows now MEMBER that are loaded as ADMIN, and only those: a
 * row the form has not seen as ADMIN is never demoted.
 */
export function computeAdminDelta(
  baseline: MemberBaseline,
  selected: SelectedMember[]
): { toAdd: string[]; toRemove: string[] } {
  const isServerAdmin = (row: SelectedMember) => baseline.get(row.externalId) === UserGroupMemberRoleEnum.ADMIN
  const ids = (rows: SelectedMember[]) => rows.map((row) => row.externalId)
  return {
    toAdd: ids(selected.filter((row) => row.role === UserGroupMemberRoleEnum.ADMIN && !isServerAdmin(row))),
    toRemove: ids(selected.filter((row) => row.role === UserGroupMemberRoleEnum.MEMBER && isServerAdmin(row))),
  }
}

/** An id set a request carries. `remedy` advises on the excess; absent when it can only be deselected. */
export interface IdSet {
  label: string
  ids: readonly string[]
  remedy?: (excess: number) => string
}

/** Message naming each set over the per-request cap, by how many, and what to do about it; null when all fit. */
export function describeLimitOverflows(sets: readonly IdSet[]): string | null {
  const messages = sets
    .filter((set) => set.ids.length > MAX_IDS_PER_REQUEST)
    .map(({ label, ids, remedy = (excess) => `Deselect ${excess}.` }) => {
      const excess = ids.length - MAX_IDS_PER_REQUEST
      const summary = `Too many ${label}: ${ids.length}, ${excess} over the limit of ${MAX_IDS_PER_REQUEST}.`
      return `${summary} ${remedy(excess)}`
    })
  return messages.length ? messages.join(' ') : null
}

/** Best display label for a user: "First Last" when available, else the external id. */
export function memberLabel(user: { firstname?: string; lastname?: string; externalId: string }): string {
  const name = [user.firstname, user.lastname].filter(Boolean).join(' ').trim()
  return name || user.externalId
}

/**
 * Orders the agents of one block of the form: the ones already deployed to the group first, then the
 * others, each part A to Z (case and accents ignored, numbers in numeric order).
 *
 * Computed once per load by the caller, so a row never jumps under the pointer while the user ticks boxes.
 */
export function orderAgentsForGroup<T extends { id?: string; name: string }>(
  agents: readonly T[],
  addedIds: ReadonlySet<string>
): T[] {
  const byName = (a: T, b: T) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })
  const added = agents.filter((agent) => addedIds.has(agent.id ?? '')).sort(byName)
  const others = agents.filter((agent) => !addedIds.has(agent.id ?? '')).sort(byName)
  return [...added, ...others]
}
