import { inject, Injectable, Injector, signal } from '@angular/core'
import {
  Case,
  CaseControllerService,
  CaseStatusEnum,
  MessageEvent,
  ProjectApiService,
  ReasoningEffort,
  type CaseWithProject,
} from '@whoz-oss/agentos-api-client'
import { CaseContinuationApiService } from './case-continuation-api.service'
import {
  catchError,
  concatMap,
  defer,
  EMPTY,
  endWith,
  finalize,
  ignoreElements,
  map,
  Observable,
  of,
  shareReplay,
  Subject,
  takeUntil,
  tap,
  throwError,
} from 'rxjs'

/**
 * Which cases the drawer lists: `mine` (direct ADMIN/MEMBER relation, the default) or `all` (every case of the
 * namespace, offered to namespace administrators only when the namespace enables it).
 */
export type CaseListMode = 'mine' | 'all'

/**
 * CaseStateService — reactive state for the case list within a namespace.
 *
 * Shared between CaseShellComponent (which renders the drawer list) and
 * CaseChatComponent (which receives CaseUpdatedEvent via SSE and patches titles).
 *
 * Responsibilities:
 * - Load and hold the case list for the current namespace
 * - Apply in-place title patches from CaseUpdatedEvent without a full reload
 * - Run the per-case mutations the drawer offers (star, rename, delete)
 */
@Injectable({ providedIn: 'root' })
export class CaseStateService {
  private readonly caseController = inject(CaseControllerService)
  private readonly continuationApi = inject(CaseContinuationApiService)
  private readonly injector = inject(Injector)

  /** Resolved on first use: only a project list needs it, and most callers never load one. */
  private projectApi(): ProjectApiService {
    return this.injector.get(ProjectApiService)
  }

  /** Reactive case list. Empty until loadCases() completes. */
  readonly cases = signal<Case[]>([])

  private readonly _listNamespaceId = signal<string | null>(null)

  private readonly _listProjectId = signal<string | null>(null)

  /**
   * The project whose cases [cases] holds, null for a namespace-level list or while a project list has not arrived
   * (use together with [listedNamespaceId], which is null then too).
   */
  readonly listedProjectId = this._listProjectId.asReadonly()

  /**
   * The namespace whose list [cases] currently holds, for the list mode in force; null while that list has not
   * arrived (after a namespace switch or a change of mode, and after a failed first load). [cases] is `[]` then, which
   * is not "the namespace has no case": a view that wants to keep showing something meanwhile reads this to tell.
   */
  readonly listedNamespaceId = this._listNamespaceId.asReadonly()

  private readonly _listMode = signal<CaseListMode>('mine')

  /**
   * What the list holds. Back to `mine` on every namespace switch. In `all`, some cases carry no `role`
   * (the caller has no direct relation on them), so they cannot be starred.
   */
  readonly listMode = this._listMode.asReadonly()

  /** Agent answer messages received from the active SSE stream. */
  private readonly agentMessageEventSubject = new Subject<MessageEvent>()
  readonly agentMessageEvent$ = this.agentMessageEventSubject.asObservable()

  /** Completes the current load when switching namespaces. */
  private readonly cancelLoad$ = new Subject<void>()

  /** Whether the active namespace currently has a list request in flight. */
  private loadInFlight = false

  /** Coalesces same-namespace refreshes while retaining one trailing invalidation. */
  private refreshPending = false

  /** Namespace of the currently held cases — used to detect a namespace switch. */
  private currentNamespaceId: string | null = null

  /** Project of the currently held cases, null at namespace level — a project switch clears the list like a namespace one. */
  private currentProjectId: string | null = null

  /** Last queued save per case. Different cases can still save independently. */
  private readonly pendingUpdates = new Map<string, { request: Observable<Case>; state: { confirmed: Case } }>()

