import { WorkspaceView } from '../../../services/case-workspace.service'
import { ChangeDetectionStrategy, Component, input, output, signal } from '@angular/core'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { AvatarComponent, SegmentedComponent, SegmentedOption } from '@whoz-oss/design-system'
import { CaseListMode } from '../../../services/case-state.service'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { NotificationBellComponent } from '../../notification-bell/notification-bell.component'
import { LIST_MODE_HINT, LIST_MODE_OPTIONS } from '../list-mode-options'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'

/**
 * ShellCaseSwitcherMobileComponent — full-screen overlay drawer for mobile.
 * Slides in from the left. Contains the namespace picker and the notification bell (the shell's mobile top bar is gone
 * while a case is open, so the drawer carries them), search, the case list and the user menu.
 *
 * The case list is the shared [CaseDrawerComponent], the same one the fixed sidebar renders, so
 * both menus show the same order, groups and nested sub-cases by construction.
 */
@Component({
  selector: 'agentos-shell-case-switcher-mobile',
  imports: [
    CaseDrawerComponent,
    AvatarComponent,
    SegmentedComponent,
    NamespaceMenuComponent,
    NotificationBellComponent,
  ],
  templateUrl: './shell-case-switcher-mobile.component.html',
  styleUrl: './shell-case-switcher-mobile.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ShellCaseSwitcherMobileComponent {
  // ── Inputs ────────────────────────────────────────────
  readonly open = input.required<boolean>()
  readonly workspaces = input<Record<string, WorkspaceView>>({})
  readonly subCaseCreateRequested = output<string>()
  readonly cases = input.required<(Case & { starred?: boolean })[]>()
  readonly activeCaseId = input.required<string | null>()
  readonly userInitials = input.required<string>()
  /** Gravatar URL of the user; the initials are shown when null or when the image cannot be loaded. */
  readonly userAvatarUrl = input<string | null>(null)
  readonly userName = input.required<string>()
  readonly isAdmin = input.required<boolean>()
  readonly isDark = input.required<boolean>()
  /** False for a light-only variant: the light/dark entry is then hidden. */
  readonly canToggleMode = input(true)
  readonly showToolCalls = input.required<boolean>()
  /** Whether the compact Mine / All switch is offered (an administrator of a namespace set to SWITCH). */
  readonly canSwitchListMode = input(false)
  readonly listMode = input<CaseListMode>('mine')
  /** Ids of the cases with an unread notification: their title is shown in bold. */
  readonly unreadCaseIds = input<ReadonlySet<string>>(new Set<string>())

  // ── Namespace picker (same inputs and outputs as the mobile top bar) ──────────────
  readonly selectedNamespace = input<NamespaceListItem | null>(null)
  readonly namespaces = input<NamespaceListItem[]>([])
  readonly nsMenuOpen = input(false)
  /** Whether the current user may open the settings of the selected namespace. */
  readonly canConfigureNamespace = input(false)

  protected readonly listModeOptions: ReadonlyArray<SegmentedOption<CaseListMode>> = LIST_MODE_OPTIONS
  protected readonly listModeHint = LIST_MODE_HINT

  // ── Internal state ────────────────────────────────────────
  protected readonly filterQuery = signal('')
  protected readonly userMenuOpen = signal(false)

  // ── Outputs ────────────────────────────────────────────
  readonly closed = output<void>()
  readonly listModeChanged = output<CaseListMode>()
  readonly caseSelected = output<string>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly deleteRequested = output<string>()
  readonly killRequested = output<string>()
  readonly renameRequested = output<{ id: string; title: string }>()
  readonly navigateTo = output<string>()
  readonly themeToggled = output<void>()
  readonly toolCallsToggled = output<void>()
  readonly namespaceSelected = output<NamespaceListItem>()
  readonly namespaceStarToggled = output<{ id: string; starred: boolean }>()
  readonly nsMenuToggled = output<MouseEvent>()
  readonly nsMenuClosed = output<Event>()
  readonly configureNamespaceRequested = output<void>()

  /**
   * Escape in the menu filter. `nsMenuClosed` is typed `Event` (the backdrop click), and the shell stops its
   * propagation, which is harmless on a synthetic one.
   */
  protected closeNsMenu(): void {
    this.nsMenuClosed.emit(new Event('close'))
  }

  // ── Handlers ────────────────────────────────────────────
  protected onMenuNavigate(path: string): void {
    this.userMenuOpen.set(false)
    this.closed.emit()
    this.navigateTo.emit(path)
  }

  protected onMenuThemeToggle(): void {
    this.userMenuOpen.set(false)
    this.themeToggled.emit()
  }

  protected onMenuToolCallsToggle(): void {
    this.userMenuOpen.set(false)
    this.toolCallsToggled.emit()
  }
}
