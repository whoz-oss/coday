import { CaseWorkspaceService } from '../../services/case-workspace.service'
import { CaseWorkspaceComponent } from '../case-workspace/case-workspace.component'
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  signal,
  untracked,
} from '@angular/core'
import { takeUntilDestroyed, toObservable, toSignal } from '@angular/core/rxjs-interop'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AdminCaseListing,
  Case,
  NamespaceControllerService,
  NamespaceListItem,
  NamespaceListItemRoleEnum,
} from '@whoz-oss/agentos-api-client'
import type { CaseWithProject, MyProjectItem, ProjectListItem } from '@whoz-oss/agentos-api-client'
import { catchError, debounceTime, filter, map, merge, of, pairwise, skip } from 'rxjs'
import { CaseChatComponent } from '../case-chat/case-chat.component'
import { CaseHomeComponent } from '../case-home/case-home.component'
import { ContinueCaseDialogComponent } from '../continue-case-dialog/continue-case-dialog.component'
import { NewProjectDialogComponent } from '../new-project-dialog/new-project-dialog.component'
import { DeleteProjectDialogComponent } from '../delete-project-dialog/delete-project-dialog.component'
import { MoveCaseDialogComponent } from '../move-case-dialog/move-case-dialog.component'
import type { ProjectMenuKey } from '../project-menu/project-menu'
import { copyText } from '../../services/clipboard.utils'
import type { PlaceCaseAction, ProjectTreeAction } from './project-tree/project-tree.component'
import { isProjectExpanded, readStoredProjectNodes, storeProjectNodes } from './project-tree/project-order'
import { continueTargets } from '../continue-case-dialog/continue-case-targets'
import { compareNamespaceNames, visibleNamespaces, NamespaceVisibility } from './namespace-visibility'
import { THEME_PORT } from '../../services/theme.service'
import { UserStateService } from '../../services/user-state.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { CaseListMode, CaseStateService } from '../../services/case-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { ExchangeStateService } from '../../services/exchange-state.service'
import { GlobalStreamService } from '../../services/global-stream.service'
import { NotificationInboxStateService } from '../../services/notification-inbox-state.service'
import { ShellContextService } from '../../services/shell-context.service'
import { NamespaceStateService } from '@whoz-oss/agentos-dataflow'
import {
  AvatarComponent,
  IconButtonDirective,
  isThemeVariant,
  prefersDarkScheme,
  resolveEffectiveMode,
  supportsModeSwitch,
  ThemeMode,
} from '@whoz-oss/design-system'
import { NamespaceSectionsStateService } from '../../services/namespace-sections-state.service'
import { CasePlace, placeKey, ProjectCasesStateService } from '../../services/project-cases-state.service'
import { ProjectPanelRequestService } from '../../services/project-panel-request.service'
import { NamespaceVisibilityStateService } from '../../services/namespace-visibility-state.service'
import { UnreadCasesStateService } from '../../services/unread-cases-state.service'
import { NamespaceSectionAction, NamespaceSectionView } from './namespace-sections/namespace-sections.component'
import { buildNamespaceGroups } from './namespace-sections/namespace-order'
import {
  caseListingFor,
  forcedListModeFor,
  isSectionExpanded,
  searchQueryOf,
} from './namespace-sections/namespace-sections'
import { ShellSidebarComponent } from './shell-sidebar/shell-sidebar.component'
import { ShellUserMenuComponent } from './shell-user-menu/shell-user-menu.component'
import { ShellTopbarMobileComponent } from './shell-topbar-mobile/shell-topbar-mobile.component'
import { ShellCaseSwitcherMobileComponent } from './shell-case-switcher-mobile/shell-case-switcher-mobile.component'

/**
 * CaseShellComponent — smart layout orchestrator for the case section.
 *
 * Responsibilities (after refactor):
 * - Owns data: case list, namespace list, query params
 * - Owns routing: namespace switching, case selection, navigation
 * - Owns UI state: sidebar width, menus open/closed, theme, tool calls
 * - Delegates rendering to ShellSidebarComponent, ShellTopbarMobileComponent,
 *   ShellCaseSwitcherMobileComponent
 *
 * Active namespace and case are read from query params:
 *   ?ns=<namespaceId>   → active namespace
 *   ?case=<caseId>      → active case (renders CaseChatComponent when present)
 *
 * When no ?ns is present, auto-selects the first available namespace.
 */
