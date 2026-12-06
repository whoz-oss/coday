import { DestroyRef, inject, Injectable, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { NotificationItem, NotificationsService } from '@whoz-oss/agentos-api-client'
import { merge, Subscription, timer } from 'rxjs'
import { GlobalStreamService } from './global-stream.service'

/** Entries asked for at a time. */
export const NOTIFICATION_PAGE_SIZE = 20

/**
 * How often the open inbox refetches. The persisted inbox is the record and the stream is only a wake-up hint, so a
 * client connected to another server instance still sees a new entry: bounded polling, only while the inbox is open.
 */
export const NOTIFICATION_POLL_INTERVAL_MS = 60_000

/**
 * State of the notification bell and its inbox panel.
 *
 * The unread count is fetched when the bell starts, when the global stream (re)connects, and when it signals a new or
 * a changed notification; a signal also reloads the list when the panel is open. The stream carries no content:
 * everything shown comes from the inbox endpoints. Errors are logged, never thrown at the view: a bell that fails shows what it had.
 */
@Injectable({ providedIn: 'root' })
export class NotificationInboxStateService {
  private readonly api = inject(NotificationsService)
  private readonly globalStream = inject(GlobalStreamService)
  private readonly destroyRef = inject(DestroyRef)

  readonly unreadCount = signal(0)
  readonly items = signal<NotificationItem[]>([])
  readonly hasMore = signal(false)
  readonly loading = signal(false)
  readonly open = signal(false)

  private started = false
  private polling: Subscription | null = null

  /** Idempotent: every bell of the page calls it, the first one wires the refreshes. */
  start(): void {
    if (this.started) return
    this.started = true

    this.refreshCount()
    merge(this.globalStream.connected$, this.globalStream.notificationSignals$, this.globalStream.notificationUpdates$)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe(() => this.refresh())
  }

  /** Opens or closes the panel. Opening loads the first page; the poll runs only while it is open. */
  setOpen(open: boolean): void {
    if (this.open() === open) return
    this.open.set(open)
    this.polling?.unsubscribe()
    this.polling = null

    if (open) {
      this.reload()
      this.polling = timer(NOTIFICATION_POLL_INTERVAL_MS, NOTIFICATION_POLL_INTERVAL_MS).subscribe(() => this.refresh())
    }
  }

  /** First page again, with the count it carries. */
  reload(): void {
    this.loading.set(true)
    this.api.getNotificationInbox(0, NOTIFICATION_PAGE_SIZE).subscribe({
      next: (page) => {
        this.items.set(page.items)
        this.hasMore.set(page.hasMore)
        this.unreadCount.set(page.unreadCount)
        this.loading.set(false)
      },
      error: (error: unknown) => {
        console.warn('[NotificationInbox] could not load the inbox', error)
        this.loading.set(false)
      },
    })
  }

  loadMore(): void {
    if (this.loading() || !this.hasMore()) return
    this.loading.set(true)
    this.api.getNotificationInbox(this.items().length, NOTIFICATION_PAGE_SIZE).subscribe({
      next: (page) => {
        const known = new Set(this.items().map((item) => item.id))
        this.items.update((items) => [...items, ...page.items.filter((item) => !known.has(item.id))])
        this.hasMore.set(page.hasMore)
        this.unreadCount.set(page.unreadCount)
        this.loading.set(false)
      },
      error: (error: unknown) => {
        console.warn('[NotificationInbox] could not load more', error)
        this.loading.set(false)
      },
    })
  }

  /** Marks one entry read at once; puts the server's truth back if it refuses. */
  markRead(id: string): void {
    const target = this.items().find((item) => item.id === id)
    if (target && !target.readAt) {
      this.items.update((items) =>
        items.map((item) => (item.id === id ? { ...item, readAt: new Date().toISOString() } : item))
      )
      this.unreadCount.update((count) => Math.max(0, count - 1))
    }
    this.api.markNotificationRead(id).subscribe({
      error: (error: unknown) => {
        console.warn('[NotificationInbox] could not mark as read', error)
        this.refresh()
      },
    })
  }

  markAllRead(): void {
    const now = new Date().toISOString()
    this.items.update((items) => items.map((item) => (item.readAt ? item : { ...item, readAt: now })))
    this.unreadCount.set(0)
    this.api.markAllNotificationsRead().subscribe({
      error: (error: unknown) => {
        console.warn('[NotificationInbox] could not mark everything as read', error)
        this.refresh()
      },
    })
  }

  /**
   * Removes entries from the list at once, lowering the count by the unread ones, then tells the server; refreshes to
   * the server's truth if it refuses. The paging offset stays aligned: the server no longer counts what it deleted.
   */
  delete(ids: readonly string[]): void {
    if (ids.length === 0) return
    const removed = new Set(ids)
    const unreadRemoved = this.items().filter((item) => removed.has(item.id) && !item.readAt).length
    this.items.update((items) => items.filter((item) => !removed.has(item.id)))
    this.unreadCount.update((count) => Math.max(0, count - unreadRemoved))
    this.api.deleteNotifications({ ids: [...ids] }).subscribe({
      error: (error: unknown) => {
        console.warn('[NotificationInbox] could not delete', error)
        this.refresh()
      },
    })
  }

  /** The count, and the first page too while the panel is open. */
  private refresh(): void {
    if (this.open()) {
      this.reload()
    } else {
      this.refreshCount()
    }
  }

  private refreshCount(): void {
    this.api.getNotificationUnreadCount().subscribe({
      next: ({ count }) => this.unreadCount.set(count),
      error: (error: unknown) => console.warn('[NotificationInbox] could not read the unread count', error),
    })
  }
}
