import { DestroyRef, inject, Injectable, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import {
  Case,
  CaseControllerService,
  CaseStatusEnum,
  ProjectApiService,
  type ProjectListItem,
} from '@whoz-oss/agentos-api-client'
import { catchError, defer, filter, finalize, Observable, Subject, takeUntil, tap, throwError } from 'rxjs'
import { CaseListMode } from './case-state.service'
import { GlobalStreamService } from './global-stream.service'

/** localStorage key of the explicit expand / collapse choices, a JSON object `{ [namespaceId]: boolean }`. */
export const NAMESPACE_SECTIONS_STORAGE_KEY = 'agentos.sidebar.namespaceSections'

/**
 * NamespaceSectionsStateService — the case lists of the namespaces shown as sidebar sections ("All at once" mode),
 * and the expand / collapse choices of those sections.
 *
 * Provided by CaseShellComponent, so it lives and dies with the shell and its subscriptions never leak.
 *
 * It holds only the **non-active** expanded namespaces: the active one keeps coming from CaseStateService, which also
 * receives the live title / status patches of the open chat. A held namespace is loaded once, then kept fresh from the
 * aggregated global stream (its own invalidations, and every reconnection of the stream, which replays nothing).
 * Refreshes are coalesced per namespace: one request in flight, and one trailing refresh however many signals came
 * meanwhile, so an older answer can never overwrite a newer one.
 *
 * It also holds the projects of those namespaces (#2158), which their sections list and count: loaded with the cases, and
 * refreshed on the same signals (the activity order of the projects follows their cases). The projects are a second,
 * independent list: a failing request leaves the cases alone.
 */
@Injectable()
export class NamespaceSectionsStateService {
  private readonly caseController = inject(CaseControllerService)
  private readonly projectApi = inject(ProjectApiService)
  private readonly globalStream = inject(GlobalStreamService)

  private readonly _overrides = signal<Record<string, boolean>>(readStoredOverrides())

  /** Explicit expand / collapse choices of the user, by namespace id. */
  readonly overrides = this._overrides.asReadonly()

  /** Last loaded list by namespace id. Kept after a release, so a re-expanded section shows it while it refreshes. */
  private readonly lists = signal<Record<string, Case[]>>({})

  private readonly modes = signal<Record<string, CaseListMode>>({})

  /** Namespaces kept fresh. */
  private readonly held = new Set<string>()

  /** Token of the request in flight, by namespace id: a request is current only while its token is. */
  private readonly inFlight = new Map<string, symbol>()

  /** Namespaces that were invalidated while a request was in flight. */
  private readonly pending = new Set<string>()

  private readonly cancelled$ = new Subject<string>()

  /** Last loaded projects by namespace id. Kept after a release, like [lists]. */
  private readonly projectLists = signal<Record<string, ProjectListItem[]>>({})

  /** Token of the projects request in flight, by namespace id. */
  private readonly projectsInFlight = new Map<string, symbol>()

  /** Namespaces whose projects were invalidated while a request was in flight. */
  private readonly projectsPending = new Set<string>()

  private readonly projectsCancelled$ = new Subject<string>()

  constructor() {
    const destroyRef = inject(DestroyRef)
    this.globalStream.caseListInvalidations$.pipe(takeUntilDestroyed(destroyRef)).subscribe((namespaceId) => {
      if (!this.held.has(namespaceId)) return
      this.load(namespaceId)
      this.loadProjects(namespaceId)
    })
    this.globalStream.connected$.pipe(takeUntilDestroyed(destroyRef)).subscribe(() => {
      for (const namespaceId of this.held) {
        this.load(namespaceId)
        this.loadProjects(namespaceId)
      }
    })
  }

  // ---------------------------------------------------------------------------
  // Expansion
  // ---------------------------------------------------------------------------

  /** Remember the choice of the user for a section, in the browser. */
  setExpanded(namespaceId: string, expanded: boolean): void {
    this._overrides.update((current) => ({ ...current, [namespaceId]: expanded }))
    try {
      localStorage.setItem(NAMESPACE_SECTIONS_STORAGE_KEY, JSON.stringify(this._overrides()))
    } catch {
      // localStorage may be unavailable (e.g. private mode); the choice still applies for the session.
    }
  }

  // ---------------------------------------------------------------------------
  // Lists
  // ---------------------------------------------------------------------------

  /** The cases of a namespace, or null while they are not loaded. Reactive: read it inside a computed. */
  casesOf(namespaceId: string): Case[] | null {
    return this.lists()[namespaceId] ?? null
  }

  /**
   * Store a list as the cached one of a namespace, with the list mode it is of, replacing older ones. It neither holds,
   * loads nor cancels anything. It lets the shell hand over the list of the namespace that stops being active (the
   * freshest one known: the open chat kept it live, and no request of this service is in flight for it, `release`
   * cancelled it when it became active), so that its section has something to show while `hold` refreshes it. The mode
   * is stored too, so that the `hold` that follows finds the mode it imposes already in force and does not go through
   * `applyMode`, which would delete the list just seeded.
   */
  seed(namespaceId: string, cases: Case[], mode: CaseListMode): void {
    this.modes.update((current) => ({ ...current, [namespaceId]: mode }))
    this.lists.update((current) => ({ ...current, [namespaceId]: cases }))
  }

  /** The projects of a namespace the caller can list, or null while they are not loaded. Reactive. */
  projectsOf(namespaceId: string): ProjectListItem[] | null {
    return this.projectLists()[namespaceId] ?? null
  }

  /** The list held for a namespace. Reactive. */
  listModeOf(namespaceId: string): CaseListMode {
    return this.modes()[namespaceId] ?? 'mine'
  }

  /**
   * Start keeping a namespace fresh: load it now (the cached list stays visible meanwhile), then on its invalidations.
   * [forced] is the list the namespace imposes (OWN: mine, ALL: all), or null when the caller chooses (SWITCH): a
   * change of it reloads. Calling it again for a held namespace only applies a changed [forced].
   */
  hold(namespaceId: string, forced: CaseListMode | null): void {
    const wasHeld = this.held.has(namespaceId)
    this.held.add(namespaceId)
    if (!wasHeld) this.loadProjects(namespaceId)
    if (forced !== null && forced !== this.listModeOf(namespaceId)) {
      this.applyMode(namespaceId, forced)
      return
    }
    if (!wasHeld) this.load(namespaceId)
  }

  /** Stop keeping a namespace fresh and drop its requests in flight. The last lists stay cached. */
  release(namespaceId: string): void {
    this.held.delete(namespaceId)
    this.cancel(namespaceId)
    this.cancelProjects(namespaceId)
  }

  /** The caller's own choice, for a namespace set to SWITCH. */
  setListMode(namespaceId: string, mode: CaseListMode): void {
    if (mode === this.listModeOf(namespaceId)) return
    this.applyMode(namespaceId, mode)
  }

  private applyMode(namespaceId: string, mode: CaseListMode): void {
    this.modes.update((current) => ({ ...current, [namespaceId]: mode }))
    // Like a namespace switch, the list is cleared and the request in flight dropped: an answer of the previous mode
    // can never land in the new one.
    this.cancel(namespaceId)
    this.lists.update((current) => {
      const next = { ...current }
      delete next[namespaceId]
      return next
    })
    if (this.held.has(namespaceId)) this.load(namespaceId)
  }

  private cancel(namespaceId: string): void {
    this.inFlight.delete(namespaceId)
    this.pending.delete(namespaceId)
    this.cancelled$.next(namespaceId)
  }

  private load(namespaceId: string): void {
    if (this.inFlight.has(namespaceId)) {
      this.pending.add(namespaceId)
      return
    }
    // Set before subscribing: a synchronous source finishes inside subscribe().
    const token = Symbol(namespaceId)
    this.inFlight.set(namespaceId, token)
    const source$ =
      this.listModeOf(namespaceId) === 'all'
        ? this.caseController.listByParentCase(namespaceId)
        : this.caseController.listMineByParentCase(namespaceId)
    source$
      .pipe(
        takeUntil(this.cancelled$.pipe(filter((cancelled) => cancelled === namespaceId))),
        finalize(() => this.finish(namespaceId, token))
      )
      .subscribe({
        next: (cases) => {
          if (this.inFlight.get(namespaceId) === token) {
            this.lists.update((current) => ({ ...current, [namespaceId]: cases }))
          }
        },
        error: (err) => console.error(`[NamespaceSections] Failed to load cases for namespace ${namespaceId}:`, err),
      })
  }

  private finish(namespaceId: string, token: symbol): void {
    if (this.inFlight.get(namespaceId) !== token) return
    this.inFlight.delete(namespaceId)
    if (this.pending.delete(namespaceId) && this.held.has(namespaceId)) this.load(namespaceId)
  }

  private cancelProjects(namespaceId: string): void {
    this.projectsInFlight.delete(namespaceId)
    this.projectsPending.delete(namespaceId)
    this.projectsCancelled$.next(namespaceId)
  }

  /**
   * Load the projects of a namespace: one request in flight, one trailing reload however many signals came meanwhile.
   * A failure is logged and keeps the cached list, or gives an empty one when nothing was cached: a server or a caller
   * that cannot list projects must not leave the section waiting for them.
   */
  private loadProjects(namespaceId: string): void {
    if (this.projectsInFlight.has(namespaceId)) {
      this.projectsPending.add(namespaceId)
      return
    }
    // Set before subscribing: a synchronous source finishes inside subscribe().
    const token = Symbol(namespaceId)
    this.projectsInFlight.set(namespaceId, token)
    this.projectApi
      .listByNamespace(namespaceId)
      .pipe(
        takeUntil(this.projectsCancelled$.pipe(filter((cancelled) => cancelled === namespaceId))),
        finalize(() => this.finishProjects(namespaceId, token))
      )
      .subscribe({
        next: (projects) => {
          if (this.projectsInFlight.get(namespaceId) === token) {
            this.projectLists.update((current) => ({ ...current, [namespaceId]: projects }))
          }
        },
        error: (err) => {
          console.error(`[NamespaceSections] Failed to load the projects of namespace ${namespaceId}:`, err)
          if (this.projectsInFlight.get(namespaceId) !== token) return
          this.projectLists.update((current) => (namespaceId in current ? current : { ...current, [namespaceId]: [] }))
        },
      })
  }

  private finishProjects(namespaceId: string, token: symbol): void {
    if (this.projectsInFlight.get(namespaceId) !== token) return
    this.projectsInFlight.delete(namespaceId)
    if (this.projectsPending.delete(namespaceId) && this.held.has(namespaceId)) this.loadProjects(namespaceId)
  }

  // ---------------------------------------------------------------------------
  // Mutations on a held list
  // ---------------------------------------------------------------------------

  /** Star / unstar a case: flipped at once in the list, put back if the request fails. */
  setStarred(namespaceId: string, caseId: string, starred: boolean): Observable<void> {
    // defer: the optimistic flip is tied to the subscription, and its revert always pairs with the request.
    return defer(() => {
      this.patchCase(namespaceId, caseId, { favorite: starred })
      const request = starred ? this.caseController.starCase(caseId) : this.caseController.unstarCase(caseId)
      return request.pipe(
        catchError((err) => {
          this.patchCase(namespaceId, caseId, { favorite: !starred })
          return throwError(() => err)
        })
      )
    })
  }

  /**
   * Rename a case: the title is applied at once and put back if the request fails. The server wants the whole
   * resource (namespaceId is required) and takes an omitted threshold as "keep it".
   */
  rename(namespaceId: string, caseId: string, title: string): Observable<Case> {
    return defer(() => {
      const existing = this.casesOf(namespaceId)?.find((item) => item.id === caseId)
      if (!existing) return throwError(() => new Error(`[NamespaceSections] Case ${caseId} is not in the list`))
      this.patchCase(namespaceId, caseId, { title })
      return this.caseController.updateCase(caseId, { ...existing, title, runCostThreshold: undefined }).pipe(
        // Single-case answers carry neither favorite nor role: only the title is taken back.
        tap((updated) => this.patchCase(namespaceId, caseId, { title: updated.title })),
        catchError((err) => {
          this.patchCase(namespaceId, caseId, { title: existing.title })
          return throwError(() => err)
        })
      )
    })
  }

  /** Delete a case (and its sub-cases), then reload the namespace so they drop out of the list. */
  delete(namespaceId: string, caseId: string): Observable<void> {
    return this.caseController.deleteCase(caseId).pipe(tap(() => this.refresh(namespaceId)))
  }

  /** Stop a case: its status is patched in the list at once. */
  kill(namespaceId: string, caseId: string): Observable<void> {
    return this.caseController
      .killCase(caseId)
      .pipe(tap(() => this.patchCase(namespaceId, caseId, { status: CaseStatusEnum.KILLED })))
  }

  /** Reload a held namespace now, without clearing its list. */
  refresh(namespaceId: string): void {
    if (this.held.has(namespaceId)) this.load(namespaceId)
  }

  private patchCase(namespaceId: string, caseId: string, patch: Partial<Case>): void {
    this.lists.update((current) => {
      const list = current[namespaceId]
      if (!list) return current
      return { ...current, [namespaceId]: list.map((item) => (item.id === caseId ? { ...item, ...patch } : item)) }
    })
  }
}

/** The stored choices, or none when absent, unreadable or not an object of booleans. */
function readStoredOverrides(): Record<string, boolean> {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(NAMESPACE_SECTIONS_STORAGE_KEY) ?? '{}')
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {}
    return Object.fromEntries(Object.entries(parsed).filter(([, value]) => typeof value === 'boolean'))
  } catch {
    return {}
  }
}
