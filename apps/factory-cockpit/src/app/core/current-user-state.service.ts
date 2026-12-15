import { Injectable, computed, inject, signal } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import { distinctUntilChanged, from, of, switchMap } from 'rxjs'
import { AgentOsApiService, CurrentUser } from './agentos-api.service'
import { gravatarUrl } from './gravatar'

/** Rendered size of the largest avatar of the cockpit, in CSS pixels. */
const AVATAR_SIZE = 34

export type CurrentUserStatus = 'idle' | 'loading' | 'ready' | 'error'

/**
 * State of the signed-in user (identity shown in the topbar user menu).
 *
 * The user is requested once (`load()` is a no-op after the first call): no retry, no polling. When the request fails
 * the cockpit stays usable, `hasIdentity()` is false and the UI shows a neutral fallback, never a placeholder name.
 */
@Injectable({ providedIn: 'root' })
export class CurrentUserState {
  private readonly api = inject(AgentOsApiService)

  readonly currentUser = signal<CurrentUser | null>(null)
  readonly status = signal<CurrentUserStatus>('idle')

  /** First name, trimmed, or ''. */
  readonly firstName = computed(() => this.currentUser()?.firstname?.trim() ?? '')
  private readonly lastName = computed(() => this.currentUser()?.lastname?.trim() ?? '')

  /** Email, trimmed, or ''. */
  readonly email = computed(() => this.currentUser()?.email?.trim() ?? '')

  /** `firstname lastname`, or '' when both are empty. */
  readonly fullName = computed(() => [this.firstName(), this.lastName()].filter(Boolean).join(' '))

  /** First letters of first and last names, else the first letter of the email, else ''. */
  readonly initials = computed(() => {
    const first = this.firstName()[0] ?? ''
    const last = this.lastName()[0] ?? ''
    return (first + last).toUpperCase() || this.email()[0]?.toUpperCase() || ''
  })

  /** True when there is something to show about the user (a name or an email). */
  readonly hasIdentity = computed(() => this.currentUser() !== null && (this.fullName() !== '' || this.email() !== ''))

  /**
   * Gravatar URL of the user, null until known or when it cannot be computed. The image may still fail to load
   * (no Gravatar for this email): `ds-avatar` then shows the initials.
   */
  readonly avatarUrl = toSignal(
    toObservable(computed(() => this.currentUser()?.email ?? null)).pipe(
      distinctUntilChanged(),
      switchMap((email) => (email ? from(gravatarUrl(email, AVATAR_SIZE)) : of(null)))
    ),
    { initialValue: null }
  )

  /** Requests `GET /me` once; later calls do nothing. */
  load(): void {
    if (this.status() !== 'idle') return
    this.status.set('loading')
    this.api.getMe().subscribe({
      next: (user) => {
        this.currentUser.set(user)
        this.status.set('ready')
      },
      error: () => {
        this.currentUser.set(null)
        this.status.set('error')
      },
    })
  }
}
