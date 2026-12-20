import { computed, DestroyRef, inject, Injectable, Injector, Signal, signal } from '@angular/core'
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop'
import { NotificationItem, NotificationsService } from '@whoz-oss/agentos-api-client'
import { finalize, forkJoin, merge, skip } from 'rxjs'
import { GlobalStreamService } from './global-stream.service'
import { NotificationInboxStateService } from './notification-inbox-state.service'

/**
 * Entries asked for: the most the server gives in a page. The inbox lists the unread ones first, so they are in this
 * page unless the user has more than this many unread notifications, in which case the oldest ones are not seen.
 */
export const UNREAD_SCAN_LIMIT = 100

/** One unread notification that names a case the caller can still read. */
export interface UnreadCaseEntry {
  readonly notificationId: string
  readonly caseId: string
  /** From the semantic variables of the notification; null when it carries none. */
  readonly namespaceId: string | null
  /** The agent waits for the user: a question or a confirmation that is not answered yet. */
  readonly waiting: boolean
}

/** The notification types that mean an agent waits for the user. */
const WAITING_TYPE_IDS: readonly string[] = ['agent.question', 'agent.confirmation_required']

/** The unread notifications of [items] that name a case the caller can still read (the others have no entity). */
export function unreadCaseEntries(items: readonly NotificationItem[]): UnreadCaseEntry[] {
  const entries: UnreadCaseEntry[] = []
  for (const item of items) {
    const entity = item.entity
    if (item.readAt || !entity || entity.type !== 'Case' || !entity.id) continue
    const variables = (item.variables ?? {}) as Record<string, unknown>
    const namespaceId = variables['namespaceId']
    entries.push({
      notificationId: item.id,
      caseId: entity.id,
      namespaceId: typeof namespaceId === 'string' && namespaceId ? namespaceId : null,
      // A question stops waiting once it is answered: the server then sets resolvedAt.
      waiting: WAITING_TYPE_IDS.includes(item.typeId) && !item.resolvedAt,
    })
  }
  return entries
}

/**
 * UnreadCasesStateService — which cases have something the user has not seen, read from their unread notifications.
 *
 * A case is unread while one of its notifications is (a question, a finished run, an error, a mention…): the sidebar
 * shows its title in bold. The notification carries the namespace too, so a namespace that is not open can show it as
 * well. The inbox is the record; the global stream only says when to look again, like for the bell: this service reads
 * the first page of the inbox again on each hint, and when the unread count of the bell moves (the user read an entry
 * in the panel).
 *
 * Reading a case is done by [markCaseRead], which marks its unread notifications read.
 */
@Injectable({ providedIn: 'root' })
export class UnreadCasesStateService {
  private readonly api = inject(NotificationsService)
  private readonly inbox = inject(NotificationInboxStateService)
  private readonly globalStream = inject(GlobalStreamService)
  private readonly destroyRef = inject(DestroyRef)
  private readonly injector = inject(Injector)

  private readonly entries = signal<readonly UnreadCaseEntry[]>([])

  /** Ids of the cases with an unread notification. */
  readonly unreadCaseIds: Signal<ReadonlySet<string>> = computed(
    () => new Set(this.entries().map((entry) => entry.caseId))
  )

  /** Ids of the namespaces that have such a case, whether their cases are loaded or not. */
  readonly unreadNamespaceIds: Signal<ReadonlySet<string>> = computed(
    () => new Set(this.entries().flatMap((entry) => (entry.namespaceId ? [entry.namespaceId] : [])))
  )

  /**
   * Ids of the cases where an agent waits for the user: an unread question or confirmation, not answered yet. Opening the
   * case reads its notifications, so it stops being listed here then, answered or not.
   */
  readonly waitingCaseIds: Signal<ReadonlySet<string>> = computed(
    () => new Set(this.entries().flatMap((entry) => (entry.waiting ? [entry.caseId] : [])))
  )

  /** Ids of the namespaces where an agent waits for the user in one of their cases, whether it is loaded or not. */
  readonly waitingNamespaceIds: Signal<ReadonlySet<string>> = computed(
    () => new Set(this.entries().flatMap((entry) => (entry.waiting && entry.namespaceId ? [entry.namespaceId] : [])))
  )

  private started = false
  private inFlight = false
  private refreshPending = false

  /** Idempotent: the first caller loads the unread notifications and wires the refreshes. */
  start(): void {
    if (this.started) return
    this.started = true

    this.inbox.start()
    this.refresh()
    merge(this.globalStream.connected$, this.globalStream.notificationSignals$, this.globalStream.notificationUpdates$)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe(() => this.refresh())
    // The bell marks entries read through the inbox state, which moves its count: what was read there is read here.
    toObservable(this.inbox.unreadCount, { injector: this.injector })
      .pipe(skip(1), takeUntilDestroyed(this.destroyRef))
      .subscribe(() => this.refresh())
  }

  /**
   * Marks the unread notifications of a case read: the user has seen it. The case stops being unread at once, and the
   * bell is brought up to date once the server has answered. A refusal is only logged: the next hint of the stream
   * reads the truth again, so a server that keeps refusing is not asked in a loop.
   */
  markCaseRead(caseId: string): void {
    const read = this.entries().filter((entry) => entry.caseId === caseId)
    if (read.length === 0) return
    this.entries.update((entries) => entries.filter((entry) => entry.caseId !== caseId))
    forkJoin(read.map((entry) => this.api.markNotificationRead(entry.notificationId)))
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => this.inbox.refresh(),
        error: (error: unknown) => console.warn('[UnreadCases] could not mark the case as read', error),
      })
  }

  /** One request at a time; the hints that come meanwhile make one more, so the last word is never lost. */
  private refresh(): void {
    if (this.inFlight) {
      this.refreshPending = true
      return
    }
    this.inFlight = true
    this.api
      .getNotificationInbox(0, UNREAD_SCAN_LIMIT)
      .pipe(
        finalize(() => {
          this.inFlight = false
          if (this.refreshPending) {
            this.refreshPending = false
            this.refresh()
          }
        }),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe({
        next: (page) => this.entries.set(unreadCaseEntries(page.items)),
        error: (error: unknown) => console.warn('[UnreadCases] could not read the unread notifications', error),
      })
  }
}