  /**
   * Load (or reload) the cases of a namespace.
   *
   * Uses the `/mine` listing (direct ADMIN/MEMBER edge only) by default, so every listed case is
   * starrable and carries a `role`; in `all` mode it uses the unfiltered listing, see [setListMode]. On a same-namespace reload the previous list stays
   * visible until the new data arrives (no flicker); on a namespace switch the list is
   * cleared first, so a failed load can't leave the previous namespace's cases showing.
   *
   * With a [projectId] the list is the cases of that project (every case of it, the mine/all mode does not apply) and
   * the namespace-level cases are not listed; switching project, like switching namespace, clears the list first.
   */
  loadCases(namespaceId: string, projectId: string | null = null): void {
    if (namespaceId === this.currentNamespaceId && projectId === this.currentProjectId) {
      this.refreshCases(namespaceId)
      return
    }

    // The Mine / All choice belongs to the namespace level, which stays on screen ("Recent") while a project is in
    // view: only a namespace switch puts it back on `mine`.
    if (namespaceId !== this.currentNamespaceId) this._listMode.set('mine')
    this.currentNamespaceId = namespaceId
    this.currentProjectId = projectId
    this.cases.set([])
    this._listNamespaceId.set(null)
    this._listProjectId.set(null)
    this.refreshPending = false
    this.cancelLoad$.next()
    this.loadInFlight = false
    this.startLoad(namespaceId)
  }

  /**
   * Switch between my cases and all the cases of the namespace, and reload. Like a namespace switch, the list is
   * cleared and any request in flight is cancelled, so a response of the previous mode can never land in the new
   * one and a failed load cannot leave the other mode's cases showing.
   */
  setListMode(mode: CaseListMode): void {
    if (mode === this._listMode()) return
    this._listMode.set(mode)
    const namespaceId = this.currentNamespaceId
    // In a project every case of it is listed whatever the mode: nothing to reload.
    if (!namespaceId || this.currentProjectId) return
    this.cases.set([])
    this._listNamespaceId.set(null)
    this._listProjectId.set(null)
    this.refreshPending = false
    this.cancelLoad$.next()
    this.loadInFlight = false
    this.startLoad(namespaceId)
  }

  /**
   * Refresh the active namespace without clearing the visible list. Repeated signals
   * during a request are collapsed into one trailing refresh, so the last invalidation
   * is never lost and an older response can never overwrite a newer one.
   */
  refreshCases(namespaceId: string): void {
    if (namespaceId !== this.currentNamespaceId) return
    if (this.loadInFlight) {
      this.refreshPending = true
      return
    }
    this.startLoad(namespaceId)
  }

  private startLoad(namespaceId: string): void {
    this.loadInFlight = true
    const projectId = this.currentProjectId
    // The mode is read here, at each (re)start, so a live refresh always follows the mode in force.
    const source$: Observable<Case[]> = projectId
      ? this.projectApi().listCases(projectId)
      : this._listMode() === 'all'
        ? this.caseController.listByParentCase(namespaceId)
        : this.caseController.listMineByParentCase(namespaceId)
    source$
      .pipe(
        takeUntil(this.cancelLoad$),
        finalize(() => this.finishLoad(namespaceId))
      )
      .subscribe({
        next: (cases) => {
          if (namespaceId === this.currentNamespaceId && projectId === this.currentProjectId) {
            this.cases.set(cases)
            this._listNamespaceId.set(namespaceId)
            this._listProjectId.set(projectId)
          }
        },
        error: (err) => {
          console.error(`[CaseState] Failed to load cases for namespace ${namespaceId}:`, err)
        },
      })
  }

  private finishLoad(namespaceId: string): void {
    if (namespaceId !== this.currentNamespaceId) return
    this.loadInFlight = false
    if (this.refreshPending) {
      this.refreshPending = false
      this.startLoad(namespaceId)
    }
  }

  /**
   * Soft-delete a case, then reload the current namespace's list so it drops out of the
   * drawer. Returns the request so the caller can react (e.g. leave the deleted case's view).
   */
  deleteCase(caseId: string): Observable<void> {
    return this.caseController.deleteCase(caseId).pipe(tap(() => this.reloadCurrent()))
  }

