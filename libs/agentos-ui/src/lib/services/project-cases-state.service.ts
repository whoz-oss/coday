import { DestroyRef, inject, Injectable, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { Case, CaseControllerService, CaseStatusEnum, ProjectApiService } from '@whoz-oss/agentos-api-client'
import { catchError, defer, filter, finalize, Observable, Subject, takeUntil, tap, throwError } from 'rxjs'
import { CaseListMode } from './case-state.service'
import { GlobalStreamService } from './global-stream.service'

/**
 * A place of the sidebar whose cases are listed: a project, or the namespace level (the "Recent" section).
 *
 * `projectId` is null for the namespace level, which is then listed with the [mode] in force (mine / all).
 */
export type CasePlace =
  | { namespaceId: string; projectId: string }
  | { namespaceId: string; projectId: null; mode: CaseListMode }

/** Key of a place in the lists: one per project, one for the namespace level of a namespace. */
export function placeKey(place: { namespaceId: string; projectId: string | null }): string {
  return place.projectId ? `project:${place.projectId}` : `namespace:${place.namespaceId}`
}

/**
 * ProjectCasesStateService — the case lists of the places of the sidebar that are listed but not in view (#2121): the
 * unfolded projects, and the namespace level while a project is in view.
 *
 * The place in view always comes from CaseStateService, which the open chat keeps live (titles, statuses); this service
 * holds every other visible one, like NamespaceSectionsStateService does for the namespaces of the "All at once" mode.
 * Provided by CaseShellComponent, so it lives and dies with the shell and its subscriptions never leak.
 *
 * A held place is loaded once, then kept fresh from the aggregated global stream (the invalidations of its namespace,
 * project cases included, and every reconnection of the stream, which replays nothing). Refreshes are coalesced per
 * place: one request in flight, and one trailing refresh however many signals came meanwhile, so an older answer can
 * never overwrite a newer one. A list stays cached after its release: a place that becomes visible again shows it
 * while it refreshes.
 */
@Injectable()
export class ProjectCasesStateService {
  private readonly caseController = inject(CaseControllerService)
  private readonly projectApi = inject(ProjectApiService)
  private readonly globalStream = inject(GlobalStreamService)

  /** Last loaded list by place key. */
  private readonly lists = signal<Record<string, Case[]>>({})

  /** The places kept fresh, by key. */
  private readonly held = new Map<string, CasePlace>()

  /** Token of the request in flight, by key: a request is current only while its token is. */
  private readonly inFlight = new Map<string, symbol>()

  /** Places that were invalidated while a request was in flight. */
  private readonly pending = new Set<string>()

  private readonly cancelled$ = new Subject<string>()

  constructor() {
    const destroyRef = inject(DestroyRef)
    this.globalStream.caseListInvalidations$.pipe(takeUntilDestroyed(destroyRef)).subscribe((namespaceId) => {
      for (const [key, place] of this.held) if (place.namespaceId === namespaceId) this.load(key)
    })
    this.globalStream.connected$.pipe(takeUntilDestroyed(destroyRef)).subscribe(() => {
      for (const key of this.held.keys()) this.load(key)
    })
  }

  /** The cases of a place, or null while they are not loaded. Reactive: read it inside a computed. */
  casesOf(key: string): Case[] | null {
    return this.lists()[key] ?? null
  }

  /**
   * The held list a case is in, with the case: a row action on a case that is not in the place in view goes through the
   * list that shows it. Null when no held list has it. Reactive.
   */
  locate(caseId: string): { key: string; case: Case } | null {
    for (const [key, list] of Object.entries(this.lists())) {
      const found = list.find((item) => item.id === caseId)
      if (found) return { key, case: found }
    }
    return null
  }

  /**
   * Store a list as the cached one of a place, replacing older ones. It neither holds, loads nor cancels anything: it
   * lets the shell hand over the list of the place that stops being in view (the freshest one known, since the open
   * chat kept it live), so that its node has something to show while [hold] refreshes it.
   */
  seed(key: string, cases: Case[]): void {
    this.lists.update((current) => ({ ...current, [key]: cases }))
  }

  /**
   * Start keeping a place fresh: load it now (the cached list stays visible meanwhile), then on its invalidations.
   * Holding a place that is already held does nothing, except for the namespace level whose list mode changed: its
   * list is dropped and loaded again, since an answer of the previous mode must never land in the new one.
   */
  hold(place: CasePlace): void {
    const key = placeKey(place)
    const current = this.held.get(key)
    this.held.set(key, place)
    if (!current) {
      this.load(key)
      return
    }
    if (current.projectId === null && place.projectId === null && current.mode !== place.mode) {
      this.cancel(key)
      this.lists.update((lists) => {
        const next = { ...lists }
        delete next[key]
        return next
      })
      this.load(key)
    }
  }

  /** Stop keeping a place fresh and drop its request in flight. The last list stays cached. */
  release(key: string): void {
    this.held.delete(key)
    this.cancel(key)
  }

  /** Reload a held place now, without clearing its list. */
  refresh(key: string): void {
    if (this.held.has(key)) this.load(key)
  }

  private cancel(key: string): void {
    this.inFlight.delete(key)
    this.pending.delete(key)
    this.cancelled$.next(key)
  }

  private source(place: CasePlace): Observable<Case[]> {
    if (place.projectId !== null) return this.projectApi.listCases(place.projectId)
    return place.mode === 'all'
      ? this.caseController.listByParentCase(place.namespaceId)
      : this.caseController.listMineByParentCase(place.namespaceId)
  }

  private load(key: string): void {
    const place = this.held.get(key)
    if (!place) return
    if (this.inFlight.has(key)) {
      this.pending.add(key)
      return
    }
    // Set before subscribing: a synchronous source finishes inside subscribe().
    const token = Symbol(key)
    this.inFlight.set(key, token)
    this.source(place)
      .pipe(
        takeUntil(this.cancelled$.pipe(filter((cancelled) => cancelled === key))),
        finalize(() => this.finish(key, token))
      )
      .subscribe({
        next: (cases) => {
          if (this.inFlight.get(key) === token) this.lists.update((current) => ({ ...current, [key]: cases }))
        },
        error: (err) => console.error(`[ProjectCases] Failed to load the cases of ${key}:`, err),
      })
  }

  private finish(key: string, token: symbol): void {
    if (this.inFlight.get(key) !== token) return
    this.inFlight.delete(key)
    if (this.pending.delete(key) && this.held.has(key)) this.load(key)
  }

  // ---------------------------------------------------------------------------
  // Mutations on a held list
  // ---------------------------------------------------------------------------

  /** Star / unstar a case: flipped at once in the list, put back if the request fails. */
  setStarred(key: string, caseId: string, starred: boolean): Observable<void> {
    // defer: the optimistic flip is tied to the subscription, and its revert always pairs with the request.
    return defer(() => {
      this.patchCase(key, caseId, { favorite: starred })
      const request = starred ? this.caseController.starCase(caseId) : this.caseController.unstarCase(caseId)
      return request.pipe(
        catchError((err) => {
          this.patchCase(key, caseId, { favorite: !starred })
          return throwError(() => err)
        })
      )
    })
  }

  /**
   * Rename a case: the title is applied at once and put back if the request fails. The server wants the whole
   * resource (namespaceId is required) and takes an omitted threshold as "keep it".
   */
  rename(key: string, caseId: string, title: string): Observable<Case> {
    return defer(() => {
      const existing = this.casesOf(key)?.find((item) => item.id === caseId)
      if (!existing) return throwError(() => new Error(`[ProjectCases] Case ${caseId} is not in the list`))
      this.patchCase(key, caseId, { title })
      return this.caseController.updateCase(caseId, { ...existing, title, runCostThreshold: undefined }).pipe(
        // Single-case answers carry neither favorite nor role: only the title is taken back.
        tap((updated) => this.patchCase(key, caseId, { title: updated.title })),
        catchError((err) => {
          this.patchCase(key, caseId, { title: existing.title })
          return throwError(() => err)
        })
      )
    })
  }

  /** Delete a case (and its sub-cases), then reload the place so they drop out of the list. */
  delete(key: string, caseId: string): Observable<void> {
    return this.caseController.deleteCase(caseId).pipe(tap(() => this.refresh(key)))
  }

  /** Stop a case: its status is patched in the list at once. */
  kill(key: string, caseId: string): Observable<void> {
    return this.caseController
      .killCase(caseId)
      .pipe(tap(() => this.patchCase(key, caseId, { status: CaseStatusEnum.KILLED })))
  }

  private patchCase(key: string, caseId: string, patch: Partial<Case>): void {
    this.lists.update((current) => {
      const list = current[key]
      if (!list) return current
      return { ...current, [key]: list.map((item) => (item.id === caseId ? { ...item, ...patch } : item)) }
    })
  }
}