@Component({
  selector: 'agentos-case-shell',
  imports: [
    AvatarComponent,
    CaseWorkspaceComponent,
    CaseChatComponent,
    CaseHomeComponent,
    ContinueCaseDialogComponent,
    IconButtonDirective,
    NewProjectDialogComponent,
    DeleteProjectDialogComponent,
    MoveCaseDialogComponent,
    ShellSidebarComponent,
    ShellTopbarMobileComponent,
    ShellCaseSwitcherMobileComponent,
    ShellUserMenuComponent,
  ],
  // One instance per shell: it holds the case lists of the sidebar sections, and follows the shell's lifetime.
  providers: [NamespaceSectionsStateService, ProjectCasesStateService],
  templateUrl: './case-shell.component.html',
  styleUrl: './case-shell.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CaseShellComponent {
  private readonly router = inject(Router)
  private readonly route = inject(ActivatedRoute)
  private readonly namespaceController = inject(NamespaceControllerService)
  private readonly themePort = inject(THEME_PORT)
  private readonly preferences = inject(USER_PREFERENCES_PORT)
  private readonly userState = inject(UserStateService)
  private readonly caseState = inject(CaseStateService)
  protected readonly projectState = inject(ProjectStateService)
  private readonly exchangeState = inject(ExchangeStateService)
  private readonly globalStream = inject(GlobalStreamService)
  protected readonly workspaceService = inject(CaseWorkspaceService)
  private readonly namespaceState = inject(NamespaceStateService)
  private readonly shellContext = inject(ShellContextService)
  private readonly notificationInbox = inject(NotificationInboxStateService)
  private readonly sectionsState = inject(NamespaceSectionsStateService)
  private readonly projectCasesState = inject(ProjectCasesStateService)
  private readonly projectPanelRequest = inject(ProjectPanelRequestService)
  private readonly unreadCases = inject(UnreadCasesStateService)
  private readonly namespaceVisibility = inject(NamespaceVisibilityStateService)
  private readonly destroyRef = inject(DestroyRef)

  // ---------------------------------------------------------------------------
  // User
  // ---------------------------------------------------------------------------

  protected readonly isAdmin = computed(() => this.userState.currentUser()?.isAdmin === true)

  protected readonly userInitials = computed(() => {
    const user = this.userState.currentUser()
    if (!user) return ''
    const first = user.firstname?.[0] ?? ''
    const last = user.lastname?.[0] ?? ''
    return (first + last).toUpperCase() || user.email?.[0]?.toUpperCase() || ''
  })

  protected readonly userAvatarUrl = this.userState.avatarUrl

  protected readonly userName = computed(() => {
    const user = this.userState.currentUser()
    if (!user) return ''
    return [user.firstname, user.lastname].filter(Boolean).join(' ') || user.email || ''
  })

  // ---------------------------------------------------------------------------
  // Theme
  // ---------------------------------------------------------------------------

  /**
   * Whether the rendered theme is dark. Derived from the effective mode, not the chosen one: a variant that does
   * not support the chosen mode (a light-only one) renders its own mode whatever the stored choice.
   */
  protected readonly isDark = computed(() => {
    const { variant, mode } = this.themePort.theme()
    return resolveEffectiveMode(variant, mode, prefersDarkScheme()) === 'dark'
  })

  protected readonly themeVariant = computed(() => this.themePort.theme().variant)

  /** Whether the active variant has both light and dark, i.e. whether a light/dark switch is meaningful. */
  protected readonly canToggleMode = computed(() => supportsModeSwitch(this.themeVariant()))

  // ---------------------------------------------------------------------------
  // UI state
  // ---------------------------------------------------------------------------

  /** Narrowest the sidebar can be: room for the search beside the macOS traffic lights (80px) in the desktop app. */
  private static readonly MIN_SIDEBAR_WIDTH = 300

  /** Sidebar width in pixels — adjustable via drag handle, persisted in localStorage */
  protected readonly sidebarWidth = signal(
    Math.max(CaseShellComponent.MIN_SIDEBAR_WIDTH, Number(localStorage.getItem('agentos.sidebar.width')) || 400)
  )

  /** Whether the user context menu is open */
  protected readonly menuOpen = signal(false)

  /** Whether there are unread notifications: the dot on ☰ of the case bar. The bells of the page start the inbox. */
  protected readonly hasUnreadNotifications = computed(() => this.notificationInbox.unreadCount() > 0)

  /** Whether the namespace dropdown is open */
  protected readonly nsMenuOpen = signal(false)

  /** Whether the desktop sidebar is expanded — persisted in localStorage */
  protected readonly sidebarOpen = signal(localStorage.getItem('agentos.sidebar.open') !== 'false')

  /** Whether the mobile case drawer is open */
  protected readonly mobileDrawerOpen = signal(false)

  private static readonly SHOW_TOOL_CALLS_KEY = 'agentos.case-chat.showToolCalls'

  /** Global toggle for tool calls — visible by default and persisted in localStorage. */
  protected readonly showToolCalls = signal(localStorage.getItem(CaseShellComponent.SHOW_TOOL_CALLS_KEY) !== 'false')

  /**
   * Whether to show the namespace picker: an admin, several namespaces, or projects shared from a namespace the caller
   * is not in (the menu is the only place they are listed).
   */
  protected readonly showNsPicker = computed(
    () => this.isAdmin() || this.namespaces().length > 1 || this.sharedProjects().length > 0
  )

  /**
   * "All at once": the user opted in, and there is a choice to make (same rule as the picker). The sidebar then has no
   * namespace picker: every namespace is a section listing its cases.
   */
  protected readonly allNamespacesMode = computed(
    () => this.preferences.allNamespacesInSidebar() && (this.isAdmin() || this.namespaces().length > 1)
  )

  /** Ids of the cases with an unread notification (their title is bold), and of the namespaces that have one. */
  protected readonly unreadCaseIds = this.unreadCases.unreadCaseIds
  protected readonly unreadNamespaceIds = this.unreadCases.unreadNamespaceIds

  /** What the sidebar's search box holds, and whether the sidebar shows its compact rail (two-way with the sidebar). */
  protected readonly sidebarFilter = signal('')
  protected readonly sidebarCompact = signal(false)

  /** What the search box of the mobile drawer holds (two-way with the drawer, "All at once" mode). */
  protected readonly mobileFilter = signal('')

  /**
   * The search that goes through every namespace, in "All at once" mode, once the text is long enough (see
   * [searchQueryOf]): the search box of the mobile drawer while it is open, else the one of the expanded sidebar. Empty
   * otherwise: the compact rail only filters the active namespace, and a closed sidebar or drawer searches nothing.
   * Closing the drawer ends its search, like closing the sidebar.
   */
  private readonly searchQuery = computed(() => {
    if (!this.allNamespacesMode()) return ''
    if (this.mobileDrawerOpen()) return searchQueryOf(this.mobileFilter())
    return this.sidebarOpen() && !this.sidebarCompact() ? searchQueryOf(this.sidebarFilter()) : ''
  })

  // ---------------------------------------------------------------------------
  // Query param streams
  // ---------------------------------------------------------------------------

  private readonly namespaceId$ = this.route.queryParams.pipe(map((p) => (p['ns'] as string) ?? null))

  private readonly _namespaceIdRaw = toSignal(this.namespaceId$)
  protected readonly namespaceId = computed(() => this._namespaceIdRaw() ?? null)

  private readonly _activeCaseIdRaw = toSignal(this.route.queryParams.pipe(map((p) => (p['case'] as string) ?? null)))
  protected readonly activeCaseId = computed(() => this._activeCaseIdRaw() ?? null)

  private readonly _parentCaseIdRaw = toSignal(
    this.route.queryParams.pipe(map((p) => (p['parentCase'] as string) ?? null))
  )
  protected readonly parentCaseId = computed(() => this._parentCaseIdRaw() ?? null)

  /** The project in view (`?project=`), null at namespace level. Kept by every navigation that stays in the project. */
  private readonly _projectIdRaw = toSignal(this.route.queryParams.pipe(map((p) => (p['project'] as string) ?? null)))
  protected readonly projectId = computed(() => this._projectIdRaw() ?? null)

  /** Query params of a navigation inside the current place: the namespace, and the project when one is in view. */
  private placeParams(): { ns: string | null; project?: string } {
    const project = this.projectId()
    return { ns: this.namespaceId(), ...(project ? { project } : {}) }
  }

  /** True on the home composer of a top-level case: "New case" would navigate to the screen already shown. */
  protected readonly isOnNewCaseComposer = computed(() => !this.activeCaseId() && !this.parentCaseId())

  // ---------------------------------------------------------------------------
  // Data
  // ---------------------------------------------------------------------------

  /** Cases from the state service (loaded via /mine — direct ADMIN/MEMBER edge only). */
  protected readonly cases = this.caseState.cases

  /**
   * Writable (not a toSignal) so that a star can be applied at once, before the server answers.
   *
   * A source that errors would make a toSignal THROW on read, and the template reads it: one failed request
   * (AgentOS booting, a 401/502 through the proxy) would abort the whole shell render, i.e. a blank page.
   * Degrade to an empty list instead (the home composer still renders).
   */
  protected readonly namespaces = signal<NamespaceListItem[]>([])

  /** The namespace list has answered (even with nothing): before it, an empty list says nothing about the caller. */
  private readonly namespacesLoaded = signal(false)

  protected readonly selectedNamespace = signal<NamespaceListItem | null>(null)

  /** Case write rights: admin of the platform or of the current namespace. A Maintainer or a Member gets none. */
  protected readonly canWriteCasesOfNamespace = computed(() => {
    if (this.isAdmin()) return true
    const namespaceRole = this.namespaces().find((namespace) => namespace.id === this.namespaceId())?.role
    return namespaceRole === NamespaceListItemRoleEnum.ADMIN || namespaceRole === NamespaceListItemRoleEnum.SUPER_ADMIN
  })

  /**
   * What the caller sees in the case list. Only an administrator of the namespace (role ADMIN or SUPER-ADMIN, from the
   * namespace list, the same signal that gates the namespace settings) is concerned by the namespace's resolved
   * `adminCaseListingEffective`; anybody else, and an admin of a server that does not send it, sees their own cases.
   * It only changes what the list shows: the server decides who may read what.
   */
  protected readonly adminCaseListing = computed<AdminCaseListing>(() =>
    caseListingFor(this.namespaces().find((item) => item.id === this.namespaceId()))
  )

  /** Whether the list offers the compact Mine / All switch: an administrator of a namespace set to SWITCH. */
  protected readonly canSwitchListMode = computed(() => this.adminCaseListing() === AdminCaseListing.SWITCH)

  /**
   * The list the setting imposes, or null when the caller chooses (SWITCH): OWN is always `mine`, ALL is always
   * `all`. A change of namespace, or of the setting, recomputes it.
   */
  private readonly forcedListMode = computed<CaseListMode | null>(() => forcedListModeFor(this.adminCaseListing()))

  /** The list in force: the imposed one, else the caller's choice. */
  protected readonly effectiveListMode = computed<CaseListMode>(
    () => this.forcedListMode() ?? this.caseState.listMode()
  )

  protected readonly canWriteActiveCase = computed(() => {
    const caseRole = this.cases().find((item) => item.id === this.activeCaseId())?.role
    return this.canWriteCasesOfNamespace() || caseRole === 'ADMIN'
  })

  /**
   * The namespaces the open case can be continued in: its own first, then the personal one, then the others
   * alphabetically.
   */
  protected readonly continueTargets = computed(() => continueTargets(this.namespaces(), this.namespaceId()))

  /** The case the "Continue in a new case…" dialog is open on, or null when it is closed. */
  protected readonly continueSourceId = signal<string | null>(null)

  // ---------------------------------------------------------------------------
  // Projects (#2121)
  // ---------------------------------------------------------------------------

  /** The "New project" dialog is open. */
  protected readonly newProjectOpen = signal(false)

  /**
   * A case of any list on screen: the place in view first, else the held list that shows it (a node of another project,
   * or "Recent" while a project is in view).
   */
  private findCase(id: string | null): CaseWithProject | undefined {
    if (!id) return undefined
    const inView = this.cases().find((item) => item.id === id)
    return (inView ?? this.projectCasesState.locate(id)?.case) as CaseWithProject | undefined
  }

  /**
   * The key of the held list that shows a case, when it is not in the place in view: a row action on it goes through
   * ProjectCasesStateService, which owns that list. Null for a case of the place in view (CaseStateService's).
   */
  private heldKeyOf(id: string): string | null {
    if (this.cases().some((item) => item.id === id)) return null
    return this.projectCasesState.locate(id)?.key ?? null
  }

  /** The project a case is opened in: its own, else the one in view. */
  private projectOfCase(id: string): string | null {
    const found = this.findCase(id)
    return found ? (found.projectId ?? null) : this.projectId()
  }

  /**
   * Name of the project of the case the "Continue in a new case…" dialog is open on, null when the case is at the
   * namespace level or its project is unknown: the dialog then says nothing about a project.
   */
  protected readonly continueSourceProjectName = computed<string | null>(() => {
    const sourceId = this.continueSourceId()
    if (!sourceId) return null
    const id = this.projectOfCase(sourceId)
    if (!id) return null
    return (
      this.projectState.projects().find((project) => project.id === id)?.name ??
      (this.projectState.selectedProject()?.id === id ? this.projectState.selectedProject()?.name : undefined) ??
      this.projectState.myProjects().find((project) => project.id === id)?.name ??
      null
    )
  })

  /** The root case the "Move to…" dialog is open on, or null when it is closed. */
  protected readonly moveCaseId = signal<string | null>(null)
  protected readonly moveCaseTitle = computed(() => this.findCase(this.moveCaseId())?.title ?? '')
  protected readonly moveCaseProjectId = computed(() => this.findCase(this.moveCaseId())?.projectId ?? null)

  /**
   * Whether the rows of the case list offer "Move to…": an admin of the namespace, the only one the server lets move a
   * case. A guest of a project (project-only mode) is none.
   */
  protected readonly canMoveCases = computed(() => !this.projectOnly() && this.canWriteCasesOfNamespace())

  protected onMoveRequested(caseId: string): void {
    if (this.canMoveCases()) this.moveCaseId.set(caseId)
  }

  protected onMobileMoveRequested(caseId: string): void {
    this.mobileDrawerOpen.set(false)
    this.onMoveRequested(caseId)
  }

  /**
   * The case was moved: close the dialog, reload the list (the case left it, or entered it) and, when it is the one open,
   * follow it to its new place so the files, the list and the composer follow too.
   */
  protected onCaseMoved(moved: CaseWithProject): void {
    const movedId = this.moveCaseId()
    this.moveCaseId.set(null)
    this.caseState.reloadCurrent()
    this.projectState.refresh()
    const ns = this.namespaceId()
    if (!ns || !movedId) return
    const opened = this.activeCaseId()
    // The open case, or one of its sub-cases, is in the tree that moved: it follows the move.
    const followsMove =
      opened !== null && (opened === movedId || this.isSelfOrDescendant(opened, movedId, this.cases()))
    if (!followsMove) return
    const project = moved.projectId ?? null
    this.router.navigate(['/agentos/home'], {
      queryParams: { ns, ...(project ? { project } : {}), case: opened },
    })
  }

  /**
   * Whether the sidebar offers the projects of the namespace: only for a caller who reads the namespace, which a
   * guest of a project does not (the server answers 403/404 on the listing, and the sidebar has nothing to show).
   */
  protected readonly showProjects = computed(() => this.selectedNamespace() !== null)

  /**
   * Project-only mode (#2121): the namespace in the URL is one the caller does not belong to, but a project of it is
   * theirs (a guest). Stands in for the namespace: its name comes from the project, and nothing of the namespace is
   * read (no case list of the namespace, no namespace files, no projects listing).
   */
  private readonly projectOnlyNamespace = computed<NamespaceListItem | null>(() => {
    if (!this.namespacesLoaded()) return null
    const nsId = this.namespaceId()
    if (!nsId || this.namespaces().some((namespace) => namespace.id === nsId)) return null
    const mine = this.projectState.myProjects().find((project) => project.namespaceId === nsId)
    if (!mine) return null
    return {
      id: nsId,
      name: mine.namespaceName,
      favorite: false,
      personal: false,
      role: NamespaceListItemRoleEnum.MEMBER,
    }
  })
  protected readonly projectOnly = computed(() => this.projectOnlyNamespace() !== null)

  /** Whether the New case buttons are offered: not to a guest of projects, who has no namespace to create a case in. */
  protected readonly canCreateCase = computed(() => !this.projectOnly())

  /** The projects of the sidebar: the namespace's, or in project-only mode the caller's own in that namespace. */
  protected readonly sidebarProjects = computed<ProjectListItem[]>(() => {
    if (!this.projectOnly()) return this.projectState.projects()
    const nsId = this.namespaceId()
    return this.projectState
      .myProjects()
      .filter((project) => project.namespaceId === nsId)
      .map((project) => ({
        id: project.id,
        namespaceId: project.namespaceId,
        name: project.name,
        description: project.description,
        role: project.role,
        accessible: true,
      }))
  })

  // ---------------------------------------------------------------------------
  // Projects tree and "Recent" (#2121)
  // ---------------------------------------------------------------------------

  /** The explicit fold / unfold choices of the user on the project nodes, kept in the browser. */
  protected readonly projectNodeOverrides = signal<Record<string, boolean>>(readStoredProjectNodes())

  protected isProjectNodeExpanded(projectId: string): boolean {
    return isProjectExpanded(projectId, this.projectId(), this.projectNodeOverrides())
  }

  protected setProjectNodeExpanded(projectId: string, expanded: boolean): void {
    this.projectNodeOverrides.update((current) => ({ ...current, [projectId]: expanded }))
    storeProjectNodes(this.projectNodeOverrides())
  }

  /**
   * The places the sidebar lists besides the one in view, each kept fresh by ProjectCasesStateService: the unfolded
   * accessible projects (every one while a search runs), and the namespace level ("Recent") while a project is in view.
   * A guest lists their projects only: they read no namespace level.
   */
  private readonly wantedPlaces = computed<CasePlace[]>(() => {
    const nsId = this.namespaceId()
    if (!nsId) return []
    const inView = this.projectId()
    const searching = this.sidebarFilterQuery() !== ''
    const places: CasePlace[] = []
    for (const project of this.sidebarProjects()) {
      if (!project.accessible || project.id === inView) continue
      if (searching || this.isProjectNodeExpanded(project.id)) {
        places.push({ namespaceId: nsId, projectId: project.id })
      }
    }
    if (inView !== null && !this.projectOnly()) {
      places.push({ namespaceId: nsId, projectId: null, mode: this.effectiveListMode() })
    }
    return places
  })

  /** The text the sidebar filter holds once it is long enough to count as a search (desktop or mobile drawer). */
  private readonly sidebarFilterQuery = computed(() =>
    searchQueryOf(this.mobileDrawerOpen() ? this.mobileFilter() : this.sidebarOpen() ? this.sidebarFilter() : '')
  )

  /** The case lists of the projects of the tree, by project id: the live one for the project in view, held ones else. */
  protected readonly projectCases = computed<Record<string, Case[] | null>>(() => {
    const nsId = this.namespaceId() ?? ''
    const inView = this.projectId()
    const result: Record<string, Case[] | null> = {}
    for (const project of this.sidebarProjects()) {
      if (!project.accessible) continue
      const held = this.projectCasesState.casesOf(placeKey({ namespaceId: nsId, projectId: project.id }))
      // The list of CaseStateService only counts once it is the one of this place: until then the node keeps the last
      // list known for it, or null ("Loading…"), never an empty list that would blank it.
      const live =
        project.id === inView &&
        this.caseState.listedNamespaceId() === nsId &&
        this.caseState.listedProjectId() === project.id
      result[project.id] = live ? this.cases() : held
    }
    return result
  })

  /**
   * The namespace-level cases of "Recent": the live list when no project is in view, else the held one. Null while it
   * loads (the last list known is kept meanwhile, never an empty one).
   */
  protected readonly recentCases = computed<Case[] | null>(() => {
    const nsId = this.namespaceId()
    if (!nsId) return null
    if (this.projectId() === null) {
      const live = this.caseState.listedNamespaceId() === nsId && this.caseState.listedProjectId() === null
      if (live) return this.cases()
    }
    return this.projectCasesState.casesOf(placeKey({ namespaceId: nsId, projectId: null }))
  })

  /** The projects of the caller in namespaces they do not belong to: reachable only from the namespace menu. */
  protected readonly sharedProjects = computed<MyProjectItem[]>(() => {
    if (!this.namespacesLoaded()) return []
    const known = new Set(this.namespaces().map((namespace) => namespace.id))
    return this.projectState.myProjects().filter((project) => !known.has(project.namespaceId))
  })

  /** A "Shared projects" entry of the namespace menu: the project of a namespace the caller is a guest in. */
  protected onSharedProjectSelected(project: MyProjectItem): void {
    this.nsMenuOpen.set(false)
    this.router.navigate(['/agentos/home'], { queryParams: { ns: project.namespaceId, project: project.id } })
  }

  /** A click in the "Projects" tree of the sidebar: navigation stays in the namespace, the project is a query param. */
  protected onProjectAction(action: ProjectTreeAction): void {
    const ns = this.namespaceId()
    if (!ns) return
    switch (action.kind) {
      case 'toggle':
        this.setProjectNodeExpanded(action.projectId, !this.isProjectNodeExpanded(action.projectId))
        return
      case 'open-project':
        // The name of a node opens the landing page of the project and unfolds the node.
        this.setProjectNodeExpanded(action.projectId, true)
        this.router.navigate(['/agentos/home'], { queryParams: { ns, project: action.projectId } })
        return
      case 'create-project':
        this.newProjectOpen.set(true)
        return
      case 'project-menu':
        this.onProjectMenu(action.projectId, action.key)
        return
      default:
        this.onProjectCaseAction(action, ns)
    }
  }

  /** The project the "Delete project…" dialog is open for, null when it is closed. */
  protected readonly deleteProjectId = signal<string | null>(null)

  /**
   * An entry of the 3-dot menu of a project of the tree. Settings navigates; favorite and archive go to the state, which
   * shows them at once and takes them back when the server refuses; copying the link needs nothing from the server; delete
   * opens the confirmation. Members and files open the project page with that panel (the page does it, from the request
   * recorded here).
   */
  protected onProjectMenu(projectId: string, key: ProjectMenuKey): void {
    switch (key) {
      case 'settings':
        void this.router.navigate(['/agentos/projects', projectId])
        return
      case 'favorite':
        this.toggleProjectFavorite(projectId)
        return
      case 'archive':
      case 'unarchive':
        this.projectState
          .setArchived(projectId, key === 'archive')
          .pipe(takeUntilDestroyed(this.destroyRef))
          .subscribe({
            next: () => this.projectState.refresh(),
            error: () => alert(`Could not ${key} the project. Please try again.`),
          })
        return
      case 'copyLink':
        void copyText(this.projectLink(projectId))
        return
      case 'delete':
        this.deleteProjectId.set(projectId)
        return
      case 'members':
      case 'files': {
        const ns = this.namespaceId()
        if (!ns) return
        this.projectPanelRequest.request(projectId, key)
        void this.router.navigate(['/agentos/home'], { queryParams: { ns, project: projectId } })
        return
      }
    }
  }

  /** Flips the star of a project, from whichever list holds it. */
  protected toggleProjectFavorite(projectId: string): void {
    const current =
      this.projectState.projects().find((project) => project.id === projectId)?.favorite ??
      this.projectState.selectedProject()?.favorite ??
      false
    this.projectState
      .setFavorite(projectId, !current)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({ error: () => alert('Could not change the favorite. Please try again.') })
  }

  /** The address of a project: the shell, on the project. */
  private projectLink(projectId: string): string {
    const ns = this.namespaceId() ?? ''
    return `${window.location.origin}/agentos/home?ns=${encodeURIComponent(ns)}&project=${encodeURIComponent(projectId)}`
  }

  /** A row action of a case of a project node, or of "Recent" (project id null): the shared handlers route it by place. */
  private onProjectCaseAction(action: PlaceCaseAction, ns: string): void {
    switch (action.kind) {
      case 'select-case':
        // A case of another place opens in its own place, so that the files and the composer follow it.
        this.router.navigate(['/agentos/home'], {
          queryParams: { ns, ...(action.projectId ? { project: action.projectId } : {}), case: action.caseId },
        })
        return
      case 'create-sub-case':
        this.mobileDrawerOpen.set(false)
        this.router.navigate(['/agentos/home'], {
          queryParams: {
            ns,
            ...(action.projectId ? { project: action.projectId } : {}),
            parentCase: action.parentCaseId,
          },
        })
        return
      case 'move-case':
        this.onMoveRequested(action.caseId)
        return
      case 'star-case':
        this.onStarToggled({ id: action.caseId, starred: action.starred })
        return
      case 'rename-case':
        this.onRenameRequested({ id: action.caseId, title: action.title })
        return
      case 'delete-case':
        this.onDeleteRequested(action.caseId)
        return
      case 'kill-case':
        this.onKillRequested(action.caseId)
        return
    }
  }

  /** The project was created: close the dialog and open it, its creator being its admin. */
  protected onProjectCreated(project: { id: string }): void {
    this.newProjectOpen.set(false)
    const ns = this.namespaceId()
    if (ns) this.router.navigate(['/agentos/home'], { queryParams: { ns, project: project.id } })
  }

  /** Name of the project the delete dialog is open for: the list, else the project in view, else the caller's own. */
  protected readonly deleteProjectName = computed(() => {
    const id = this.deleteProjectId()
    if (!id) return ''
    return (
      this.projectState.projects().find((project) => project.id === id)?.name ??
      (this.projectState.selectedProject()?.id === id ? this.projectState.selectedProject()?.name : undefined) ??
      this.projectState.myProjects().find((project) => project.id === id)?.name ??
      ''
    )
  })

  /**
   * The project was deleted: close the dialog, stop holding its list of cases (they are gone), and when it was the one in
   * view (its page, one of its cases) go back to the namespace level, where nothing of it is left to show.
   */
  protected onProjectDeleted(projectId: string): void {
    this.deleteProjectId.set(null)
    const ns = this.namespaceId()
    if (ns) this.projectCasesState.release(placeKey({ namespaceId: ns, projectId }))
    if (ns && this.projectId() === projectId) {
      void this.router.navigate(['/agentos/home'], { queryParams: { ns }, replaceUrl: true })
    }
  }

  // ---------------------------------------------------------------------------
  // Namespace sections ("All at once")
  // ---------------------------------------------------------------------------

  /**
   * The namespaces of the "All at once" sidebar, decided by the one visibility rule (see [visibleNamespaces]): every
   * namespace up to the threshold or once expanded, else the pinned ones (personal, starred, open). A search adds the
   * hidden namespaces whose name contains it, and only by name: the sections then match their case titles, but the
   * lists of the others are not loaded, so a search never reaches hundreds of namespaces while collapsed.
   */
  private readonly sidebarNamespaceSplit = computed<NamespaceVisibility>(() => {
    if (!this.allNamespacesMode()) return { shown: [], hidden: [], collapsible: false }
    const all = this.namespaces()
    const activeId = this.namespaceId()
    const showAll = this.namespaceVisibility.showAll()
    const rule = visibleNamespaces(all, activeId, '', showAll)
    const query = this.searchQuery()
    if (!query) return rule
    const nameHits = new Set(visibleNamespaces(all, activeId, query, showAll).shown.map((ns) => ns.id))
    const ruleShown = new Set(rule.shown.map((ns) => ns.id))
    const isShown = (ns: NamespaceListItem): boolean => ruleShown.has(ns.id) || nameHits.has(ns.id)
    return { shown: all.filter(isShown), hidden: all.filter((ns) => !isShown(ns)), collapsible: rule.collapsible }
  })

  /** The namespaces the visibility rule hides, counted on the "Show N more" line. */
  protected readonly hiddenNamespaces = computed(() => this.sidebarNamespaceSplit().hidden)

  /** The list is expanded and above the threshold: the line offers "Show less". */
  protected readonly canShowLessNamespaces = computed(
    () => this.sidebarNamespaceSplit().collapsible && this.namespaceVisibility.showAll()
  )

  protected onNamespaceListToggled(): void {
    this.namespaceVisibility.toggleShowAll()
  }

  /**
   * The sections in display order, without their cases: personal, starred, then the others, a divider between groups.
   * Kept apart from [sections] so that the loading of a list does not recompute what decides which lists to hold.
   */
  private readonly sectionPlan = computed(() => {
    if (!this.allNamespacesMode()) return []
    const activeId = this.namespaceId()
    const overrides = this.sectionsState.overrides()
    return buildNamespaceGroups(this.sidebarNamespaceSplit().shown).flatMap((group, groupIndex) =>
      group.map((namespace, index) => ({
        namespace,
        separatorBefore: groupIndex > 0 && index === 0,
        active: namespace.id === activeId,
        expanded: isSectionExpanded(namespace, activeId, overrides),
      }))
    )
  })

  /**
   * The list the active section shows: the namespace-level cases, the same as "Recent" in menu mode (see [recentCases]).
   * With a project in view, CaseStateService holds the project's list, which the projects tree shows: it is never used
   * here. `cases` is also cleared on a namespace switch, so the live list only counts once CaseStateService says it
   * holds the namespace level of the active namespace; until then the section keeps the last list known for it (cached
   * while it was a non-active section), or null ("Loading…") when there is none. Never `[]` for a namespace whose list
   * has simply not arrived: that would blank the section ("No cases yet…") on every switch.
   */
  private readonly activeCases = computed<Case[] | null>(() => {
    const namespaceId = this.namespaceId()
    if (!namespaceId) return null
    return this.recentCases() ?? this.sectionsState.casesOf(namespaceId)
  })

  /**
   * The projects the active section lists and counts (#2158): those of the namespace the caller can open, once they are
   * listed for it. A locked one (a public project the caller is not a member of) is neither listed nor counted here; the
   * menu mode keeps its locked rows. Null while they load. A guest has the projects of their own (project-only mode).
   */
  private readonly activeSectionProjects = computed<ProjectListItem[] | null>(() => {
    if (!this.projectOnly() && this.projectState.listedNamespaceId() !== this.namespaceId()) return null
    return this.sidebarProjects().filter((project) => project.accessible)
  })

  /**
   * What the sidebar draws in "All at once" mode. The active section reads the lists of CaseStateService, which the
   * open chat keeps live; the others read NamespaceSectionsStateService, and only once expanded. Each section carries its
   * projects the same way: the active one those of ProjectStateService, an expanded other the ones its service holds.
   */
  protected readonly sections = computed<NamespaceSectionView[]>(() => {
    // A search opens every section, without changing what the user chose: the lists of the closed ones are loaded.
    const searching = this.searchQuery() !== ''
    return this.sectionPlan().map(({ namespace, separatorBefore, active, expanded }) => {
      const listing = caseListingFor(namespace)
      const open = expanded || searching
      return {
        namespace,
        separatorBefore,
        active,
        expanded: open,
        cases: active ? this.activeCases() : open ? this.sectionsState.casesOf(namespace.id) : null,
        workspaces: active ? this.workspaceService.byRoot() : {},
        canSwitchListMode: listing === AdminCaseListing.SWITCH,
        listMode: active
          ? this.effectiveListMode()
          : (forcedListModeFor(listing) ?? this.sectionsState.listModeOf(namespace.id)),
        projects: active
          ? this.activeSectionProjects()
          : open
            ? (this.sectionsState.projectsOf(namespace.id)?.filter((project) => project.accessible) ?? null)
            : null,
      }
    })
  })

  /** A search is running and some of the lists it needs have not arrived: "no match" would be premature. */
  protected readonly searchLoading = computed(
    () => this.searchQuery() !== '' && this.sections().some((section) => section.expanded && section.cases === null)
  )

  /** Places the projects-cases service keeps fresh. */
  private readonly heldPlaces = new Set<string>()

  /**
   * The last list CaseStateService held for the place in view, kept so it can be handed to the projects-cases service
   * when that place stops being in view. Replaced only once the next place's list has arrived, so during a switch it
   * still is the list of the place just left.
   */
  private lastPlaceList: { key: string; cases: Case[] } | null = null

  /** Namespaces whose list the sections service keeps fresh. */
  private readonly heldSections = new Set<string>()

  /**
   * The last list CaseStateService held for the active namespace, kept so it can be handed to the sections service when
   * that namespace stops being active. It is only replaced once the next namespace's list has arrived, so during a
   * switch it still is the list of the namespace just left. The list mode is kept with it: the section of the namespace
   * left must know which list it was handed.
   */
  private lastActiveList: { namespaceId: string; cases: Case[]; mode: CaseListMode } | null = null

  /**
   * The offer to share the case that "Continue in a new case…" just created, with the name of the namespace it lives in. Held in
   * memory by the shell, which performs the navigation and lives exactly as long as the page: a reload, a later visit or
   * another user never see it (router state would survive a reload, a query parameter would need a clean-up navigation).
   */
  private readonly shareOffer = signal<{ caseId: string; namespaceName: string } | null>(null)

  /**
   * What the chat is given: the offer, only while the case it was made for is the one on display. Until the navigation
   * lands the active case is still the source, so the banner cannot flash there.
   */
  protected readonly activeShareOffer = computed(() => {
    const offer = this.shareOffer()
    return offer && offer.caseId === this.activeCaseId() ? { namespaceName: offer.namespaceName } : null
  })

  /**
   * The namespace of the case a link named without `ns` (`/home?case=<uuid>`): looked up once per case id, and kept
   * here so that the effect that rewrites the URL reads the answer. `namespaceId` is null when the case cannot be read.
   */
  private readonly caseNamespaceLookup = signal<{ caseId: string; namespaceId: string | null } | null>(null)

  /** The case id whose namespace is being (or was) looked up: it is looked up once, whatever the effect re-runs. */
  private resolvingCaseId: string | null = null

  /**
   * The project of the case a link opened (`?case=<uuid>`, with or without `project`): looked up once per case id when
   * the held list does not know it. `projectId` is null for a namespace-level case.
   */
  private readonly caseProjectLookup = signal<{ caseId: string; projectId: string | null } | null>(null)
  private resolvingProjectCaseId: string | null = null

  constructor() {
    this.namespaceController
      .listAllNamespace()
      .pipe(
        catchError((err) => {
          console.error('[CaseShell] Failed to load namespaces', err)
          return of([] as NamespaceListItem[])
        }),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((list) => {
        this.namespaces.set(list)
        this.namespacesLoaded.set(true)
      })

    // Leaving the offered case spends the offer, so that coming back to it (Back included) shows nothing. Only a
    // departure FROM that case counts: the navigation that arrives on it, from the source case, keeps the offer.
    // A change of case also closes the mobile drawer: a bell entry or the namespace picker of the drawer navigated.
    toObservable(this.activeCaseId)
      .pipe(pairwise(), takeUntilDestroyed(this.destroyRef))
      .subscribe(([previous, current]) => {
        const offer = this.shareOffer()
        if (offer && previous === offer.caseId && current !== offer.caseId) this.shareOffer.set(null)
        if (previous !== current) this.mobileDrawerOpen.set(false)
      })

    effect((cleanup) => {
      const namespaceId = this.selectedNamespace()?.id
      // A namespace the caller only reaches through a project has nothing to watch: they read none of it.
      if (!namespaceId || this.projectOnly()) return
      const sub = this.workspaceService.watchNamespace(namespaceId).subscribe()
      cleanup(() => sub.unsubscribe())
    })
    // Load the current user eagerly so isAdmin() and userInitials() are available
    // as soon as the shell renders, without waiting for a /me navigation.
    if (!this.userState.currentUser()) {
      this.userState.loadMe().pipe(takeUntilDestroyed(this.destroyRef)).subscribe()
    }

    // Persist sidebar width to localStorage, debounced to avoid writing on every drag pixel.
    toObservable(this.sidebarWidth)
      .pipe(skip(1), debounceTime(300), takeUntilDestroyed(this.destroyRef))
      .subscribe((width) => localStorage.setItem('agentos.sidebar.width', String(width)))

    // Sync selectedNamespace whenever namespaces load or the ?ns param changes.
    // When no ?ns is present, auto-select the personal namespace (else the first one by name) and update the URL.
    // A link that names a case only (`?case=<uuid>`, what a case reference opens) is given the namespace of that case
    // instead, and keeps its case when it cannot be resolved (the chat then shows its usual unavailable state).
    effect(() => {
      const nsList = this.namespaces()
      const nsId = this.namespaceId()
      const caseId = this.activeCaseId()
      const lookup = this.caseNamespaceLookup()
      const answered = lookup !== null && lookup.caseId === caseId ? lookup : null
      if (!nsId && caseId) {
        if (this.resolvingCaseId !== caseId) {
          this.resolvingCaseId = caseId
          untracked(() => this.lookUpNamespaceOf(caseId))
          return
        }
        // Found: no need to wait for the namespace list. Straight to `/home`: the `/agentos` shim redirects through a
        // UrlTree, which does not carry `replaceUrl` and would leave a history entry (a Back trap).
        if (answered?.namespaceId) {
          this.router.navigate(['/home'], {
            queryParams: { ns: answered.namespaceId, case: caseId },
            replaceUrl: true,
          })
          return
        }
      }
      const standIn = this.projectOnlyNamespace()
      if (!nsList.length && !(nsId && standIn)) return
      this.shellContext.rememberNamespaceNames(nsList)
      const defaultNamespace = nsList.find((ns) => ns.personal) ?? [...nsList].sort(compareNamespaceNames)[0]

      if (nsId) {
        const found = nsList.find((ns) => ns.id === nsId)
        // Project-only: the namespace of the URL is the stand-in, never the default one (the caller would then read the
        // cases of a namespace they asked nothing about, under the project of another).
        const next = found ?? standIn ?? defaultNamespace ?? null
        // Keep the current object when the namespace did not change: a star patches the list, and a new object here
        // would restart the effects that follow the selected namespace (the workspace watch).
        this.selectedNamespace.update((current) => (current?.id === next?.id ? current : next))
        // Sync into the shared service so other parts of the app (e.g. ShellTopbarComponent)
        // can read the current namespace without needing the query param.
        this.namespaceState.selectNamespace(nsId)
      } else if (caseId) {
        // Not found: the default namespace, with the case kept. Nothing to do while the lookup has not answered.
        if (answered && defaultNamespace?.id) {
          this.router.navigate(['/home'], {
            queryParams: { ns: defaultNamespace.id, case: caseId },
            replaceUrl: true,
          })
        }
      } else {
        if (defaultNamespace?.id) {
          this.router.navigate(['/agentos/home'], { queryParams: { ns: defaultNamespace.id }, replaceUrl: true })
        }
      }
    })

    // The project in view (#2121): selected from `?project=`, with the caller's rights on it. The projects of the
    // namespace in view are listed for the sidebar, and the caller's own projects once (the entry point of the guests).
    this.projectState.loadMine()
    // What the file drawer needs to offer "Move to another place…": whether the caller administers the namespace, and its name.
    effect(() => {
      const admin = this.canMoveCases()
      const name = this.selectedNamespace()?.name ?? null
      untracked(() => {
        this.projectState.isNamespaceAdmin.set(admin)
        this.projectState.namespaceName.set(name)
      })
    })
    effect(() => {
      const projectId = this.projectId()
      untracked(() => {
        this.projectState.select(projectId)
        // The project files, the third scope of the file drawer, follow the same URL.
        this.exchangeState.selectProject(projectId)
      })
    })
    // Leaving the shell leaves the project: the drawer of another page must not show its files.
    this.destroyRef.onDestroy(() => this.exchangeState.selectProject(null))
    effect(() => {
      const nsId = this.namespaceId()
      // A guest has no namespace to list: their projects come from `myProjects`.
      if (nsId && this.namespacesLoaded() && !this.projectOnly()) untracked(() => this.projectState.loadProjects(nsId))
    })

    // The projects tree and "Recent" list several places at once while CaseStateService holds only the one in view.
    // Every other visible place is kept fresh by ProjectCasesStateService; the list of the place just left is handed
    // over to it, so that its node does not blank while its own request runs.
    effect(() => {
      const wanted = new Map(this.wantedPlaces().map((place) => [placeKey(place), place]))
      untracked(() => {
        for (const key of [...this.heldPlaces]) {
          if (wanted.has(key)) continue
          this.projectCasesState.release(key)
          this.heldPlaces.delete(key)
        }
        for (const [key, place] of wanted) {
          // The place that was in view had no held list: hand it the one the chat kept live.
          if (this.lastPlaceList?.key === key) {
            this.projectCasesState.seed(key, this.lastPlaceList.cases)
            this.lastPlaceList = null
          }
          this.projectCasesState.hold(place)
          this.heldPlaces.add(key)
        }
        // A list kept for a place that is not wanted is dropped: it would be stale when the place is shown again.
        if (this.lastPlaceList && !wanted.has(this.lastPlaceList.key)) this.lastPlaceList = null
      })
    })

    // Follow the list of the place in view (live patches included), for the hand-over above.
    effect(() => {
      const nsId = this.caseState.listedNamespaceId()
      const projectId = this.caseState.listedProjectId()
      const cases = this.caseState.cases()
      if (nsId !== null && nsId === this.namespaceId()) {
        this.lastPlaceList = { key: placeKey({ namespaceId: nsId, projectId }), cases }
      }
    })

    // Project-only mode with no project in the URL: the namespace level is not theirs, so the first project of that
    // namespace opens instead of a namespace-level list the server would refuse.
    effect(() => {
      const nsId = this.namespaceId()
      if (!nsId || !this.projectOnly() || this.projectId()) return
      const first = this.sidebarProjects()[0]
      if (first) {
        untracked(() =>
          this.router.navigate(['/agentos/home'], { queryParams: { ns: nsId, project: first.id }, replaceUrl: true })
        )
      }
    })

    // A link that opens a case without saying which project it is in (`?case=<uuid>`), or with another one, is given
    // the project of that case: the files, the list and the composer then follow the case. A case the held list knows is
    // not asked for; one it does not know is looked up once. A lookup that fails changes nothing.
    effect(() => {
      const caseId = this.activeCaseId()
      const nsId = this.namespaceId()
      if (!caseId || !nsId) return
      // The held list only answers when it is the one of the place the URL names: during a switch it still holds the
      // previous place's cases, whose projects say nothing about this URL (a case just moved would flip it back).
      const listIsOfThisPlace =
        this.caseState.listedNamespaceId() === nsId && (this.caseState.listedProjectId() ?? null) === this.projectId()
      const known = listIsOfThisPlace
        ? (this.cases().find((item) => item.id === caseId) as CaseWithProject | undefined)
        : undefined
      const lookup = this.caseProjectLookup()
      const answered = known ? { projectId: known.projectId ?? null } : lookup?.caseId === caseId ? lookup : null
      if (!answered) {
        if (this.resolvingProjectCaseId !== caseId) {
          this.resolvingProjectCaseId = caseId
          untracked(() => this.lookUpProjectOf(caseId))
        }
        return
      }
      if (answered.projectId !== this.projectId()) {
        const project = answered.projectId
        untracked(() =>
          this.router.navigate(['/agentos/home'], {
            queryParams: { ns: nsId, ...(project ? { project } : {}), case: caseId },
            replaceUrl: true,
          })
        )
      }
    })

    // Load the list, then watch the invalidations of this namespace. They ride the aggregated
    // stream, which one tab holds for the whole browser: a stream per namespace and per tab spent
    // a connection out of the six a browser grants per origin (#1616).
    // Live refreshes go through CaseStateService.refreshCases, which follows the current list mode.
    effect((cleanup) => {
      const nsId = this.namespaceId()
      if (!nsId) return
      // A caller who only reaches the namespace through a project has no namespace-level list to load: the project one
      // is theirs, and with no project in the URL there is nothing yet (the effect above opens their first project).
      // Until the namespace list answers, nothing is known about the caller, so nothing is asked either.
      const projectId = this.projectId()
      if (this.projectOnly() && !projectId) return

      this.caseState.loadCases(nsId, projectId)
      // Reload on this namespace's invalidations, and on every (re)connection of the stream:
      // nothing is replayed on it, so an invalidation published while it was down would be lost
      // and the list would stay stale until a namespace switch or a page reload.
      //
      // The first connection included, though it lands right after the load above: that load may
      // be answered before the server subscribed this stream, and only a reload issued after the
      // stream opened leaves no window for an update to fall into.
      const subscription = merge(
        this.globalStream.caseListInvalidations$.pipe(filter((invalidated) => invalidated === nsId)),
        this.globalStream.connected$
      ).subscribe(() => this.caseState.refreshCases(nsId))
      cleanup(() => subscription.unsubscribe())
    })

    // Apply the list the setting imposes (OWN: mine, ALL: all). The state is back on `mine` after a namespace switch,
    // and the namespace list may load after the first list: both are caught here, as is a change of the setting.
    effect(() => {
      const forced = this.forcedListMode()
      const namespacesLoaded = this.namespaces().length > 0
      if (namespacesLoaded && forced !== null && this.caseState.listMode() !== forced) {
        this.caseState.setListMode(forced)
      }
    })

    // Remember the open case so the settings pages can bring the user back to it.
    effect(() => {
      this.shellContext.rememberCase(this.namespaceId(), this.activeCaseId())
    })

    // Follow the namespace-level list of the active namespace (live patches included), for the hand-over below. With
    // a project in view CaseStateService holds the project's list: the namespace level is the one the projects-cases
    // service holds. A list marked as listed is always of the mode in force: a change of mode resets it until the new
    // list arrives.
    effect(() => {
      const listed = this.caseState.listedNamespaceId()
      if (listed === null || listed !== this.namespaceId()) return
      const mode = this.caseState.listMode()
      const cases =
        this.caseState.listedProjectId() === null
          ? this.caseState.cases()
          : this.projectCasesState.casesOf(placeKey({ namespaceId: listed, projectId: null }))
      if (cases !== null) this.lastActiveList = { namespaceId: listed, cases, mode }
    })

    // "All at once": keep fresh exactly the expanded namespaces that are not the active one (the active one is
    // CaseStateService's), and every namespace while a search runs. Leaving the mode, collapsing a section or ending
    // the search releases it.
    effect(() => {
      const searching = this.searchQuery() !== ''
      const wanted = new Map<string, CaseListMode | null>()
      for (const section of this.sectionPlan()) {
        if ((section.expanded || searching) && !section.active) {
          wanted.set(section.namespace.id, forcedListModeFor(caseListingFor(section.namespace)))
        }
      }
      untracked(() => {
        for (const namespaceId of [...this.heldSections]) {
          if (wanted.has(namespaceId)) continue
          this.sectionsState.release(namespaceId)
          this.heldSections.delete(namespaceId)
        }
        for (const [namespaceId, forced] of wanted) {
          // The namespace just left has no list here yet (it was the active one): hand it the one the chat kept live, so
          // its section does not blank while the request below runs. Its mode goes with it, so that the hold does not
          // wipe the list to apply the mode it imposes. Handed over once, so a stale copy never comes back.
          if (this.lastActiveList?.namespaceId === namespaceId) {
            this.sectionsState.seed(namespaceId, this.lastActiveList.cases, this.lastActiveList.mode)
            this.lastActiveList = null
          }
          this.sectionsState.hold(namespaceId, forced)
          this.heldSections.add(namespaceId)
        }
        // A namespace left collapsed is not held: drop its copy now, rather than seed it, stale, when it is expanded later.
        if (this.lastActiveList && this.lastActiveList.namespaceId !== this.namespaceId()) this.lastActiveList = null
      })
    })

    // Which cases have something unread: read from the unread notifications, which the bell shares.
    this.unreadCases.start()
    // Opening a case is reading it: its unread notifications are marked read, so its title stops being bold.
    effect(() => {
      const caseId = this.activeCaseId()
      if (caseId && this.unreadCaseIds().has(caseId)) untracked(() => this.unreadCases.markCaseRead(caseId))
    })
  }

  // ---------------------------------------------------------------------------
  // Namespace
  // ---------------------------------------------------------------------------

  /** Asks which namespace a case lives in, once, and hands the answer to the effect that rewrites the URL. */
  private lookUpNamespaceOf(caseId: string): void {
    this.caseState
      .resolveCaseNamespace(caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((namespaceId) => this.caseNamespaceLookup.set({ caseId, namespaceId }))
  }

  /** Asks which project a case belongs to, once, and hands the answer to the effect that rewrites the URL. */
  private lookUpProjectOf(caseId: string): void {
    this.caseState
      .resolveCaseProject(caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((answer) => {
        if (answer) this.caseProjectLookup.set({ caseId, projectId: answer.projectId })
      })
  }

  protected onNamespaceSelected(ns: NamespaceListItem): void {
    this.selectedNamespace.set(ns)
    this.nsMenuOpen.set(false)
    this.router.navigate(['/agentos/home'], { queryParams: { ns: ns.id } })
  }

  protected onConfigureNamespace(): void {
    if (this.projectOnly()) return
    const nsId = this.selectedNamespace()?.id ?? this.namespaceId()
    this.nsMenuOpen.set(false)
    // It navigates away: the drawer, which may be where the picker was used, closes with it.
    this.mobileDrawerOpen.set(false)
    if (!nsId) return
    void this.router.navigate(['/agentos', nsId])
  }

  /**
   * Star or unstar a namespace for the current user. The list is patched at once and put back if the server refuses,
   * so the star never lags behind the click.
   */
  protected onNamespaceStarToggled(event: { id: string; starred: boolean }): void {
    const patch = (favorite: boolean): void =>
      this.namespaces.update((list) => list.map((ns) => (ns.id === event.id ? { ...ns, favorite } : ns)))
    patch(event.starred)
    const request = event.starred
      ? this.namespaceController.starNamespace(event.id)
      : this.namespaceController.unstarNamespace(event.id)
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      error: (err) => {
        patch(!event.starred)
        console.error(`[CaseShell] Failed to update star for namespace ${event.id}:`, err)
        alert('Could not update the favorite namespace. Please try again.')
      },
    })
  }

  protected toggleNsMenu(event?: Event): void {
    event?.stopPropagation()
    event?.preventDefault()
    this.nsMenuOpen.update((v) => !v)
  }

  protected closeNsMenu(event: Event): void {
    event.stopPropagation()
    this.nsMenuOpen.set(false)
  }

  /**
   * A click in a namespace section. Anything about the active namespace goes through the handlers the single list
   * already uses; anything about another namespace either navigates there (the namespace of the URL is the one that
   * becomes active) or goes through the sections service, which holds that namespace's list.
   */
  protected onSectionAction(action: NamespaceSectionAction): void {
    const namespaceId = action.namespaceId
    const isActive = namespaceId === this.namespaceId()
    const namespace = this.namespaces().find((item) => item.id === namespaceId)
    const failed = (what: string) => ({
      error: (err: unknown) => {
        console.error(`[CaseShell] Failed to ${what} in namespace ${namespaceId}:`, err)
        alert(`Could not ${what}. Please try again.`)
      },
    })

    switch (action.kind) {
      case 'toggle':
        if (!namespace) return
        this.sectionsState.setExpanded(
          namespaceId,
          !isSectionExpanded(namespace, this.namespaceId(), this.sectionsState.overrides())
        )
        return
      case 'create':
        this.router.navigate(['/agentos/home'], { queryParams: { ns: namespaceId } })
        return
      case 'star-namespace':
        this.onNamespaceStarToggled({ id: namespaceId, starred: action.starred })
        return
      case 'configure':
        void this.router.navigate(['/agentos', namespaceId])
        return
      case 'list-mode':
        if (isActive) this.onListModeChanged(action.mode)
        else if (namespace && caseListingFor(namespace) === AdminCaseListing.SWITCH) {
          this.sectionsState.setListMode(namespaceId, action.mode)
        }
        return
      case 'select-case':
        if (isActive) this.onCaseSelected(action.caseId)
        else this.router.navigate(['/agentos/home'], { queryParams: { ns: namespaceId, case: action.caseId } })
        return
      case 'create-sub-case':
        if (isActive) this.onSubCaseCreateRequested(action.parentCaseId)
        else {
          this.router.navigate(['/agentos/home'], {
            queryParams: { ns: namespaceId, parentCase: action.parentCaseId },
          })
        }
        return
      case 'star-case':
        if (isActive) this.onStarToggled({ id: action.caseId, starred: action.starred })
        else {
          this.sectionsState
            .setStarred(namespaceId, action.caseId, action.starred)
            .pipe(takeUntilDestroyed(this.destroyRef))
            .subscribe(failed('update the favorite'))
        }
        return
      case 'rename-case':
        if (isActive) this.onRenameRequested({ id: action.caseId, title: action.title })
        else {
          this.sectionsState
            .rename(namespaceId, action.caseId, action.title)
            .pipe(takeUntilDestroyed(this.destroyRef))
            .subscribe(failed('rename the case'))
        }
        return
      case 'delete-case':
        // The open case is always in the active namespace, so deleting elsewhere never takes it away.
        if (isActive) this.onDeleteRequested(action.caseId)
        else {
          this.sectionsState
            .delete(namespaceId, action.caseId)
            .pipe(takeUntilDestroyed(this.destroyRef))
            .subscribe({ error: (err) => console.error(`[CaseShell] Failed to delete case ${action.caseId}:`, err) })
        }
        return
      case 'kill-case':
        if (isActive) this.onKillRequested(action.caseId)
        else {
          this.sectionsState
            .kill(namespaceId, action.caseId)
            .pipe(takeUntilDestroyed(this.destroyRef))
            .subscribe(failed('stop the case'))
        }
        return
      case 'move-case':
        // Only the active namespace offers it: the dialog reads its cases and its projects.
        if (isActive) this.onMoveRequested(action.caseId)
        return
      case 'project':
        // The active section draws the full tree. Another namespace lists its projects to browse only: the name opens the
        // project there, and nothing else exists (no fold, no menu, no creation).
        if (isActive) this.onProjectAction(action.action)
        else if (action.action.kind === 'open-project') {
          this.router.navigate(['/agentos/home'], {
            queryParams: { ns: namespaceId, project: action.action.projectId },
          })
        }
        return
    }
  }

  // ---------------------------------------------------------------------------
  // Cases
  // ---------------------------------------------------------------------------

  protected onListModeChanged(mode: CaseListMode): void {
    // Only the SWITCH setting leaves the choice to the caller.
    if (!this.canSwitchListMode()) return
    this.caseState.setListMode(mode)
  }

  protected onCaseSelected(caseId: string): void {
    // A case of the "Recent" list opens at namespace level while a project is in view, and the other way round: the
    // place of the case decides, the place in view is only the default for a case the lists do not hold.
    const project = this.projectOfCase(caseId)
    this.router.navigate(['/agentos/home'], {
      queryParams: { ns: this.namespaceId(), ...(project ? { project } : {}), case: caseId },
    })
  }

  protected onCreateRequested(): void {
    // A caller who reads projects but not the namespace (a guest) creates no case: the button is not offered to them.
    if (this.projectOnly()) return
    this.router.navigate(['/agentos/home'], {
      queryParams: this.newCaseParams(),
    })
  }

  /**
   * Where "New case" opens: the namespace, and the project in view only when the caller may contribute to it. A caller who
   * cannot (a guest of the project) gets a namespace case: the server refuses a case in a project they cannot contribute to.
   * While the project is not loaded yet its rights are unknown: it is kept, the composer shows the read-only notice if it
   * turns out the caller cannot contribute, and the server refuses anyway.
   */
  private newCaseParams(): { ns: string | null; project?: string } {
    const project = this.projectId()
    const loaded = this.projectState.selectedProject()
    const cannotContribute = project !== null && loaded?.id === project && !this.projectState.canContribute()
    return { ns: this.namespaceId(), ...(project && !cannotContribute ? { project } : {}) }
  }

  protected onSubCaseCreateRequested(parentCaseId: string): void {
    this.mobileDrawerOpen.set(false)
    const project = this.projectOfCase(parentCaseId)
    this.router.navigate(['/agentos/home'], {
      queryParams: { ns: this.namespaceId(), ...(project ? { project } : {}), parentCase: parentCaseId },
    })
  }

  protected onDeleteRequested(caseId: string): void {
    const key = this.heldKeyOf(caseId)
    if (key !== null) {
      // A case of a list that is not the place in view: its list is the held one.
      this.projectCasesState
        .delete(key, caseId)
        .pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe({
          error: (err) => console.error(`[CaseShell] Failed to delete case ${caseId}:`, err),
        })
      return
    }
    // Worked out before the request: the reload that follows the delete replaces the list the chain is read from.
    const openCaseGoesAway = this.isSelfOrDescendant(this.activeCaseId(), caseId, this.cases())
    this.caseState
      .deleteCase(caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          if (openCaseGoesAway) {
            this.router.navigate(['/agentos/home'], { queryParams: this.placeParams() })
          }
        },
        error: (err) => {
          console.error(`[CaseShell] Failed to delete case ${caseId}:`, err)
        },
      })
  }

  /**
   * Whether [candidateId] is [ancestorId] itself or one of its sub-cases, at any depth: deleting a case deletes its
   * whole subtree, so the open case goes away with it. Walks `parentCaseId` up from the candidate; the visited set
   * keeps a malformed chain from looping.
   */
  private isSelfOrDescendant(candidateId: string | null, ancestorId: string, cases: Case[]): boolean {
    const visited = new Set<string>()
    let currentId = candidateId
    while (currentId && !visited.has(currentId)) {
      if (currentId === ancestorId) return true
      visited.add(currentId)
      currentId = cases.find((item) => item.id === currentId)?.parentCaseId ?? null
    }
    return false
  }

  /**
   * The "Continue in a new case…" dialog created the new case: close it and open that case, in its namespace (the one of
   * the source or another). The list of the target namespace is loaded by the shell on the navigation, like for any other
   * namespace switch.
   */
  protected onCaseContinued(created: Case): void {
    this.continueSourceId.set(null)
    // The banner must name the namespace: with no name to give, no offer is better than a wrong one.
    const namespaceName = this.namespaces().find((namespace) => namespace.id === created.namespaceId)?.name
    if (created.id && namespaceName) this.shareOffer.set({ caseId: created.id, namespaceName })
    // A project case continued in its own namespace stays in its project: open it there, not at the namespace level.
    const project = (created as CaseWithProject).projectId ?? null
    void this.router.navigate(['/agentos/home'], {
      queryParams: { ns: created.namespaceId, ...(project ? { project } : {}), case: created.id },
    })
  }

  /** The offer was taken (the share panel opened) or declined: it is not made again. */
  protected onShareOfferClosed(): void {
    this.shareOffer.set(null)
  }

  /** Stop (kill) a case from the list. The case stays in the list as KILLED and can be reopened. */
  protected onKillRequested(caseId: string): void {
    const key = this.heldKeyOf(caseId)
    const request = key === null ? this.caseState.killCase(caseId) : this.projectCasesState.kill(key, caseId)
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      error: (err) => {
        console.error(`[CaseShell] Failed to stop case ${caseId}:`, err)
        alert('Could not stop the case. Please try again.')
      },
    })
  }

  protected onStarToggled(event: { id: string; starred: boolean }): void {
    const key = this.heldKeyOf(event.id)
    const request =
      key === null
        ? this.caseState.setStarred(event.id, event.starred)
        : this.projectCasesState.setStarred(key, event.id, event.starred)
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      error: (err) => {
        console.error(`[CaseShell] Failed to update star for case ${event.id}:`, err)
        alert('Could not update the favorite. Please try again.')
      },
    })
  }

  /**
   * Persist a rename requested from the drawer. The drawer has already validated the title and
   * closed its editor; the new title is applied optimistically by the service and reverted here
   * on failure, so there is nothing to confirm and nowhere to navigate.
   */
  protected onRenameRequested(event: { id: string; title: string }): void {
    const key = this.heldKeyOf(event.id)
    const request =
      key === null
        ? this.caseState.renameCase(event.id, event.title)
        : this.projectCasesState.rename(key, event.id, event.title)
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      error: (err) => {
        console.error(`[CaseShell] Failed to rename case ${event.id}:`, err)
        alert('Could not rename the case. Please try again.')
      },
    })
  }

  /**
   * Persist field updates (title and/or runCostThreshold) requested from the chat header.
   * Applied optimistically by the service; reverted on failure.
   */
  protected onCaseUpdateRequested(event: { id: string; title?: string; runCostThreshold?: number | null }): void {
    this.caseState
      .updateCaseFields(event.id, {
        title: event.title,
        // Convert null ("clear the threshold") to undefined (Case type doesn't carry null)
        runCostThreshold: event.runCostThreshold ?? undefined,
      })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        error: (err) => {
          console.error(`[CaseShell] Failed to update case ${event.id}:`, err)
          alert('Could not save the changes. Please try again.')
        },
      })
  }

  // ---------------------------------------------------------------------------
  // Navigation
  // ---------------------------------------------------------------------------

  protected navigateHome(): void {
    const nsId = this.namespaceId()
    this.router.navigate(['/agentos/home'], nsId ? { queryParams: this.placeParams() } : {})
  }

  protected collapseSidebar(): void {
    this.sidebarOpen.set(false)
    localStorage.setItem('agentos.sidebar.open', 'false')
  }

  protected expandSidebar(): void {
    this.sidebarOpen.set(true)
    localStorage.setItem('agentos.sidebar.open', 'true')
  }

  protected onMenuNavigate(path: string): void {
    this.menuOpen.set(false)
    this.router.navigate([path])
  }

  // ---------------------------------------------------------------------------
  // User menu
  // ---------------------------------------------------------------------------

  protected toggleMenu(event?: MouseEvent): void {
    event?.stopPropagation()
    event?.preventDefault()
    this.menuOpen.update((v) => !v)
  }

  protected closeMenu(event: Event): void {
    event.stopPropagation()
    this.menuOpen.set(false)
  }

  protected onMenuToggleTheme(): void {
    this.menuOpen.set(false)
    // A light-only variant has nothing to switch to: leave the stored mode alone.
    if (!this.canToggleMode()) return
    const next: ThemeMode = this.isDark() ? 'light' : 'dark'
    this.themePort.setTheme({ variant: this.themeVariant(), mode: next })
  }

  protected onMenuThemeVariantChanged(variant: string): void {
    this.menuOpen.set(false)
    if (!isThemeVariant(variant)) return
    const current = this.themePort.theme()
    this.themePort.setTheme({ variant, mode: current.mode })
  }

  protected onMenuToggleToolCalls(): void {
    this.menuOpen.set(false)
    this.showToolCalls.update((v) => {
      const next = !v
      localStorage.setItem(CaseShellComponent.SHOW_TOOL_CALLS_KEY, String(next))
      return next
    })
  }

  // ---------------------------------------------------------------------------
  // Mobile drawer
  // ---------------------------------------------------------------------------

  protected toggleMobileDrawer(): void {
    // The namespace menu is shared by the top bar and the drawer: it never stays open across the drawer.
    this.nsMenuOpen.set(false)
    this.mobileDrawerOpen.update((v) => !v)
  }

  protected onMobileCaseSelect(caseId: string): void {
    this.mobileDrawerOpen.set(false)
    this.onCaseSelected(caseId)
  }

  protected onMobileCreateCase(): void {
    this.mobileDrawerOpen.set(false)
    this.onCreateRequested()
  }

  /**
   * The tree of the mobile drawer: what navigates closes the drawer, folding a node does not, and neither do the entries of
   * a project menu that change it in place (favorite, archive, copying the link).
   */
  protected onMobileProjectAction(action: ProjectTreeAction): void {
    const inPlace =
      action.kind === 'toggle' ||
      (action.kind === 'project-menu' && ['favorite', 'archive', 'unarchive', 'copyLink'].includes(action.key))
    if (!inPlace) this.mobileDrawerOpen.set(false)
    this.onProjectAction(action)
  }

  /** Actions of the namespace sections of the mobile drawer ('All at once'): the ones that navigate close the drawer. */
  protected onMobileSectionAction(action: NamespaceSectionAction): void {
    const navigating: NamespaceSectionAction['kind'][] = [
      'select-case',
      'create',
      'create-sub-case',
      'configure',
      'move-case',
      'project',
    ]
    // Folding a project node stays in the drawer: it navigates nowhere.
    const folding = action.kind === 'project' && action.action.kind === 'toggle'
    if (!folding && navigating.includes(action.kind)) this.mobileDrawerOpen.set(false)
    this.onSectionAction(action)
  }

  // ---------------------------------------------------------------------------
  // Sidebar resize
  // ---------------------------------------------------------------------------

  private readonly hostEl = inject(ElementRef<HTMLElement>)

  /**
   * Start a drag session to resize the sidebar.
   *
   * Strategy: manipulate the sidebar DOM width directly during the drag
   * (zero Angular change detection overhead), then commit to the signal
   * on mouseup so the rest of the app re-renders only once.
   */
  protected onResizeStart(event: MouseEvent): void {
    event.preventDefault()

    const startX = event.clientX
    const startWidth = this.sidebarWidth()
    const minWidth = CaseShellComponent.MIN_SIDEBAR_WIDTH
    const maxWidth = Math.max(minWidth, Math.floor(window.innerWidth * 0.5))

    // Grab the sidebar element directly — avoids going through Angular bindings
    const sidebarEl = this.hostEl.nativeElement.querySelector(
      'agentos-shell-sidebar > .shell-sidebar'
    ) as HTMLElement | null

    // Disable CSS transition during drag for immediate feedback
    if (sidebarEl) sidebarEl.style.transition = 'none'

    // Prevent text selection while dragging
    document.body.style.userSelect = 'none'
    document.body.style.cursor = 'col-resize'

    let currentWidth = startWidth

    const onMove = (e: MouseEvent): void => {
      const delta = e.clientX - startX
      currentWidth = Math.max(minWidth, Math.min(maxWidth, startWidth + delta))
      // Direct DOM mutation — no Angular involvement
      if (sidebarEl) sidebarEl.style.width = `${currentWidth}px`
    }

    const onUp = (): void => {
      document.removeEventListener('mousemove', onMove)
      document.removeEventListener('mouseup', onUp)

      // Restore styles
      document.body.style.userSelect = ''
      document.body.style.cursor = ''
      if (sidebarEl) sidebarEl.style.transition = ''

      // Commit final value to signal — single re-render + localStorage persist
      this.sidebarWidth.set(currentWidth)
    }

    document.addEventListener('mousemove', onMove)
    document.addEventListener('mouseup', onUp)
  }
}