  /**
   * Stop (kill) a case: the agent and its running sub-cases are terminated, the history and files are kept
   * and the case can be reopened. The status is patched in the list at once; the case's own event stream
   * confirms it for an open chat.
   */
  killCase(caseId: string): Observable<void> {
    return this.caseController.killCase(caseId).pipe(tap(() => this.updateCaseStatus(caseId, CaseStatusEnum.KILLED)))
  }

  /**
   * Continue a case in another namespace: the server creates a new case there, holding the conversation as a file,
   * and returns it. [newCaseId] is chosen by the caller and sent again on a retry, so that the same case is returned
   * instead of a second one. The new case belongs to another namespace than the list held here, so it is not added
   * to it: the list of the target is loaded when the shell navigates there. With [includeFiles] the files of the case
   * are copied too (the server refuses with a 422 above its size limit).
   */
  continueIn(
    sourceCaseId: string,
    targetNamespaceId: string,
    newCaseId: string,
    includeFiles: boolean
  ): Observable<Case> {
    return this.continuationApi.continueCase(sourceCaseId, { targetNamespaceId, caseId: newCaseId, includeFiles })
  }

  /**
   * Star / unstar a case for the current user. The favorite flag is flipped optimistically
   * in the list (so the drawer reflects it at once) and reverted locally if the request
   * fails. Returns the request so the caller can surface an error.
   */
  setStarred(caseId: string, starred: boolean): Observable<void> {
    // defer so the optimistic flip is tied to subscription: an unsubscribed call never
    // diverges the signal from the server, and the revert always pairs with the request.
    return defer(() => {
      this.patchFavorite(caseId, starred)
      const request = starred ? this.caseController.starCase(caseId) : this.caseController.unstarCase(caseId)
      return request.pipe(
        catchError((err) => {
          this.patchFavorite(caseId, !starred)
          return throwError(() => err)
        })
      )
    })
  }

  /** Rename through the same queue as header edits to preserve save ordering. */
  renameCase(caseId: string, title: string): Observable<Case> {
    return this.updateCaseFields(caseId, { title })
  }

  /**
   * Save editable fields in order for each case. Wait for the previous save to settle
   * before reading the current state or applying the optimistic patch, so a failed
   * save can never become the rollback snapshot of the next one.
   *
   * Once subscribed, a save finishes even if its caller navigates away. Sharing the
   * request also lets the next queued save await it without issuing it twice.
   */
  updateCaseFields(caseId: string, patch: { title?: string; runCostThreshold?: number }): Observable<Case> {
    return this.enqueueSave(caseId, (state) => this.saveCaseFields(caseId, patch, state))
  }

  /**
   * Set the case-level reasoning effort, or remove it with null so each agent uses the effort of its
   * model again. Queued with the other saves of the case: the server rewrites the whole case on each
   * save, so a rename sent at the same time could otherwise restore the previous effort.
   */
  setReasoningEffort(caseId: string, effort: ReasoningEffort | null): Observable<Case> {
    return this.enqueueSave(caseId, (state) => this.saveReasoningEffort(caseId, effort, state))
  }

  /**
   * Set the case-level AI model (an alias or an API model name), or remove it with null so each agent uses its
   * own model again. Queued with the other saves of the case, like [setReasoningEffort]: the server rewrites the
   * whole case on each save. An unknown model is refused by the server (400) and the optimistic value rolled back.
   */
  setModel(caseId: string, modelName: string | null): Observable<Case> {
    return this.enqueueSave(caseId, (state) => this.saveModel(caseId, modelName, state))
  }

