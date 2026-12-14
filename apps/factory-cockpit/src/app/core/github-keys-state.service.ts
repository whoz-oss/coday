import { Injectable, inject, signal } from '@angular/core'
import { Observable, catchError, finalize, map, of, switchMap, tap, throwError } from 'rxjs'
import {
  FactoryApiError,
  FactoryApiService,
  GitHubKey,
  GitHubKeyAssignmentResult,
  GitHubKeyDeletion,
  GitHubKeysOverview,
} from './factory-api.service'

/**
 * Page-scoped coordination for the named GitHub keys of the organization and their assignment to workstreams.
 *
 * Every successful command reloads the overview before it emits, so the keys and the workstream assignments shown are
 * always the server's. The overview never carries a token, only a masked hint.
 */
@Injectable()
export class GitHubKeysStateService {
  private readonly api = inject(FactoryApiService)

  readonly overview = signal<GitHubKeysOverview | null>(null)
  readonly loading = signal(false)
  readonly saving = signal(false)
  readonly error = signal<FactoryApiError | null>(null)

  load(): void {
    this.loading.set(true)
    this.error.set(null)
    this.fetch()
      .pipe(finalize(() => this.loading.set(false)))
      .subscribe({ error: (error: FactoryApiError) => this.error.set(error) })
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
   * Sets exactly the workstreams of the key. Fails with `GITHUB_KEY_TRANSFER_REQUIRED` (409, nothing written) when a
   * workstream holds another key and `transfer` is false.
   */
  assign(keyId: string, workstreamIds: string[], transfer: boolean): Observable<GitHubKeyAssignmentResult> {
    return this.run(this.api.assignGitHubKeyWorkstreams(keyId, workstreamIds, transfer))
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
