import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  ElementRef,
  HostListener,
  inject,
  input,
  signal,
  viewChild,
} from '@angular/core'
import { Router, RouterLink } from '@angular/router'
import { NotificationItem } from '@whoz-oss/agentos-api-client'
import { ButtonDirective, EmptyStateComponent, IconButtonDirective } from '@whoz-oss/design-system'
import { NotificationInboxStateService } from '../../services/notification-inbox-state.service'
import { groupNotifications, NotificationGroup } from '../../utils/notification-inbox-groups'
import { presentNotification, toNotificationContent } from '../../utils/notification-content'
import { relativeTime } from '../../utils/relative-time'

/** Where the bell sits, which only changes how its button and its panel are anchored. */
export type NotificationBellVariant = 'sidebar' | 'rail' | 'topbar'

/** What an inbox entry says about itself, read from the semantic variables of its type. */
interface NotificationView {
  readonly item: NotificationItem
  /** What the entry says, worded like the Companion and the browser pop-up (see `presentNotification`). */
  readonly title: string
  readonly detail: string | null
  readonly caseTitle: string | null
  readonly when: string
  readonly unread: boolean
  /** The action the entry asked for was done (a question answered, an action approved or denied). */
  readonly resolved: boolean
  /** Where a click leads, null when the entry names no case the user can still open. */
  readonly target: { namespaceId: string; caseId: string } | null
}

/**
 * The notification bell: an icon with the unread count, and the inbox panel it opens.
 *
 * Self-contained, like the companion toggles: it injects its own state, takes no data from its host, and can be dropped
 * into any shell (sidebar, collapsed rail, mobile and settings topbars). The panel is `position: fixed` and clamped to
 * the viewport, so no host `overflow` clips it.
 *
 * An entry is a button: clicking it marks it read and, when it names a case the user can still read, opens it in this
 * very tab (not through the cross-tab navigation of the Companion, which may hand the click to another tab).
 * Entries are grouped by root case: a group header offers "Open case" (the root case) and deletes the loaded entries of
 * the group; each entry has its own delete button, a sibling of the entry button (never nested in it). An entry that
 * names no readable case is shown alone, with no header.
 * The panel is a dialog: Escape and a click outside close it, and focus returns to the bell.
 *
 * The bell is mounted several times at once (the case shell renders the mobile topbar, hidden by CSS on wide screens,
 * and the sidebar). Whether this instance's panel is open is therefore its own state; the shared inbox state only
 * knows that some panel is open, which is what drives the polling. Escape acts on the open instance alone, so the focus
 * returns to the button the user can actually see.
 */
@Component({
  selector: 'agentos-notification-bell',
  imports: [ButtonDirective, EmptyStateComponent, IconButtonDirective, RouterLink],
  templateUrl: './notification-bell.component.html',
  styleUrl: './notification-bell.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NotificationBellComponent {
  private readonly inbox = inject(NotificationInboxStateService)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)

  readonly variant = input<NotificationBellVariant>('sidebar')

  protected readonly unreadCount = this.inbox.unreadCount
  /** Whether the panel of this very instance is open. */
  protected readonly isOpen = signal(false)
  protected readonly loading = this.inbox.loading
  protected readonly hasMore = this.inbox.hasMore

  protected readonly badge = computed(() => {
    const count = this.unreadCount()
    return count > 99 ? '99+' : String(count)
  })

  protected readonly ariaLabel = computed(() => {
    const count = this.unreadCount()
    return count > 0 ? `Notifications, ${count} unread` : 'Notifications'
  })

  protected readonly views = computed<NotificationView[]>(() => this.inbox.items().map((item) => toView(item)))
  protected readonly groups = computed(() => groupNotifications(this.views()))

  protected readonly panelTop = signal(0)
  protected readonly panelLeft = signal(0)

  private readonly button = viewChild<ElementRef<HTMLButtonElement>>('bellButton')
  private readonly panel = viewChild<ElementRef<HTMLElement>>('panel')

  constructor() {
    this.inbox.start()
    // A shell switch must not leave the poll running behind a panel that no longer exists.
    this.destroyRef.onDestroy(() => {
      if (this.isOpen()) this.inbox.setOpen(false)
    })
  }

  protected toggle(event: MouseEvent): void {
    if (this.isOpen()) {
      this.close()
    } else {
      this.place((event.currentTarget as HTMLElement).getBoundingClientRect())
      this.isOpen.set(true)
      this.inbox.setOpen(true)
      // The panel exists once the change detection ran: focus it for keyboard and screen reader users.
      setTimeout(() => this.panel()?.nativeElement.focus(), 0)
    }
  }

  protected close(returnFocus = true): void {
    if (this.isOpen()) {
      this.isOpen.set(false)
      this.inbox.setOpen(false)
      if (returnFocus) this.button()?.nativeElement.focus()
    }
  }

  @HostListener('document:keydown.escape')
  protected onEscape(): void {
    this.close()
  }

  protected select(view: NotificationView): void {
    if (view.unread) this.inbox.markRead(view.item.id)
    if (view.target) {
      this.close(false)
      this.openTarget(view.target)
    }
  }

  protected markAllRead(): void {
    this.inbox.markAllRead()
  }

  /** Opens the root case of a group; marks nothing read. */
  protected openCase(group: NotificationGroup<NotificationView>): void {
    if (!group.target) return
    this.close(false)
    this.openTarget(group.target)
  }

  protected deleteEntry(view: NotificationView): void {
    this.inbox.delete([view.item.id])
  }

  protected deleteGroup(group: NotificationGroup<NotificationView>): void {
    this.inbox.delete(group.entries.map((entry) => entry.item.id))
  }

  protected loadMore(): void {
    this.inbox.loadMore()
  }

  /** The preferences link leaves the page: the panel has no reason to stay open behind it. */
  protected onPreferencesClick(): void {
    this.close(false)
  }

  /** Opens the case in the tab of the click, whatever the other tabs of the browser are doing. */
  private openTarget(target: { namespaceId: string; caseId: string }): void {
    void this.router.navigate(['/home'], { queryParams: { ns: target.namespaceId, case: target.caseId } })
  }

  /** Anchors the panel next to the bell, then keeps it inside the viewport (the rail sits at the left edge). */
  private place(rect: DOMRect): void {
    const margin = 8
    const width = Math.min(360, window.innerWidth - 2 * margin)
    const variant = this.variant()
    const left = variant === 'rail' ? rect.right + margin : variant === 'topbar' ? rect.right - width : rect.left
    this.panelLeft.set(Math.max(margin, Math.min(left, window.innerWidth - width - margin)))
    const top = variant === 'rail' || variant === 'sidebar' ? rect.top : rect.bottom + margin
    this.panelTop.set(Math.max(margin, Math.min(top, window.innerHeight - 160)))
  }
}

function toView(item: NotificationItem): NotificationView {
  const variables = (item.variables ?? {}) as Record<string, unknown>
  const text = (key: string): string | null => {
    const value = variables[key]
    return typeof value === 'string' && value.trim() ? value : null
  }
  const namespaceId = text('namespaceId')
  const caseId = item.entity?.type === 'Case' ? item.entity.id : null
  const { title, detail } = presentNotification(toNotificationContent(item))
  return {
    item,
    title,
    detail,
    caseTitle: text('caseTitle'),
    when: relativeTime(item.createdAt),
    unread: !item.readAt,
    resolved: !!item.resolvedAt,
    target: namespaceId && caseId ? { namespaceId, caseId } : null,
  }
}
