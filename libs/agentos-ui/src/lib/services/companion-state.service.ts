import { DestroyRef, inject, Injectable, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { Case, CaseControllerService, NotificationsService } from '@whoz-oss/agentos-api-client'
import { EMPTY, Observable, of } from 'rxjs'
import { catchError, map, mergeMap, switchMap } from 'rxjs/operators'
import { toCompanionNotification } from '../utils/companion-notification-mapper'
import type { NotificationContent, NotificationContentKind } from '../utils/notification-content'
import { CaseStateService } from './case-state.service'
import { BrowserNotificationService } from './browser-notification.service'
import { CompanionPipService } from './companion-pip.service'
import { GlobalStreamService } from './global-stream.service'

// ---------------------------------------------------------------------------
// Notification types (shared with CompanionComponent)
// ---------------------------------------------------------------------------

/**
 * `id` is the id of the in-app notification: the Companion card and the bell entry are the same record. What clears
 * the card is that record being resolved.
 */
interface CardBase {
  id: string
  caseId: string
  namespaceId: string
}

/** What a card says is the content of the notification, shared with the bell and the browser pop-up. */
type ContentOf<K extends NotificationContentKind> = Extract<NotificationContent, { kind: K }>

/**
 * `sourceEventId` is the id of the pending confirmation event: what an approval or a denial is posted against.
 */
export type ConfirmationNotification = CardBase & ContentOf<'confirmation'> & { blocking: true; sourceEventId: string }

/** `sourceEventId` is the id of the question event: what an answer is posted against. */
export type QuestionNotification = CardBase & ContentOf<'question'> & { blocking: true; sourceEventId: string }

export type FinishedNotification = CardBase & ContentOf<'finished'> & { blocking: false }

/** The agent that stopped on an error, when it is known. */
export type ErrorNotification = CardBase & ContentOf<'error'> & { blocking: false }

/** A teammate named the user with `@handle` in a message of a shared case. */
export type MentionNotification = CardBase & ContentOf<'mention'> & { blocking: false }

export type CompanionNotification =
  | ConfirmationNotification
  | QuestionNotification
  | FinishedNotification
  | ErrorNotification
  | MentionNotification

export interface CaseGroup {
  caseId: string
  namespaceId: string
  /** Resolved asynchronously — starts as the short caseId fallback. */
  caseTitle: string
  notifications: CompanionNotification[]
}

interface ResolvedRootTarget {
  rootCaseId: string
  rootTitle: string
  isSubCase: boolean
}

// ---------------------------------------------------------------------------

const MAX_ANCESTOR_HOPS = 10

/**
 * Singleton service that owns the companion notification state and runs in the
 * MAIN document context (not inside the PiP window).
 *
 * The Companion is a presentation surface of the in-app notifications: it shows the very notifications the bell
 * lists, and never creates one. A `notification-created` signal of the global stream is turned into a card by fetching
 * the notification (`GET /api/notifications/inbox/{id}`), and a `notification-updated` signal clears the card once the
 * notification is resolved (the question answered, the action approved or denied), wherever that was done.
 *
 * Responsibilities:
 * - Fetch the notifications the global stream signals, and map them to cards
 * - Route sub-case blocking notifications to their root parent case group while
 *   filtering out non-blocking sub-case notifications
 * - Buffer and resolve root case titles
 * - Expose `groups` signal consumed by both the main app and the PiP CompanionComponent
 *
 * Alerts: the Companion beeps for a blocking card only while it is open. While it is closed, a browser popup is shown
 * instead (which the user may have muted on this device, see [BrowserNotificationService]); the app plays no beep for
 * a popup, the browser and the OS own that sound.
 *
 * CompanionComponent becomes a pure renderer — it reads `groups` from this service
 * and calls back into it for dismiss/approve/deny actions. Dismissing a card is local: it resolves nothing.
 *
 * This separation solves the chicken-and-egg problem where the subscription
 * previously lived inside CompanionComponent (which only exists inside the PiP window
 * and therefore cannot trigger the initial window open).
 */
@Injectable({ providedIn: 'root' })
export class CompanionStateService {
  private readonly destroyRef = inject(DestroyRef)
  private readonly globalStream = inject(GlobalStreamService)
  private readonly notificationsApi = inject(NotificationsService)
  private readonly caseController = inject(CaseControllerService)
  private readonly caseState = inject(CaseStateService)
  private readonly companionPip = inject(CompanionPipService)
  private readonly browserNotifications = inject(BrowserNotificationService)

  /** Notification groups ordered by first-event arrival, one group per root caseId. */
  readonly groups = signal<CaseGroup[]>([])

  private readonly dismissTimers = new Map<string, ReturnType<typeof setTimeout>>()
  private readonly rootCache = new Map<string, ResolvedRootTarget>()
  private readonly pendingByCase = new Map<string, CompanionNotification[]>()

  private sseStarted = false

  /**
   * Subscribe to the notification signals of the aggregated stream. Idempotent — safe to call more than once. Called at
   * app startup so notifications work whether the PiP window is open or not.
   *
   * The stream itself belongs to [GlobalStreamService]: one connection for the whole browser,
   * relayed to every tab (#1616). The raw case events it also carries are no longer read here: a card comes from a
   * notification, never from the event that caused it, so that the bell and the Companion cannot disagree.
   */
  startSse(): void {
    if (this.sseStarted) return
    this.sseStarted = true

    this.globalStream.notificationSignals$
      .pipe(
        mergeMap((id) => this.notificationsApi.getNotification(id).pipe(catchError(() => EMPTY))),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((item) => {
        const card = toCompanionNotification(item)
        if (card) this.routeNotification(card)
      })

    this.globalStream.notificationUpdates$
      .pipe(
        mergeMap((id) =>
          this.notificationsApi.getNotification(id).pipe(
            map((item) => ({ id, resolved: !!item.resolvedAt })),
            // Not found any more (access lost, expired): nothing to show, so nothing to keep.
            catchError(() => of({ id, resolved: true }))
          )
        ),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe(({ id, resolved }) => {
        if (resolved) this.removeNotificationById(id)
      })
  }

  // ---------------------------------------------------------------------------
  // Sub-case routing (Option B: blocking sub-case events attach to parent group)
  // ---------------------------------------------------------------------------

  private routeNotification(n: CompanionNotification): void {
    const cached = this.rootCache.get(n.caseId)
    if (cached) {
      if (cached.isSubCase && !n.blocking) return
      this.pushToGroup(cached.rootCaseId, n.namespaceId, cached.rootTitle, n)
      return
    }

    const syncTarget = this.tryResolveSync(n.caseId)
    if (syncTarget) {
      this.rootCache.set(n.caseId, syncTarget)
      if (syncTarget.isSubCase && !n.blocking) return
      this.pushToGroup(syncTarget.rootCaseId, n.namespaceId, syncTarget.rootTitle, n)
      return
    }

    const buf = this.pendingByCase.get(n.caseId) ?? []
    if (!buf.some((x) => x.id === n.id)) buf.push(n)
    this.pendingByCase.set(n.caseId, buf)

    if (buf.length === 1) {
      this.resolveRootAsync(n.caseId, false, 0)
        .pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe((target) => {
          const pending = this.pendingByCase.get(n.caseId) ?? []
          this.pendingByCase.delete(n.caseId)
          this.rootCache.set(n.caseId, target)
          for (const buffered of pending) {
            if (target.isSubCase && !buffered.blocking) continue
            this.pushToGroup(target.rootCaseId, buffered.namespaceId, target.rootTitle, buffered)
          }
        })
    }
  }

  /**
   * Attempts to resolve the root case synchronously from `CaseStateService.cases()`
   * and `rootCache`. Returns null if any ancestor in the chain is not yet in memory.
   */
  private tryResolveSync(caseId: string): ResolvedRootTarget | null {
    const cases = this.caseState.cases()
    let currentId = caseId
    let isSubCase = false

    for (let depth = 0; depth < MAX_ANCESTOR_HOPS; depth++) {
      const cached = this.rootCache.get(currentId)
      if (cached) {
        return {
          rootCaseId: cached.rootCaseId,
          rootTitle: cached.rootTitle,
          isSubCase: isSubCase || cached.isSubCase,
        }
      }

      const found = cases.find((c) => c.id === currentId)
      if (!found) return null

      if (!found.parentCaseId) {
        const rootCaseId = found.id ?? currentId
        const rootTitle = found.title ?? rootCaseId.slice(0, 8)
        return { rootCaseId, rootTitle, isSubCase }
      }

      isSubCase = true
      currentId = found.parentCaseId
    }

    return { rootCaseId: currentId, rootTitle: currentId.slice(0, 8), isSubCase }
  }

  /**
   * Walks up the `parentCaseId` chain via `CaseControllerService.getByIdCase` (using
   * in-memory state/cache whenever available) until it reaches the root case.
   */
  private resolveRootAsync(caseId: string, isSubCase: boolean, depth: number): Observable<ResolvedRootTarget> {
    if (depth >= MAX_ANCESTOR_HOPS) {
      return of({ rootCaseId: caseId, rootTitle: caseId.slice(0, 8), isSubCase })
    }

    const sync = this.tryResolveSync(caseId)
    if (sync) {
      return of({
        rootCaseId: sync.rootCaseId,
        rootTitle: sync.rootTitle,
        isSubCase: isSubCase || sync.isSubCase,
      })
    }

    return this.caseController.getByIdCase(caseId).pipe(
      switchMap((c: Case): Observable<ResolvedRootTarget> => {
        if (!c.parentCaseId) {
          const rootCaseId = c.id ?? caseId
          const rootTitle = c.title ?? rootCaseId.slice(0, 8)
          return of({ rootCaseId, rootTitle, isSubCase })
        }
        return this.resolveRootAsync(c.parentCaseId, true, depth + 1)
      }),
      map((target): ResolvedRootTarget => ({ ...target, isSubCase: isSubCase || target.isSubCase })),
      catchError(
        (): Observable<ResolvedRootTarget> => of({ rootCaseId: caseId, rootTitle: caseId.slice(0, 8), isSubCase })
      )
    )
  }

  // ---------------------------------------------------------------------------
  // Group management
  // ---------------------------------------------------------------------------

  private pushToGroup(groupCaseId: string, namespaceId: string, caseTitle: string, n: CompanionNotification): void {
    let added = false
    this.groups.update((prev) => {
      const existing = prev.find((g) => g.caseId === groupCaseId)
      if (existing) {
        if (existing.notifications.some((x) => x.id === n.id)) return prev
        added = true
        return prev.map((g) => (g.caseId === groupCaseId ? { ...g, notifications: [...g.notifications, n] } : g))
      }
      added = true
      return [...prev, { caseId: groupCaseId, namespaceId, caseTitle, notifications: [n] }]
    })

    // The Companion beeps only for a blocking card, and only while it is open: no beep for a browser popup.
    if (added && n.blocking && this.companionPip.isOpen()) {
      this.companionPip.playAlertBeep()
    }

    // When the Companion PiP window is closed, fall back to a native browser notification (which the user may have
    // muted on this device: the service checks the toggle and the permission). Its tag is the notification id.
    if (added && !this.companionPip.isOpen()) {
      this.browserNotifications.notify(groupCaseId, namespaceId, caseTitle, n)
    }
  }

  /**
   * Drops the card of notification [notifId], wherever it is: its group, the buffer of a case whose root is still
   * being resolved, and its browser popup. A notification is resolved by id, with no need to know its case.
   */
  removeNotificationById(notifId: string): void {
    for (const [caseId, pending] of this.pendingByCase) {
      const filtered = pending.filter((x) => x.id !== notifId)
      if (filtered.length > 0) {
        this.pendingByCase.set(caseId, filtered)
      } else {
        this.pendingByCase.delete(caseId)
      }
    }
    this.removeNotification('', notifId)
  }

  removeNotification(caseId: string, notifId: string): void {
    this.browserNotifications.close(notifId)
    const timer = this.dismissTimers.get(notifId)
    if (timer !== undefined) {
      clearTimeout(timer)
      this.dismissTimers.delete(notifId)
    }
    this.groups.update((prev) =>
      prev
        .map((g) =>
          g.caseId === caseId || g.notifications.some((x) => x.id === notifId)
            ? { ...g, notifications: g.notifications.filter((x) => x.id !== notifId) }
            : g
        )
        .filter((g) => g.notifications.length > 0)
    )
  }

  dismissGroup(caseId: string): void {
    const group = this.groups().find((g) => g.caseId === caseId)
    if (group) {
      this.browserNotifications.closeMany(group.notifications.map((n) => n.id))
      for (const n of group.notifications) {
        const timer = this.dismissTimers.get(n.id)
        if (timer !== undefined) {
          clearTimeout(timer)
          this.dismissTimers.delete(n.id)
        }
      }
    }
    this.groups.update((prev) => prev.filter((g) => g.caseId !== caseId))
  }
}
