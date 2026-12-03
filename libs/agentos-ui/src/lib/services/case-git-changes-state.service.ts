import { computed, inject, Injectable, signal } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import { CaseWorkspaceViewStatusEnum } from '@whoz-oss/agentos-api-client'
import {
  catchError,
  debounceTime,
  distinctUntilChanged,
  filter,
  map,
  merge,
  Observable,
  of,
  pairwise,
  skip,
  startWith,
  switchMap,
} from 'rxjs'
import { CaseWorkspaceService } from './case-workspace.service'
import { ExchangeEnvironment, ExchangeEnvironmentService } from './exchange-environment.service'
import { ExchangeStateService } from './exchange-state.service'

/**
 * A turn can bump the manifest version several times (every tool call that touches the files): one Git inspection
 * after the burst is enough, and it walks the repository on the server.
 */
export const GIT_CHANGES_REFRESH_DEBOUNCE_MS = 500

/**
 * Number of changed paths of a Git workspace, or null when the data is not reliable.
 *
 * One path counts once, whatever its status (added, modified, deleted, untracked, type changed, conflicted), and
 * lines are not counted. Same rule of reliability as the Files drawer: equipped, READY and no error.
 */
export function changedFileCount(view: ExchangeEnvironment | null | undefined): number | null {
  if (!view?.equipped || view.status !== CaseWorkspaceViewStatusEnum.READY || view.error || !view.changes) return null
  return view.changes.files.length
}

interface CaseCount {
  caseId: string | null
  count: number | null
}

/**
 * How many files changed in the Git workspace of the case on display, for the badge of the Files button.
 *
 * Component-scoped, like the other states of the chat: the chat provides it and feeds it through {@link bind}. The
 * Git change list is otherwise only read by the Files drawer while it is open, which is exactly when the badge is
 * hidden. The count is read when the case opens, after the case files changed (debounced) and when the drawer
 * closes, never by a continuous poll: the inspection of the repository is costly on the server.
 *
 * Fail-closed: a case without Git workspace, one not READY, an unreadable answer or an instance without Git
 * workspaces gives null, which shows no badge.
 */
@Injectable()
export class CaseGitChangesStateService {
  private readonly workspaces = inject(CaseWorkspaceService)
  private readonly environments = inject(ExchangeEnvironmentService)
  private readonly exchangeState = inject(ExchangeStateService)

  private readonly caseId = signal<string | null>(null)
  private readonly drawerOpen = signal(false)

  private readonly manifestVersion$ = toObservable(this.exchangeState.caseManifestVersion)
  private readonly drawerOpen$ = toObservable(this.drawerOpen)

  private readonly latest = toSignal(
    toObservable(this.caseId).pipe(
      switchMap((caseId): Observable<CaseCount> => {
        if (!caseId) return of({ caseId: null, count: null })
        return this.countOf(caseId).pipe(
          map((count) => ({ caseId, count })),
          // The value of the previous case is gone at once, before anything is known about this one.
          startWith({ caseId, count: null })
        )
      })
    ),
    { initialValue: { caseId: null, count: null } as CaseCount }
  )

  /** Changed files of the case on display; null when unknown or not applicable, which hides the badge. */
  readonly count = computed<number | null>(() => {
    const latest = this.latest()
    return latest.caseId === this.caseId() ? latest.count : null
  })

  /** Points the state at a case and tells whether the Files drawer is open; called by the chat when either changes. */
  bind(caseId: string | null, drawerOpen: boolean): void {
    this.caseId.set(caseId)
    this.drawerOpen.set(drawerOpen)
  }

  private countOf(caseId: string): Observable<number | null> {
    if (this.workspaces.unavailable) return of(null)
    return this.workspaces.watch(caseId).pipe(
      map(({ view }) => !!view?.equipped && view.status === CaseWorkspaceViewStatusEnum.READY),
      distinctUntilChanged(),
      switchMap((ready) => (ready ? this.readCount(caseId) : of(null)))
    )
  }

  private readCount(caseId: string): Observable<number | null> {
    const closed$ = this.drawerOpen$.pipe(
      pairwise(),
      filter(([wasOpen, isOpen]) => wasOpen && !isOpen)
    )
    // Read at once when the case opens; later triggers are debounced.
    const later$ = merge(this.manifestVersion$.pipe(skip(1)), closed$).pipe(
      debounceTime(GIT_CHANGES_REFRESH_DEBOUNCE_MS)
    )
    return merge(of(undefined), later$).pipe(
      switchMap(() =>
        this.environments.get({ id: caseId }).pipe(
          // The workspace stream is the authority on equipped and status, as in the drawer.
          map((environment) =>
            changedFileCount({ ...environment, equipped: true, status: CaseWorkspaceViewStatusEnum.READY })
          ),
          // Hidden until the next trigger tries again.
          catchError(() => of(null))
        )
      )
    )
  }
}
