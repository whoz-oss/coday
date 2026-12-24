import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { MenuItemDirective } from '@whoz-oss/design-system'
import { BrowserNotificationService } from '../../services/browser-notification.service'
import { CompanionPipService } from '../../services/companion-pip.service'

/**
 * Self-contained "Alerts on this device" and "Companion" toggle menu items — injects its own
 * services, no inputs or outputs, so it can be dropped into any host menu template.
 *
 * Both are choices of this device only. "Alerts on this device" mutes the browser pop-ups, nothing else: the
 * notifications stay in the inbox and in the Companion, and which ones exist is chosen in the notification preferences.
 *
 * Rendered inside ShellUserMenuComponent, which is shared across the desktop sidebar
 * (expanded + compact rail), the topbar, and the mobile menu. Its items are `dsMenuItem`s, found by the enclosing
 * dsMenu through the DOM.
 */
@Component({
  selector: 'agentos-companion-device-toggles',
  templateUrl: './companion-device-toggles.component.html',
  styleUrl: './companion-device-toggles.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [MenuItemDirective],
})
export class CompanionDeviceTogglesComponent {
  protected readonly browserNotifications = inject(BrowserNotificationService)
  protected readonly companionPip = inject(CompanionPipService)

  // Static per session — browser API support doesn't change at runtime.
  protected readonly notificationsSupported = this.browserNotifications.isSupported()
  protected readonly companionSupported = this.companionPip.isSupported()

  /**
   * Whether this component will render anything at all — read by host templates (via a
   * `#ref` template variable) to conditionally show their own separator, so a browser
   * without either API doesn't leave a dangling empty divider.
   */
  readonly hasAnyItem = this.notificationsSupported || this.companionSupported
}
