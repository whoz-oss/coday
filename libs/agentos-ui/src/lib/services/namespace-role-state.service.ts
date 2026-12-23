import { inject, Injectable } from '@angular/core'
import { toObservable } from '@angular/core/rxjs-interop'
import { MemberItemRoleEnum, NamespaceMembershipControllerService, User } from '@whoz-oss/agentos-api-client'
import { catchError, filter, firstValueFrom, map, Observable, of, shareReplay, switchMap, take, timeout } from 'rxjs'
import { hasAtLeastRole } from '../components/namespace-settings-layout/namespace-settings-access'
import { UserStateService } from './user-state.service'

/** How long the pages wait for the role of the user before showing their controls for "no role" (never forever). */
export const ROLE_LOOKUP_TIMEOUT_MS = 3000

/** What the current user holds on a namespace; `null` when unknown or refused (fail closed). */
export type NamespaceRole = MemberItemRoleEnum | null

/**
 * The first role of a lookup, for navigation: never rejects and never waits more than ROLE_LOOKUP_TIMEOUT_MS,
 * an error or a timeout being `null` (treated as a Member by the access table).
 */
export function awaitNamespaceRole(role$: Observable<NamespaceRole>): Promise<NamespaceRole> {
  return firstValueFrom(
    role$.pipe(
      take(1),
      timeout(ROLE_LOOKUP_TIMEOUT_MS),
      catchError(() => of(null))
    ),
    { defaultValue: null }
  )
}

/**
 * NamespaceRoleStateService — the role of the current user on a namespace, and the two questions the UI asks of it
 * (they mirror the server: MAINTAIN = admin or maintainer, WRITE = admin).
 *
 * Decision rule:
 *   - no user loaded yet                → no emission at all (a verdict now would be a guess that flashes wrong
 *                                         controls); the first lookup asks for the user (`loadMe`, shared)
 *   - User.isAdmin === true             → ADMIN of every namespace (super-admin short-circuit, no HTTP)
 *   - else fetch getMembersNamespaceMembership(namespaceId) and read the role of the current user
 *   - 403/error, or not in the roster   → null (default-safe)
 *
 * The role is cached per namespaceId via shareReplay (refCount false), so every consumer shares one lookup and,
 * once warm, replays it synchronously (only the first loaded user is read: a later profile edit or `loadMe` refresh
 * neither re-fetches the roster nor changes a role already served): the route guard of the namespace settings warms it, so the layout reads the
 * role at its first render. An error is not kept for the session: the entry is evicted so the next request asks
 * again (a transient 5xx, or an AgentOS still booting, must not pin an Admin to the Member menu), and `invalidate`
 * does the same once the roster is saved.
 *
 * The role comes from the members lookup, not from `NamespaceListItem.role`: the settings pages live outside the
 * case shell, where the namespace list is loaded. Both read the same direct relation.
 */
@Injectable({ providedIn: 'root' })
export class NamespaceRoleStateService {
  private readonly userState = inject(UserStateService)
  private readonly membership = inject(NamespaceMembershipControllerService)

  /** Reactive stream of the current user (null until loadMe completes). */
  private readonly currentUser$ = toObservable(this.userState.currentUser)

  /** Per-namespace cached observable so a refetch only happens when no subscriber is left. */
  private readonly cache = new Map<string, Observable<NamespaceRole>>()

  /** Super-admin or namespace ADMIN: the server's WRITE level. */
  isAdminOfNamespace$(namespaceId: string): Observable<boolean> {
    return this.role$(namespaceId).pipe(map((role) => hasAtLeastRole(role, MemberItemRoleEnum.ADMIN)))
  }

  /** Super-admin, namespace ADMIN or MAINTAINER: the server's MAINTAIN level. */
  canMaintainNamespace$(namespaceId: string): Observable<boolean> {
    return this.role$(namespaceId).pipe(map((role) => hasAtLeastRole(role, MemberItemRoleEnum.MAINTAINER)))
  }

  /** Forgets the cached role of a namespace (its roster changed): the next request asks the server again. */
  invalidate(namespaceId: string): void {
    this.cache.delete(namespaceId)
  }

  /** The role of the current user on the namespace; no emission until the user is known. */
  role$(namespaceId: string): Observable<NamespaceRole> {
    if (!namespaceId) return of(null)
    const cached = this.cache.get(namespaceId)
    if (cached) return cached

    // Nothing else on the settings routes loads the user, and the startup `/me` may have failed: ask again (shared
    // with every other caller). A failure stays silent here, the lookup then times out to "no role".
    if (!this.userState.currentUser()) this.userState.loadMe().subscribe({ error: () => undefined })

    const obs$ = this.currentUser$.pipe(
      filter((user): user is User => !!user),
      take(1),
      switchMap((user) => {
        if (user.isAdmin) return of(MemberItemRoleEnum.ADMIN)
        return this.membership.getMembersNamespaceMembership(namespaceId).pipe(
          map((members) => members.find((m) => m.id === user.id)?.role ?? null),
          catchError(() => {
            if (this.cache.get(namespaceId) === obs$) this.cache.delete(namespaceId)
            return of(null)
          })
        )
      }),
      shareReplay({ bufferSize: 1, refCount: false })
    )
    this.cache.set(namespaceId, obs$)
    return obs$
  }
}
