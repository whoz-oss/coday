import { WorkspaceView } from '../../../services/case-workspace.service'
import { ChangeDetectionStrategy, Component, computed, input, model, output, signal } from '@angular/core'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import type { MyProjectItem, ProjectListItem } from '@whoz-oss/agentos-api-client'
import {
  AvatarComponent,
  ControlDirective,
  IconButtonDirective,
  MenuDirective,
  MenuItemDirective,
  MenuSeparatorDirective,
  ModalPanelComponent,
  PopoverDirective,
  SearchFieldComponent,
  SegmentedComponent,
  SegmentedOption,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { CaseListMode } from '../../../services/case-state.service'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { NotificationBellComponent } from '../../notification-bell/notification-bell.component'
import { LIST_MODE_HINT, LIST_MODE_OPTIONS } from '../list-mode-options'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'
import {
  NamespaceSectionAction,
  NamespaceSectionsComponent,
  NamespaceSectionView,
} from '../namespace-sections/namespace-sections.component'
import { ProjectTreeAction, ProjectTreeComponent } from '../project-tree/project-tree.component'
import { ShellUserMenuComponent } from '../shell-user-menu/shell-user-menu.component'

/**
 * ShellCaseSwitcherMobileComponent — full-screen modal drawer for mobile, on `ds-modal-panel` (focus in, trapped,
 * restored to the opener; Escape and the backdrop close).
 * Slides in from the left. Two modes:
 *
 * - Menu (default): the namespace picker and the notification bell (the shell's mobile top bar is gone while a case is
 *   open, so the drawer carries them), search, the case list of the selected namespace and the user menu.
 * - All at once (`allNamespaces`): no picker and no footer. The header holds the close button, the search through every
 *   namespace, the bell and the user avatar (with the shared user menu); the body is the collapsible namespace sections
 *   of the desktop sidebar, in their mobile flavour.
 *
 * The case list is the shared [CaseDrawerComponent], the same one the fixed sidebar renders, so
 * both menus show the same order, groups and nested sub-cases by construction.
 */
@Component({
  selector: 'agentos-shell-case-switcher-mobile',
  imports: [
    CaseDrawerComponent,
    ProjectTreeComponent,
    AvatarComponent,
    ControlDirective,
    IconButtonDirective,
    MenuDirective,
    MenuItemDirective,
    MenuSeparatorDirective,
    ModalPanelComponent,
    PopoverDirective,
    SearchFieldComponent,
    SegmentedComponent,
    NamespaceMenuComponent,
    NamespaceSectionsComponent,
    NotificationBellComponent,
    ShellUserMenuComponent,
    SpinnerComponent,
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

  protected readonly listModeOptions: ReadonlyArray<SegmentedOption<CaseListMode>> = LIST_MODE_OPTIONS
  protected readonly listModeHint = LIST_MODE_HINT

  // ── "All at once" mode (the sections of every namespace instead of the picker and one list) ─────────
  readonly allNamespaces = input(false)
  readonly sections = input<NamespaceSectionView[]>([])
  /** Ids of the namespaces with an unread case, loaded or not: their name is shown in bold. */
  readonly unreadNamespaceIds = input<ReadonlySet<string>>(new Set<string>())
  /** The lists of the namespaces a search reaches are still loading. */
  readonly searching = input(false)
  /** The namespaces the visibility rule hides, counted on the "Show N more" line. */
  readonly hiddenNamespaces = input<NamespaceListItem[]>([])
  /** The list is expanded and above the threshold: the line offers "Show less". */
  readonly canShowLess = input(false)
  /** Active theme variant id, for the shared user menu. */
  readonly themeVariant = input('')

  /**
   * What the search box holds. Two-way: in "All at once" the shell needs it to load the lists a search reaches. Bound or
   * not, the Menu mode filters its one list with it as before.
   */
  readonly filterQuery = model('')

  // ── Internal state ────────────────────────────────────────
  protected readonly userMenuOpen = signal(false)

  // ── Outputs ────────────────────────────────────────────
  readonly sectionAction = output<NamespaceSectionAction>()
  readonly namespaceListToggled = output<void>()
  readonly themeVariantChanged = output<string>()
  readonly closed = output<void>()
  readonly listModeChanged = output<CaseListMode>()
  readonly caseSelected = output<string>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly deleteRequested = output<string>()
  readonly killRequested = output<string>()
  readonly moveRequested = output<string>()
  /** The caller is an admin of the namespace: a root case offers "Move to…" (#2121). */
  readonly canMoveCases = input(false)
  // Projects of the active namespace: a tree above the list in menu mode, a group of its section in "All at once" (#2121).
  readonly projects = input<ProjectListItem[]>([])
  /** The cases of each unfolded project, by project id (null while they load). */
  readonly projectCases = input<Readonly<Record<string, Case[] | null>>>({})
  /** The explicit fold / unfold choices of the user on the project nodes, by project id. */
  readonly projectNodeOverrides = input<Readonly<Record<string, boolean>>>({})
  /** The namespace-level cases ("Recent"): a list, null while it loads, undefined for the cases of the place in view. */
  readonly recentCases = input<Case[] | null | undefined>(undefined)
  readonly selectedProjectId = input<string | null>(null)
  readonly showProjects = input(false)
  readonly projectOnly = input(false)
  readonly projectAction = output<ProjectTreeAction>()

  /** The cases the "Recent" list draws. */
  protected readonly recentList = computed(() => {
    const given = this.recentCases()
    return given === undefined ? this.cases() : given
  })
  readonly renameRequested = output<{ id: string; title: string }>()
  readonly navigateTo = output<string>()
  readonly themeToggled = output<void>()
  readonly toolCallsToggled = output<void>()
  readonly namespaceSelected = output<NamespaceListItem>()
  readonly namespaceStarToggled = output<{ id: string; starred: boolean }>()
  /** Projects of the caller in namespaces they do not belong to: the "Shared projects" of the namespace menu. */
  readonly sharedProjects = input<MyProjectItem[]>([])
  readonly sharedProjectSelected = output<MyProjectItem>()
  readonly nsMenuToggled = output<MouseEvent>()
  readonly nsMenuClosed = output<Event>()
  readonly configureNamespaceRequested = output<void>()

  /**
   * Escape in the namespace popover. `nsMenuClosed` is typed `Event` (the backdrop click), and the shell stops its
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

  protected onMenuThemeVariantChange(variant: string): void {
    this.userMenuOpen.set(false)
    this.themeVariantChanged.emit(variant)
  }

  protected onMenuToolCallsToggle(): void {
    this.userMenuOpen.set(false)
    this.toolCallsToggled.emit()
  }
}
