import { inject, Injectable, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { User, UserControllerService, UsersListFilters } from '@whoz-oss/agentos-api-client'
import { catchError, map, Observable, of, Subject, switchMap, tap } from 'rxjs'

/**
 * UserAdminStateService — reactive state for the admin user management view.
 *
 * Follows the two-layer pattern: owns state and coordinates calls to
 * UserControllerService (API layer). Intentionally separate from UserStateService
 * which is scoped to the authenticated current user.
 *
 * The list is cursor-paged and filtered server-side:
 *   - reset() sets the filters and loads page 1, which replaces the rows (the previous ones stay
 *     displayed until it arrives); loadMore() appends the next page (or retries a failed one).
 *   - Every response is checked against a request sequence number: a response of a superseded
 *     request (a reset happened meanwhile) is dropped.
 * The total comes from a separate count call, started with every page 1 load and after a delete.
 * It never blocks the list, and a failure leaves the total unknown (null). Only the count of the
 * latest filter can land: a newer request cancels the previous one.
 * The single-user edit flow (getUser / updateUser) never touches the list state.
 */
@Injectable({ providedIn: 'root' })
export class UserAdminStateService {
  private readonly userController = inject(UserControllerService)

  readonly users = signal<User[]>([])
  /** Server count for the current filter; null while unknown, loading or failed. */
  readonly totalCount = signal<number | null>(null)
  readonly nextCursor = signal<string | null>(null)
  /** Page 1 is loading (skeleton). */
  readonly isLoading = signal(false)
  readonly isLoadingMore = signal(false)
  readonly loadError = signal(false)
  /** A namespace or text filter is applied to the list. */
  readonly isFiltered = signal(false)

  private namespaceId: string | null = null
  private fullText = ''
  private requestSeq = 0
  private readonly countRequests = new Subject<UsersListFilters>()

  constructor() {
    this.countRequests
      .pipe(
        switchMap((filters) =>
          this.userController.countUser(filters).pipe(
            map((count): number | null => count.totalCount),
            catchError((err) => {
              console.error('[UserAdminState] Failed to count users', err)
              return of(null)
            })
          )
        ),
        takeUntilDestroyed()
      )
      .subscribe((total) => this.totalCount.set(total))
  }

  /** Loads page 1 for the given filters (blank text = no filter); no further page can be requested meanwhile. */
  reset(namespaceId: string | null, fullText: string): void {
    this.namespaceId = namespaceId
    this.fullText = fullText.trim()
    this.isFiltered.set(namespaceId !== null || this.fullText !== '')
    this.nextCursor.set(null)
    this.fetch(null)
  }

  /** Loads the next page; with no cursor and a pending error, retries page 1. No-op while loading. */
  loadMore(): void {
    if (this.isLoading() || this.isLoadingMore()) return
    const next = this.nextCursor()
    if (next === null && !this.loadError()) return
    this.fetch(next)
  }

  getUser(id: string): Observable<User> {
    return this.userController.getByIdUser(id)
  }

  createUser(user: Omit<User, 'id'>): Observable<User> {
    return this.userController.createUser(user as User)
  }

  updateUser(id: string, user: User): Observable<User> {
    return this.userController.updateUser(id, user)
  }

  deleteUser(id: string): Observable<unknown> {
    return this.userController.deleteUser(id).pipe(
      tap(() => {
        this.users.update((prev) => prev.filter((u) => u.id !== id))
        this.countRequests.next(this.filters())
      })
    )
  }

  private fetch(next: string | null): void {
    const seq = ++this.requestSeq
    this.isLoading.set(next === null)
    this.isLoadingMore.set(next !== null)
    this.loadError.set(false)
    const filters = this.filters()
    if (next === null) {
      this.totalCount.set(null)
      this.countRequests.next(filters)
    }
    this.userController.listUser({ filters, next: next ?? undefined }).subscribe({
      next: (page) => {
        if (seq !== this.requestSeq) return
        this.users.update((prev) => (next === null ? page.data : [...prev, ...page.data]))
        this.nextCursor.set(page.metadata.next ?? null)
        this.endLoading()
      },
      error: (err) => {
        if (seq !== this.requestSeq) return
        console.error('[UserAdminState] Failed to load users', err)
        if (next === null) {
          this.users.set([])
        }
        this.loadError.set(true)
        this.endLoading()
      },
    })
  }

  private filters(): UsersListFilters {
    return { namespaceId: this.namespaceId ?? undefined, fullText: this.fullText || undefined }
  }

  private endLoading(): void {
    this.isLoading.set(false)
    this.isLoadingMore.set(false)
  }
}
