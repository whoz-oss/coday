import { WorkspaceView } from '../../../services/case-workspace.service'
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  ElementRef,
  input,
  model,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import type { MyProjectItem, ProjectListItem } from '@whoz-oss/agentos-api-client'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { ProjectTreeAction, ProjectTreeComponent } from '../project-tree/project-tree.component'
import { ShellUserMenuComponent } from '../shell-user-menu/shell-user-menu.component'
import { AvatarComponent, BlueprintDirective, SegmentedComponent, SegmentedOption } from '@whoz-oss/design-system'
import { CaseListMode } from '../../../services/case-state.service'
import { LIST_MODE_HINT, LIST_MODE_OPTIONS } from '../list-mode-options'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'
import { NamespaceBadgesComponent } from '../namespace-badges/namespace-badges.component'
import {
  NamespaceSectionAction,
  NamespaceSectionsComponent,
  NamespaceSectionView,
} from '../namespace-sections/namespace-sections.component'
import { NotificationBellComponent } from '../../notification-bell/notification-bell.component'

/** Source of the ids of the expanded filter input, for the aria-controls of its toggle. */
let nextSearchInputId = 0

/**
 * ShellSidebarComponent — desktop sidebar.
 *
 * Presentational component responsible for:
 * - Logo + home navigation
 * - User context menu (delegates to ShellUserMenuComponent)
 * - Namespace picker, or, in "All at once" mode, every namespace as a section listing its cases (expanded) or as a
 *   badge (compact)
 * - Case list (delegates to CaseDrawerComponent)
 *
 * All state and navigation logic stays in CaseShellComponent.
 *
 * Compact mode:
 * - Toggled by the chevron pill on the right border
 * - Reduces width to COMPACT_WIDTH (60px) and shows only case initials badges
 * - State is local to this component (no need to bubble up to the shell)
 */