  private enqueueSave(caseId: string, save: (state: { confirmed: Case }) => Observable<Case>): Observable<Case> {
    return defer(() => {
      const pending = this.pendingUpdates.get(caseId)
      const existing = this.cases().find((c) => c.id === caseId)
      if (!existing && !pending) {
        return throwError(() => new Error(`[CaseState] Case ${caseId} is not in the current list`))
      }
      // Keep confirmed state outside the visible list, which navigation may replace
      // while an already subscribed save is waiting in the queue.
      const state = pending?.state ?? { confirmed: existing! }
      const ready = pending
        ? pending.request.pipe(
            catchError(() => EMPTY),
            ignoreElements(),
            endWith(undefined)
          )
        : of(undefined)
      const request = ready.pipe(
        concatMap(() => save(state)),
        finalize(() => {
          if (this.pendingUpdates.get(caseId)?.request === request) this.pendingUpdates.delete(caseId)
        }),
        shareReplay({ bufferSize: 1, refCount: false })
      )
      this.pendingUpdates.set(caseId, { request, state })
      return request
    })
  }

  /** Refresh configuration after a cost confirmation without copying the live run snapshot. */
  refreshCaseThreshold(caseId: string): void {
    const pending = this.pendingUpdates.get(caseId)
    const ready = pending
      ? pending.request.pipe(
          catchError(() => EMPTY),
          ignoreElements(),
          endWith(undefined)
        )
      : of(undefined)
    ready.pipe(concatMap(() => this.caseController.getByIdCase(caseId))).subscribe({
      next: (updated) => {
        if (!this.pendingUpdates.has(caseId)) {
          this.patchFields(caseId, { runCostThreshold: updated.runCostThreshold })
        }
      },
      error: () => {
        /* The next case load will refresh configuration. */
      },
    })
  }

  private saveCaseFields(
    caseId: string,
    patch: { title?: string; runCostThreshold?: number },
    state: { confirmed: Case }
  ): Observable<Case> {
    return defer(() => {
      const existing = state.confirmed
      const previous = { title: existing.title, runCostThreshold: existing.runCostThreshold }
      this.patchFields(caseId, patch)
      // Keep required fields such as namespaceId. Undefined values are omitted from
      // JSON; the server treats an omitted threshold as "keep existing".
      const payload: Case = { ...existing, ...patch, runCostThreshold: patch.runCostThreshold }
      return this.caseController.updateCase(caseId, payload).pipe(
        tap((updated) => {
          state.confirmed = { ...existing, title: updated.title, runCostThreshold: updated.runCostThreshold }
          this.patchFields(caseId, { title: updated.title, runCostThreshold: updated.runCostThreshold })
        }),
        catchError((err) => {
          this.patchFields(caseId, previous)
          return throwError(() => err)
        })
      )
    })
  }

  private saveReasoningEffort(
    caseId: string,
    effort: ReasoningEffort | null,
    state: { confirmed: Case }
  ): Observable<Case> {
    return defer(() => {
      const previous = state.confirmed.reasoningEffort
      this.patchReasoningEffort(caseId, effort ?? undefined)
      // An omitted field removes the override.
      return this.caseController.setReasoningEffortCase(caseId, { reasoningEffort: effort ?? undefined }).pipe(
        tap((updated) => {
          state.confirmed = { ...state.confirmed, reasoningEffort: updated.reasoningEffort }
          this.patchReasoningEffort(caseId, updated.reasoningEffort)
        }),
        catchError((err) => {
          this.patchReasoningEffort(caseId, previous)
          return throwError(() => err)
        })
      )
    })
  }

  private patchReasoningEffort(caseId: string, reasoningEffort: ReasoningEffort | undefined): void {
    this.cases.update((list) => list.map((c) => (c.id === caseId ? { ...c, reasoningEffort } : c)))
  }

  private saveModel(caseId: string, modelName: string | null, state: { confirmed: Case }): Observable<Case> {
    return defer(() => {
      const previous = state.confirmed.modelName
      this.patchModel(caseId, modelName ?? undefined)
      // An omitted field removes the override.
      return this.caseController.setModelCase(caseId, { modelName: modelName ?? undefined }).pipe(
        tap((updated) => {
          state.confirmed = { ...state.confirmed, modelName: updated.modelName }
          this.patchModel(caseId, updated.modelName)
        }),
        catchError((err) => {
          this.patchModel(caseId, previous)
          return throwError(() => err)
        })
      )
    })
  }

