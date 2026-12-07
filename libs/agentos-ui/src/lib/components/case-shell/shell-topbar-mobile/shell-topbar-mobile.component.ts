import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'
import { NotificationBellComponent } from '../../notification-bell/notification-bell.component'
import { SHARED_WITH_ME_LABEL } from '../../../services/shared-with-me'

/**
 * ShellTopbarMobileComponent — mobile top bar.
 *
 *
 */
@Component({
  selector: 'agentos-shell-topbar-mobile',
  imports: [NamespaceMenuComponent, NotificationBellComponent],
  templateUrl: './shell-topbar-mobile.component.html',
  styleUrl: './shell-topbar-mobile.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ShellTopbarMobileComponent {
  // ── Namespace ────────────────────────────────────────────
  readonly selectedNamespace = input.required<NamespaceListItem | null>()
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly nsMenuOpen = input.required<boolean>()
  /** Whether the current user may open the settings of the selected namespace. */
  readonly canConfigureNamespace = input(false)
  /** Whether the "Shared with me" view is the open one: the picker then shows it instead of a namespace. */
  readonly sharedView = input(false)
  protected readonly sharedLabel = SHARED_WITH_ME_LABEL

  // ── Cases ────────────────────────────────────────────────
  /** Disables the New case button: the shell already shows the new case composer. */
  readonly newCaseDisabled = input(false)

  // ── Outputs ──────────────────────────────────────────────
  /** Ouvre/ferme le drawer mobile (liste des cases) */
  readonly drawerToggled = output<void>()
  readonly createRequested = output<void>()
  readonly namespaceSelected = output<NamespaceListItem>()
  readonly namespaceStarToggled = output<{ id: string; starred: boolean }>()
  readonly sharedSelected = output<void>()
  readonly nsMenuToggled = output<MouseEvent>()
  readonly nsMenuClosed = output<Event>()
  readonly configureNamespaceRequested = output<void>()

  /**
   * Escape in the menu filter. `nsMenuClosed` is typed `Event` (the backdrop click), and the shell stops its
   * propagation, which is harmless on a synthetic one.
   */
  protected closeMenu(): void {
    this.nsMenuClosed.emit(new Event('close'))
  }
}
