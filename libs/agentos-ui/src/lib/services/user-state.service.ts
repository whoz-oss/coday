import { computed, inject, Injectable, signal } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import { User, UserControllerService } from '@whoz-oss/agentos-api-client'
import { distinctUntilChanged, finalize, from, Observable, of, ReplaySubject, share, switchMap, tap } from 'rxjs'
import { gravatarUrl } from './gravatar.utils'

/** Largest avatar rendered in the app, in CSS pixels. */
const AVATAR_SIZE = 40

/**
 * UserStateService — reactive state for the current authenticated user.
 *
 * Follows the two-layer pattern: this service owns state and coordinates
 * calls to UserControllerService (API layer). Components and other services
 * inject this service, never the API service directly.
 *
 * Usage:
 *   - Call loadMe() once on app init or on /me route activation.
 *   - Read currentUser() anywhere to display user info (e.g. header initials).
 *   - Call updateMe() to persist edits and update the signal.
 */
@Injectable({ providedIn: 'root' })
export class UserStateService {
  private readonly userController = inject(UserControllerService)

  readonly currentUser = signal<User | null>(null)

  /**
   * Gravatar URL of the current user, null until known or when it cannot be computed.
   * The image may still fail to load (no Gravatar for this email): `ds-avatar` then shows the initials.
   */
  readonly avatarUrl = toSignal(
    toObservable(computed(() => this.currentUser()?.email ?? null)).pipe(
      distinctUntilChanged(),
      switchMap((email) => (email ? from(gravatarUrl(email, AVATAR_SIZE)) : of(null)))
    ),
    { initialValue: null }
  )

  /** The `GET /me` currently in flight, shared by every caller until it settles. */
  private inFlightLoadMe$: Observable<User> | null = null

  /**
   * Loads the current user into [currentUser].
   *
   * Several components ask for it on startup (the app initializer, the header, the shells, the lists
   * gating an action on it). Callers that arrive while a request is in flight share it, so the backend
   * answers one `GET /me`, not one per caller. Once it settles the next call issues a fresh request,
   * which is how a refresh (the global stream checking who is signed in) keeps working. The shared
   * request resets on completion and on error, so re-subscribing to an observable returned earlier never
   * replays a stale user.
   */
  loadMe(): Observable<User> {
    if (!this.inFlightLoadMe$) {
      const request$: Observable<User> = this.userController.getMeUser().pipe(
        tap((user) => this.currentUser.set(user)),
        finalize(() => {
          // Only forget our own request: a newer one may have been started since.
          if (this.inFlightLoadMe$ === request$) this.inFlightLoadMe$ = null
        }),
        // Not refCount-bound: a caller that goes away (component destroyed) must not cancel the request the
        // others, or the signal, are waiting for.
        share({
          connector: () => new ReplaySubject<User>(1),
          resetOnError: true,
          resetOnComplete: true,
          resetOnRefCountZero: false,
        })
      )
      this.inFlightLoadMe$ = request$
    }
    return this.inFlightLoadMe$
  }

  updateMe(
    patch: Pick<
      User,
      'firstname' | 'lastname' | 'bio' | 'preferredLanguage' | 'promptCacheTtl' | 'customTranscriptionWords'
    >
  ): Observable<User> {
    const existing = this.currentUser()
    if (!existing) throw new Error('Cannot update: current user not loaded')

    if (!existing.id) throw new Error('Cannot update: current user has no id')
    const updated: User = { ...existing, ...patch }
    return this.userController.updateUser(existing.id, updated).pipe(tap((user) => this.currentUser.set(user)))
  }
}
