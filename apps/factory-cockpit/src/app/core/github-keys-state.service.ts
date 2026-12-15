import { Injectable, inject, signal } from '@angular/core'
import { Observable, catchError, finalize, forkJoin, map, of, switchMap, tap, throwError } from 'rxjs'
import {
  FactoryApiError,
  FactoryApiService,
  GitHubKey,
  GitHubKeyAssignmentResult,
  GitHubKeyDeletion,
  GitHubKeysOverview,
  NamespaceOption,
  extractNamespaceOptions,
} from './factory-api.service'

/**
 * Page-scoped coordination for the named GitHub keys of the organization and their assignment to namespaces.
 *
 * Every successful command reloads the overview before it emits, so the keys and the assignments shown are always the
 * server's. The overview never carries a token, only a masked hint. Reading (the overview and the AgentOS namespace
 * catalog) never writes anything: a namespace that has no workstream yet is only initialized by an explicit assignment.
 */
@Injectable()
export class GitHubKeysStateService {
  private readonly api = inject(FactoryApiService)

  readonly overview = signal<GitHubKeysOverview | null>(null)
  /** AgentOS namespaces the user can access; `null` until loaded, and kept as is (never `[]`) when discovery fails. */
  readonly namespaces = signal<NamespaceOption[] | null>(null)
  readonly loading = signal(false)
  readonly saving = signal(false)
  readonly error = signal<FactoryApiError | null>(null)
  /** Why the namespace catalog could not be read; the keys and existing workstreams stay usable meanwhile. */
  readonly namespacesError = signal<FactoryApiError | null>(null)

  /** Loads the overview and the namespace catalog in parallel; a failure of one does not hide the other. */
  load(): void {
    this.loading.set(true)
    this.error.set(null)
    this.namespacesError.set(null)
    forkJoin([
      this.fetch().pipe(
        catchError((error: FactoryApiError) => {
          this.error.set(error)
          return of(null)
        })
      ),
      this.fetchNamespaces().pipe(
        catchError((error: FactoryApiError) => {
          this.namespacesError.set(error)
          return of(null)
        })
      ),
    ])
      .pipe(finalize(() => this.loading.set(false)))
      .subscribe()
  }

  /** Verifies the token live and stores it; a token GitHub rejects (422) is not stored. */
  create(name: string, token: string): Observable<GitHubKey> {
    return this.run(this.api.createGitHubKey(name, token))
  }

  /** Renames the key and/or replaces its token. */
  update(keyId: string, changes: { name?: string; token?: string }): Observable<GitHubKey> {
    return this.run(this.api.updateGitHubKey(keyId, changes))
  }

  /**
   * Sets exactly the targets of the key: existing workstreams and namespaces (initialized on the server when they have no
   * workstream yet, without any run). Fails with `GITHUB_KEY_TRANSFER_REQUIRED` (409, nothing written) when a workstream
   * holds another key and `transfer` is false.
   */
  assign(
    keyId: string,
    workstreamIds: string[],
    namespaceIds: string[],
    transfer: boolean
  ): Observable<GitHubKeyAssignmentResult> {
    return this.run(this.api.assignGitHubKeyWorkstreams(keyId, workstreamIds, transfer, namespaceIds))
  }

  /** Deletes the key; its workstreams are left without a key. */
  remove(keyId: string): Observable<GitHubKeyDeletion> {
    return this.run(this.api.deleteGitHubKey(keyId))
  }

  /** Re-verifies the stored token against GitHub. */
  test(keyId: string): Observable<GitHubKey> {
    return this.run(this.api.testGitHubKey(keyId))
  }

  private fetch(): Observable<GitHubKeysOverview> {
    return this.api.getGitHubKeys().pipe(tap((overview) => this.overview.set(overview)))
  }

  private fetchNamespaces(): Observable<NamespaceOption[]> {
    return this.api.getNamespaces().pipe(
      map((items) => extractNamespaceOptions(items)),
      tap((options) => this.namespaces.set(options))
    )
  }

  /**
   * Runs a command, then refreshes the overview. The returned observable emits the command result, or errors with the
   * {@link FactoryApiError} after setting {@link error}. A failed refresh does not hide a command that succeeded.
   */
  private run<T>(call: Observable<T>): Observable<T> {
    this.saving.set(true)
    this.error.set(null)
    return call.pipe(
      switchMap((result) =>
        this.fetch().pipe(
          map(() => result),
          catchError((error: FactoryApiError) => {
            this.error.set(error)
            return of(result)
          })
        )
      ),
      catchError((error: FactoryApiError) => {
        this.error.set(error)
        return throwError(() => error)
      }),
      finalize(() => this.saving.set(false))
    )
  }
}
