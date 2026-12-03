import { inject, Injectable } from '@angular/core'
import {
  CaseGuestCandidate,
  CaseMembershipControllerService,
  MemberItem,
  NamespaceMembershipControllerService,
  UserMembershipRole,
  UserMembershipRoleRoleEnum,
} from '@whoz-oss/agentos-api-client'
import { Observable } from 'rxjs'

/** One entry in a batch update: upsert (with role) or revoke (without role). */
export interface CaseMemberUpdateEntry {
  userId: string
  /** Omit to revoke all roles for this user. */
  role?: UserMembershipRoleRoleEnum
}

/**
 * CaseMemberStateService — API-layer facade for case ADMIN/MEMBER management.
 *
 * Follows the two-layer pattern (see NamespaceMemberStateService): components go through this
 * facade rather than injecting CaseMembershipControllerService or NamespaceMembershipControllerService
 * directly.
 *
 * The backend endpoint accepts a flat `Array<UserMembershipRole>` where each entry carries
 * a userId and an optional role. A missing role means "revoke all relations for this user".
 *
 * `listNamespaceMembers()` is the invitation candidate pool for every caller, super-admins included:
 * the members of the case's namespace (Namespace READ), the only users the backend lets a case admin
 * invite through `updateMembers()`.
 *
 * `inviteGuest()` is the separate, explicit path for somebody outside the namespace: a MEMBER-only guest, who can read
 * the case and chat with its people but not address an agent. The backend refuses it without the acknowledgement of
 * the risk, which this facade always sends: the confirmation is the caller's (the Share dialog asks for it first).
 */
@Injectable({ providedIn: 'root' })
export class CaseMemberStateService {
  private readonly membership = inject(CaseMembershipControllerService)
  private readonly namespaceMembership = inject(NamespaceMembershipControllerService)

  /** Current members (and their role) of a case. */
  listMembers(caseId: string): Observable<MemberItem[]> {
    return this.membership.getMembersCaseMembership(caseId)
  }

  /**
   * Members (ADMIN or MEMBER) of a namespace — the invitation candidates.
   * Fails (404) when the caller cannot read the namespace.
   */
  listNamespaceMembers(namespaceId: string): Observable<MemberItem[]> {
    return this.namespaceMembership.getMembersNamespaceMembership(namespaceId)
  }

  /**
   * Batch upsert / revoke in a single round-trip. Returns the refreshed member list.
   *
   * Pass entries with a role to add or change, and entries without a role to revoke.
   */
  updateMembers(caseId: string, entries: CaseMemberUpdateEntry[]): Observable<MemberItem[]> {
    const payload: UserMembershipRole[] = entries.map((e) => ({
      userId: e.userId,
      ...(e.role !== undefined ? { role: e.role } : {}),
    }))
    return this.membership.updateMembersCaseMembership(caseId, payload)
  }

  /**
   * Invites a user who may hold no role on the namespace, as a guest (MEMBER only), identified by their external id
   * (usually their email). They must already exist. Returns the refreshed member list. Only to be called once the
   * user has confirmed the warning about what a guest can see.
   */
  inviteGuest(caseId: string, externalId: string): Observable<MemberItem[]> {
    return this.membership.inviteGuestCaseMembership(caseId, { externalId, acknowledgedNamespaceRisk: true })
  }

  /**
   * Searches the users of the whole platform who could be invited to the case as guests (Case WRITE only): the server
   * leaves out the caller, the people already on the case, the members of its namespace and the super-admins, needs at
   * least 2 characters and returns at most 20 users, with their id, external id, email and names only.
   */
  searchGuestCandidates(caseId: string, query: string): Observable<CaseGuestCandidate[]> {
    return this.membership.searchGuestCandidatesCaseMembership(caseId, query)
  }
}
