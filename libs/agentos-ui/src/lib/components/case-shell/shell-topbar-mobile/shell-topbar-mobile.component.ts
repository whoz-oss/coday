import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { IconButtonDirective, PopoverDirective } from '@whoz-oss/design-system'
import type { MyProjectItem } from '@whoz-oss/agentos-api-client'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'
import { NotificationBellComponent } from '../../notification-bell/notification-bell.component'
import { namespaceInitials } from '../namespace-sections/namespace-order'

/**
 * ShellTopbarMobileComponent — mobile top bar, shown while no case is open.
 *
 * Two modes. Menu (default): hamburger, logo, namespace picker (with its gear), bell, +. All at once
 * (`allNamespaces`): the drawer lists every namespace, so there is no picker: the hamburger (with an unread dot), the
 * active namespace as a label that opens the drawer, bell, +.
 */
@Component({
  selector: 'agentos-shell-topbar-mobile',
  imports: [IconButtonDirective, NamespaceMenuComponent, NotificationBellComponent, PopoverDirective],
  templateUrl: './shell-topbar-mobile.component.html',
  styleUrl: './shell-topbar-mobile.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ShellTopbarMobileComponent {
  // ── Namespace ────────────────────────────────────────────
  readonly selectedNamespace = input.required<NamespaceListItem | null>()
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly nsMenuOpen = input.required<boolean>()
  /** Projects of the caller in namespaces they do not belong to: the "Shared projects" of the namespace menu. */
  readonly sharedProjects = input<MyProjectItem[]>([])
  readonly sharedProjectSelected = output<MyProjectItem>()

  // ── "All at once" mode ────────────────────────────────────────
  /** The drawer lists every namespace: the picker gives way to the label of the active namespace. */
  readonly allNamespaces = input(false)
  /** A notification is unread: the hamburger carries a dot ("All at once" only, the bell is not the only hint). */
  readonly navUnread = input(false)

  // ── Cases ────────────────────────────────────────────────
  /** Disables the New case button: the shell already shows the new case composer. */
  readonly newCaseDisabled = input(false)
  /** Whether the New case button is offered: not to a caller who reads projects but not the namespace (a guest). */
  readonly canCreateCase = input(true)
  /** The caller reads projects but not the namespace (a guest): the namespace has no settings to offer them. */
  readonly projectOnly = input(false)

  // ── Outputs ──────────────────────────────────────────────
  /** Ouvre/ferme le drawer mobile (liste des cases) */
  readonly drawerToggled = output<void>()
  readonly createRequested = output<void>()
  readonly namespaceSelected = output<NamespaceListItem>()
  readonly namespaceStarToggled = output<{ id: string; starred: boolean }>()
  readonly nsMenuToggled = output<MouseEvent>()
  readonly nsMenuClosed = output<Event>()
  readonly configureNamespaceRequested = output<void>()

  /**
   * Escape in the namespace popover. `nsMenuClosed` is typed `Event` (the backdrop click), and the shell stops its
   * propagation, which is harmless on a synthetic one.
   */
  protected closeMenu(): void {
    this.nsMenuClosed.emit(new Event('close'))
  }

  protected initials(name: string | null | undefined): string {
    return namespaceInitials(name)
  }
}
