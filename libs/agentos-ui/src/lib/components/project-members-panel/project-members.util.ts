import type { MemberItem } from '@whoz-oss/agentos-api-client'

/** One row of the roster of a project, as the page edits it. */
export interface ProjectRosterEntry {
  userId: string
  label: string
  email?: string
  /** The id the guest invitation takes, to leave out who is already on the project. */
  externalId?: string
  role: 'ADMIN' | 'MEMBER'
  /** A user with no role on the namespace: a guest, always MEMBER of the project. */
  guest: boolean
}

/** The roster of a project from the members the server lists. */
export function toRoster(
  members: ReadonlyArray<Pick<MemberItem, 'id' | 'role' | 'email' | 'firstname' | 'lastname' | 'externalId' | 'guest'>>
): ProjectRosterEntry[] {
  return members.map((member) => {
    const name = [member.firstname, member.lastname].filter(Boolean).join(' ').trim()
    return {
      userId: member.id,
      label: name || member.email || member.externalId || '',
      email: member.email,
      externalId: member.externalId,
      role: member.role === 'ADMIN' ? 'ADMIN' : 'MEMBER',
      guest: member.guest === true,
    }
  })
}

/**
 * The delta to send to `PATCH /api/projects/{id}/members` to go from [original] to [edited]: a user added or whose
 * role changed carries the role, a user removed carries none (revoked). A guest stays MEMBER, never ADMIN.
 */
export function rosterDelta(
  original: ReadonlyArray<Pick<ProjectRosterEntry, 'userId' | 'role'>>,
  edited: ReadonlyArray<Pick<ProjectRosterEntry, 'userId' | 'role'>>
): Array<{ userId: string; role?: 'ADMIN' | 'MEMBER' }> {
  const before = new Map(original.map((entry) => [entry.userId, entry.role]))
  const after = new Set(edited.map((entry) => entry.userId))
  const upserts = edited
    .filter((entry) => before.get(entry.userId) !== entry.role)
    .map((entry) => ({ userId: entry.userId, role: entry.role }))
  const removals = original.filter((entry) => !after.has(entry.userId)).map((entry) => ({ userId: entry.userId }))
  return [...upserts, ...removals]
}

/** Anti-lockout: a project keeps at least one admin of its own (namespace admins stay admins anyway, but not by edge). */
export function hasProjectAdmin(roster: ReadonlyArray<Pick<ProjectRosterEntry, 'role'>>): boolean {
  return roster.some((entry) => entry.role === 'ADMIN')
}

/** What the server answers on a roster change, as a sentence for the page. */
export function rosterErrorMessage(status: number | undefined, serverMessage?: string): string {
  if (status === 403) return 'You cannot change the members of this project.'
  if (status === 404) return 'This project does not exist, or you cannot see it.'
  if (status === 422) return serverMessage ?? 'This change is not allowed for a project.'
  if (status === 400) return serverMessage ?? 'This request is not valid.'
  return 'The members could not be saved. Please try again.'
}