@Component({
  selector: 'agentos-shell-sidebar',
  imports: [
    CaseDrawerComponent,
    ProjectTreeComponent,
    ShellUserMenuComponent,
    BlueprintDirective,
    AvatarComponent,
    SegmentedComponent,
    NamespaceMenuComponent,
    NamespaceBadgesComponent,
    NamespaceSectionsComponent,
    NotificationBellComponent,
  ],
  templateUrl: './shell-sidebar.component.html',
  styleUrl: './shell-sidebar.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ShellSidebarComponent {
  protected brandHovered = false

  private static readonly COMPACT_WIDTH = 64

  /**
   * Whether the case drawer is in compact (icons-only) mode. A model, so that the shell knows when the sections are not
   * on screen: a search then has no reason to load every namespace.
   */
  readonly isCompact = model(false)
  /**
   * Filter text for the case list — driven by the search input of the top bar. A model, so that the shell knows what is
   * searched: in "All at once" mode a search reaches the namespaces that are not open too, and the shell loads them.
   */
  readonly caseFilter = model('')
  /** Expanded sidebar: whether the filter input is open (it also stays visible while a filter is active). */
  protected readonly searchOpen = signal(false)
  /**
   * The expanded filter input is shown while open or while a filter is active. In "All at once" mode it is always
   * there: the search is the way to reach a case of a namespace that is not open.
   */
  protected readonly searchVisible = computed(() => this.allNamespaces() || this.searchOpen() || !!this.caseFilter())
  /** Id of the expanded filter input, for the aria-controls of its toggle. */
  protected readonly searchInputId = `shell-sidebar-search-${nextSearchInputId++}`

  // Fixed position for the user menu in compact mode
  protected readonly compactMenuTop = signal(0)
  protected readonly compactMenuLeft = signal(0)

  // Compact mode — search overlay (position: fixed, anchored to the right of the rail)
  protected readonly compactSearchOpen = signal(false)
  protected readonly compactSearchTop = signal(0)
  protected readonly compactSearchLeft = signal(0)

  // Compact mode — namespace menu (position: fixed)
  protected readonly compactNsMenuOpen = signal(false)
  protected readonly compactNsMenuTop = signal(0)
  protected readonly compactNsMenuLeft = signal(0)

  private readonly compactSearchInputRef = viewChild<ElementRef<HTMLInputElement>>('compactSearchInput')
  private readonly searchInputRef = viewChild<ElementRef<HTMLInputElement>>('searchInput')

  /** Expanded sidebar: closes (clearing the filter) when the input is visible, opens and focuses it otherwise. */
  protected toggleSearch(): void {
    if (this.searchVisible()) {
      this.closeSearch()
      return
    }
    this.searchOpen.set(true)
    setTimeout(() => this.searchInputRef()?.nativeElement.focus(), 0)
  }

  /** Expanded sidebar: clears the filter and hides the input. */
  protected closeSearch(): void {
    this.caseFilter.set('')
    this.searchOpen.set(false)
  }

  protected onCompactSearchBtnClick(event: MouseEvent): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    this.compactSearchTop.set(rect.top)
    this.compactSearchLeft.set(rect.right + 8)
    this.compactSearchOpen.update((v) => !v)
    if (!this.compactSearchOpen()) return
    setTimeout(() => this.compactSearchInputRef()?.nativeElement.focus(), 0)
  }

  protected onCompactSearchInput(value: string): void {
    this.caseFilter.set(value)
  }

  protected closeCompactSearch(): void {
    this.compactSearchOpen.set(false)
    // Do not reset caseFilter here — the filter stays active until the user clears it.
  }

  protected clearCompactSearch(): void {
    this.caseFilter.set('')
    this.compactSearchOpen.set(false)
  }

  protected onCompactNsBtnClick(event: MouseEvent): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    this.compactNsMenuTop.set(rect.top)
    this.compactNsMenuLeft.set(rect.right + 8)
    this.compactNsMenuOpen.update((v) => !v)
  }

  protected closeCompactNsMenu(): void {
    this.compactNsMenuOpen.set(false)
  }

  protected onCompactNsSelected(ns: NamespaceListItem): void {
    this.compactNsMenuOpen.set(false)
    this.namespaceSelected.emit(ns)
  }

  protected onCompactConfigureNamespace(): void {
    this.compactNsMenuOpen.set(false)
    this.configureNamespaceRequested.emit()
  }

  protected onCompactUserBtnClick(event: MouseEvent): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    // Menu opens upward — anchor to the bottom of the avatar button
    this.compactMenuTop.set(rect.bottom)
    this.compactMenuLeft.set(rect.right + 8)
    this.menuToggled.emit(event)
  }

  protected toggleCompact(): void {
    this.isCompact.update((v) => !v)
  }

  protected nsInitial(name: string | undefined | null): string {
    return (name ?? '?').charAt(0).toUpperCase()
  }

  /**
   * Effective sidebar width:
   * - 0 when sidebar is closed
   * - COMPACT_WIDTH (60px) when in compact mode
   * - sidebarWidth() otherwise
   */
  protected readonly effectiveWidth = computed(() => {
    if (!this.sidebarOpen()) return 0
    return this.isCompact() ? ShellSidebarComponent.COMPACT_WIDTH : this.sidebarWidth()
  })

  // Layout
  readonly sidebarWidth = input.required<number>()
  readonly sidebarOpen = input.required<boolean>()

  // Namespace
  readonly selectedNamespace = input.required<NamespaceListItem | null>()
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly showNsPicker = input.required<boolean>()
  readonly nsMenuOpen = input.required<boolean>()
  /** Whether the current user may open the settings of the selected namespace. */
  readonly canConfigureNamespace = input(false)
  /**
   * "All at once" mode: no namespace picker, every namespace is a section of the case list (a badge when compact).
   * Off: today's picker and single case list.
   */
  readonly allNamespaces = input(false)
  /** The sections of the "All at once" mode, already ordered and built by the shell. */
  readonly sections = input<NamespaceSectionView[]>([])
  /** The namespaces the visibility rule hides, for the "Show N more" line. */
  readonly hiddenNamespaces = input<NamespaceListItem[]>([])
  /** The namespace list is expanded and above the threshold: the line offers "Show less". */
  readonly canShowLessNamespaces = input(false)
  /** Ids of the cases with an unread notification: their title is shown in bold. */
  readonly unreadCaseIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the cases where an agent waits for the user (a question, a confirmation): a yellow marker on their row. */
  readonly waitingCaseIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the namespaces with an unread case: their section name is shown in bold. */
  readonly unreadNamespaceIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the namespaces where an agent waits for the user: a yellow marker on their section header. */
  readonly waitingNamespaceIds = input<ReadonlySet<string>>(new Set<string>())
  /** A search is waiting for the cases of the namespaces it reaches. */
  readonly searching = input(false)

  // Cases
  readonly workspaces = input<Record<string, WorkspaceView>>({})
  readonly cases = input.required<Case[]>()
  readonly activeCaseId = input.required<string | null>()
  /** Whether the compact Mine / All switch is offered (an administrator of a namespace set to SWITCH). */
  readonly canSwitchListMode = input(false)
  /** The caller is an admin of the namespace: a root case offers "Move to…" (#2121). */
  readonly canMoveCases = input(false)
  readonly listMode = input<CaseListMode>('mine')
  /** Disables the New case buttons: the shell already shows the new case composer. */
  readonly newCaseDisabled = input(false)
  /** Whether the New case buttons are offered: not to a caller who reads projects but not the namespace (a guest). */
  readonly canCreateCase = input(true)

  // Projects (#2121): a tree of the projects and their cases above the "Recent" section, in the one-namespace sidebar.
  /** The projects of the active namespace; empty for a guest, who sees no namespace. */
  readonly projects = input<ProjectListItem[]>([])
  /** The cases of each unfolded project, by project id (null while they load). */
  readonly projectCases = input<Readonly<Record<string, Case[] | null>>>({})
  /** The explicit fold / unfold choices of the user on the project nodes, by project id. */
  readonly projectNodeOverrides = input<Readonly<Record<string, boolean>>>({})
  /**
   * The namespace-level cases, listed in the "Recent" section: a list, null while it loads, undefined (the default)
   * for the cases of the place in view, which are the namespace-level ones when no project is in view.
   */
  readonly recentCases = input<Case[] | null | undefined>(undefined)
  /** The project in view, null at namespace level. */
  readonly selectedProjectId = input<string | null>(null)
  /** Whether the group is shown (a namespace member: a guest has no namespace and no list). */
  readonly showProjects = input(false)
  /**
   * Project-only mode: the caller reads projects but not the namespace (a guest). The group has no "Namespace" row and
   * no "New project" action, since neither is theirs.
   */
  readonly projectOnly = input(false)
  /** Projects of the caller in namespaces they do not belong to: the "Shared projects" entries of the namespace menu. */
  readonly sharedProjects = input<MyProjectItem[]>([])
  readonly sharedProjectSelected = output<MyProjectItem>()
  readonly projectAction = output<ProjectTreeAction>()

  /** The cases the "Recent" list draws: the namespace-level ones, or those of the place in view when not given. */
  protected readonly recentList = computed(() => {
    const given = this.recentCases()
    return given === undefined ? this.cases() : given
  })

  /** Tooltip of the New case buttons. In "All at once" mode it says which namespace the case is created in. */
  protected readonly newCaseTitle = computed(() => {
    if (this.newCaseDisabled()) return 'Already on a new case'
    const name = this.selectedNamespace()?.name
    return this.allNamespaces() && name ? `New case in ${name}` : 'New case'
  })

  protected readonly listModeOptions: ReadonlyArray<SegmentedOption<CaseListMode>> = LIST_MODE_OPTIONS
  protected readonly listModeHint = LIST_MODE_HINT

  // User menu
  readonly userInitials = input.required<string>()
  /** Gravatar URL of the user; the initials are shown when null or when the image cannot be loaded. */
  readonly userAvatarUrl = input<string | null>(null)
  readonly userName = input.required<string>()
  readonly menuOpen = input.required<boolean>()
  readonly isAdmin = input.required<boolean>()
  readonly isDark = input.required<boolean>()
  /** False for a light-only variant: the user menu then hides its light/dark entry. */
  readonly canToggleMode = input(true)
  readonly themeVariant = input.required<string>()
  readonly showToolCalls = input.required<boolean>()

  // Outputs
  readonly collapseRequested = output<void>()
  readonly listModeChanged = output<CaseListMode>()
  readonly homeClicked = output<void>()
  readonly namespaceSelected = output<NamespaceListItem>()
  readonly namespaceStarToggled = output<{ id: string; starred: boolean }>()
  /** Every click of a namespace section of the "All at once" mode. */
  readonly sectionAction = output<NamespaceSectionAction>()
  /** The "Show N more" / "Show less" line of the sections was clicked. */
  readonly namespaceListToggled = output<void>()
  readonly nsMenuToggled = output<void>()
  readonly nsMenuClosed = output<Event>()
  readonly configureNamespaceRequested = output<void>()
  readonly caseSelected = output<string>()
  readonly createRequested = output<void>()
  readonly subCaseCreateRequested = output<string>()
  readonly deleteRequested = output<string>()
  readonly killRequested = output<string>()
  readonly moveRequested = output<string>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly renameRequested = output<{ id: string; title: string }>()
  readonly menuToggled = output<MouseEvent>()
  readonly menuClosed = output<Event>()
  readonly navigateTo = output<string>()
  readonly themeToggled = output<void>()
  readonly themeVariantChanged = output<string>()
  readonly toolCallsToggled = output<void>()
}
