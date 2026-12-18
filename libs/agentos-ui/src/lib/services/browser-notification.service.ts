import { DOCUMENT } from '@angular/common'
import { Injectable, NgZone, inject, signal } from '@angular/core'
import { MatSnackBar } from '@angular/material/snack-bar'
import { CompanionNavigationService } from './companion-navigation.service'
import { presentNotification } from '../utils/notification-content'
import { CompanionNotification } from './companion-state.service'

const STORAGE_KEY = 'agentos.notifications.enabled'

/**
 * Browser pop-ups for the in-app notifications, through the standard Web Notifications API (`window.Notification`).
 *
 * A pop-up is a presentation surface of the in-app notification, nothing more. The "Alerts on this device" toggle this
 * service keeps is a device-local mute of pop-ups only: it never affects the inbox, the unread count or the Companion,
 * and it is not a notification channel (no per-type preference, nothing stored on the server). It is not Web Push
 * either: a pop-up is shown by an open tab only, and the browser and the OS own its sound (the app plays no beep).
 *
 * Used by `CompanionStateService` when the Companion PiP window is closed (`!companionPip.isOpen()`):
 * - Persists the user's on/off choice in `localStorage` (this device, this browser).
 * - If browser permission is already `'granted'` and the user hasn't explicitly disabled it,
 *   defaults to enabled (`true`).
 * - Skips the pop-up while the tab is visible and focused (the user already sees the inbox); shows it when the tab is
 *   hidden, the window is behind another app, or minimized.
 * - Clicking a notification navigates to and focuses the tab owning the root case via
 *   `CompanionNavigationService`.
 * - Tracks active `Notification` instances by notification id so they are automatically closed
 *   when the notification is resolved or its card dismissed in the UI.
 */
@Injectable({ providedIn: 'root' })
export class BrowserNotificationService {
  private readonly zone = inject(NgZone)
  private readonly snackBar = inject(MatSnackBar)
  private readonly companionNav = inject(CompanionNavigationService)
  private readonly document = inject(DOCUMENT)

  private readonly activeNotifications = new Map<string, Notification>()

  /** Whether OS browser notifications are currently enabled. */
  readonly enabled = signal<boolean>(this.readInitialState())

  isSupported(): boolean {
    return typeof window !== 'undefined' && 'Notification' in window
  }

  /**
   * Toggle browser notifications on/off.
   * Must be called from a user gesture (click handler) so `Notification.requestPermission()`
   * is allowed by the browser.
   */
  async toggle(): Promise<void> {
    if (!this.isSupported()) {
      this.snackBar.open('Browser alerts are not supported in this environment.', 'Dismiss', { duration: 4000 })
      return
    }

    if (this.enabled()) {
      this.enabled.set(false)
      this.writeStorage(false)
      this.closeAll()
      return
    }

    let permission = Notification.permission
    if (permission === 'default') {
      try {
        permission = await Notification.requestPermission()
      } catch (err) {
        console.warn('[BrowserNotification] permission request failed', err)
        return
      }
    }

    if (permission !== 'granted') {
      this.enabled.set(false)
      this.writeStorage(false)
      this.snackBar.open(
        'Browser alerts are blocked for this site. Allow notifications in your browser settings. Your notifications stay in the inbox.',
        'Dismiss',
        { duration: 5000 }
      )
      return
    }

    this.enabled.set(true)
    this.writeStorage(true)
  }

  /**
   * Show a native browser notification for `n` under `caseTitle` (grouped under `rootCaseId`).
   */
  notify(rootCaseId: string, namespaceId: string, caseTitle: string, n: CompanionNotification): void {
    if (!this.isSupported() || !this.enabled() || Notification.permission !== 'granted') return

    // Nothing is stored for a skipped alert, so a later notify() for the same id is not blocked by the check below
    if (this.isUserLookingAtApp()) return

    // Avoid duplicate notifications for the same notification id
    if (this.activeNotifications.has(n.id)) return

    const { title, detail } = presentNotification(n)
    const body = detail ? `${title}\n${detail}` : title
    try {
      const notification = new Notification(caseTitle, {
        body,
        // The id of the in-app notification: copies shown by several tabs of this browser collapse into one.
        tag: n.id,
        requireInteraction: n.blocking,
      })

      this.activeNotifications.set(n.id, notification)

      notification.onclick = () => {
        this.zone.run(() => {
          notification.close()
          this.activeNotifications.delete(n.id)
          this.companionNav.navigateTo(namespaceId, rootCaseId)
        })
      }

      notification.onclose = () => {
        this.activeNotifications.delete(n.id)
      }
    } catch (err) {
      console.warn('[BrowserNotification] failed to display notification', err)
    }
  }

  /**
   * Close a specific browser notification if it is still displayed (e.g. when answered or dismissed).
   */
  close(notifId: string): void {
    const existing = this.activeNotifications.get(notifId)
    if (existing) {
      this.activeNotifications.delete(notifId)
      try {
        existing.close()
      } catch {
        // Ignore close errors
      }
    }
  }

  /**
   * Close all active browser notifications for a given list of notification ids.
   */
  closeMany(notifIds: Iterable<string>): void {
    for (const id of notifIds) {
      this.close(id)
    }
  }

  /** The user is looking at Coday: the inbox already shows the notification, an OS pop-up would only interrupt. */
  private isUserLookingAtApp(): boolean {
    return this.document.visibilityState === 'visible' && this.document.hasFocus()
  }

  private closeAll(): void {
    for (const [id, notif] of this.activeNotifications) {
      this.activeNotifications.delete(id)
      try {
        notif.close()
      } catch {
        // Ignore
      }
    }
  }

  private readInitialState(): boolean {
    if (!this.isSupported()) return false
    if (Notification.permission !== 'granted') return false
    try {
      const stored = localStorage.getItem(STORAGE_KEY)
      // If permission was already granted and user never explicitly turned it off, default to true
      return stored === null ? true : stored === 'true'
    } catch {
      return true
    }
  }

  private writeStorage(value: boolean): void {
    try {
      localStorage.setItem(STORAGE_KEY, String(value))
    } catch {
      // Ignore storage errors (private mode / quota)
    }
  }
}