  private patchModel(caseId: string, modelName: string | undefined): void {
    this.cases.update((list) => list.map((c) => (c.id === caseId ? { ...c, modelName } : c)))
  }

  /** Set the favorite flag of a single case in-place (immutably, to re-emit the signal). */
  private patchFavorite(caseId: string, favorite: boolean): void {
    this.cases.update((list) => list.map((c) => (c.id === caseId ? { ...c, favorite } : c)))
  }

  /**
   * Apply a partial field patch to a single case in-place.
   * Uses a mapped type to allow `undefined` for optional fields without carrying `null`.
   */
  private patchFields(caseId: string, patch: { title?: string; runCostThreshold?: number }): void {
    this.cases.update((list) => list.map((c) => (c.id === caseId ? { ...c, ...patch } : c)))
  }

  /**
   * Set the title of a single case in-place (immutably, to re-emit the signal).
   * Accepts undefined so a revert can restore a case that had no title: '' is not nullish, and
   * the drawer falls back to the case ID only on a nullish title.
   */
  private patchTitle(caseId: string, title: string | undefined): void {
    this.cases.update((list) => list.map((c) => (c.id === caseId ? { ...c, title } : c)))
  }

  /**
   * The namespace a case lives in, for a link that names the case only (`/home?case=<uuid>`): `GET /api/cases/{id}`.
   * Null when the reader cannot get the case (404: missing, or not readable by them), when it was removed, and on any
   * other failure, so that the caller falls back on its default.
   */
  resolveCaseNamespace(caseId: string): Observable<string | null> {
    return this.caseController.getByIdCase(caseId).pipe(
      map((found) => (found.removed ? null : (found.namespaceId ?? null))),
      catchError(() => of(null))
    )
  }

  /**
   * The project a case belongs to (`projectId: null` for a namespace-level case), for a link that opens a case without
   * saying which project it is in. Null when the case cannot be read or the request failed: the shell then keeps the
   * URL as it is, rather than mistake a failure for "namespace level".
   */
  resolveCaseProject(caseId: string): Observable<{ projectId: string | null } | null> {
    return this.caseController.getByIdCase(caseId).pipe(
      map((found) => (found.removed ? null : { projectId: (found as CaseWithProject).projectId ?? null })),
      catchError(() => of(null))
    )
  }

  /** Reload the currently held namespace (no-op before the first load). */
  reloadCurrent(): void {
    if (this.currentNamespaceId) {
      this.refreshCases(this.currentNamespaceId)
    }
  }

  /**
   * Prepend a newly created case to the list.
   * Called immediately after POST /api/cases so the drawer updates without a reload.
   */
  addCase(newCase: Case): void {
    this.cases.update((list) => [newCase, ...list])
  }

  /**
   * Patch the title of a single case in-place.
   * Called when a CaseUpdatedEvent arrives via SSE.
   * No-op if the case is not in the current list.
   */
  updateCaseTitle(caseId: string, title: string): void {
    this.patchTitle(caseId, title)
  }

  /**
   * Patch the status of a single case in-place.
   * Called when a CaseStatusEvent arrives via SSE so the drawer stays in sync
   * without waiting for a full reload.
   * No-op if the case is not in the current list.
   */
  updateCaseStatus(caseId: string, status: string): void {
    this.cases.update((list) =>
      list.map((c) =>
        c.id === caseId ? { ...c, status: status as import('@whoz-oss/agentos-api-client').CaseStatusEnum } : c
      )
    )
  }

  /** Forward a persisted agent answer to consumers that need an event-driven refresh. */
  notifyAgentMessageEvent(event: MessageEvent): void {
    this.agentMessageEventSubject.next(event)
  }
}
