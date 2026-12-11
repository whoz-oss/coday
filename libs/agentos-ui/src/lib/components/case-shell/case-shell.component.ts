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
import { AdminCaseListing, Case, NamespaceControllerService, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import type { MyProjectItem, ProjectListItem } from '@whoz-oss/agentos-api-client'
import type { CaseWithProject } from '@whoz-oss/agentos-api-client'
import { catchError, debounceTime, filter, map, merge, of, pairwise, skip } from 'rxjs'
import { CaseChatComponent } from '../case-chat/case-chat.component'
import { CaseHomeComponent } from '../case-home/case-home.component'
import { ContinueCaseDialogComponent } from '../continue-case-dialog/continue-case-dialog.component'
import { NewProjectDialogComponent } from '../new-project-dialog/new-project-dialog.component'
import { MoveCaseDialogComponent } from '../move-case-dialog/move-case-dialog.component'
import type { ProjectListAction } from './project-list/project-list.component'
import { continueTargets } from '../continue-case-dialog/continue-case-targets'
import { compareNamespaceNames, visibleNamespaces, NamespaceVisibility } from './namespace-visibility'
import {
  isThemeVariant,
  prefersDarkScheme,
  resolveEffectiveMode,
  supportsModeSwitch,
  THEME_PORT,
  ThemeMode,
} from '../../services/theme.service'
import { UserStateService } from '../../services/user-state.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { CaseListMode, CaseStateService } from '../../services/case-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { ExchangeStateService } from '../../services/exchange-state.service'
import { GlobalStreamService } from '../../services/global-stream.service'
import { NotificationInboxStateService } from '../../services/notification-inbox-state.service'
import { ShellContextService } from '../../services/shell-context.service'
import { NamespaceStateService } from '@whoz-oss/agentos-dataflow'
import { AvatarComponent } from '@whoz-oss/design-system'
import { NamespaceSectionsStateService } from '../../services/namespace-sections-state.service'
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
    NewProjectDialogComponent,
    MoveCaseDialogComponent,
    ShellSidebarComponent,
    ShellTopbarMobileComponent,
    ShellCaseSwitcherMobileComponent,
    ShellUserMenuComponent,
  ],
  // One instance per shell: it holds the case lists of the sidebar sections, and follows the shell's lifetime.
  providers: [NamespaceSectionsStateService],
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

  /** Admin of the platform or of the current namespace: allowed to open the namespace settings. */
  protected readonly canConfigureNamespace = computed(() => {
    if (this.isAdmin()) return true
    const namespaceRole = this.namespaces().find((namespace) => namespace.id === this.namespaceId())?.role
    return namespaceRole === 'ADMIN' || namespaceRole === 'SUPER-ADMIN'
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
    return this.canConfigureNamespace() || caseRole === 'ADMIN'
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

  /** The root case the "Move to…" dialog is open on, or null when it is closed. */
  protected readonly moveCaseId = signal<string | null>(null)
  protected readonly moveCaseTitle = computed(() => {
    const id = this.moveCaseId()
    return id ? (this.cases().find((item) => item.id === id)?.title ?? '') : ''
  })
  protected readonly moveCaseProjectId = computed(() => {
    const id = this.moveCaseId()
    const found = id ? (this.cases().find((item) => item.id === id) as CaseWithProject | undefined) : undefined
    return found?.projectId ?? null
  })

  /**
   * Whether the rows of the case list offer "Move to…": an admin of the namespace, the only one the server lets move a
   * case. A guest of a project (project-only mode) is none.
   */
  protected readonly canMoveCases = computed(() => !this.projectOnly() && this.canConfigureNamespace())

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

  /** A click in the "Projects" group of the sidebar: navigation stays in the namespace, the project is a query param. */
  protected onProjectAction(action: ProjectListAction): void {
    const ns = this.namespaceId()
    if (!ns) return
    switch (action.kind) {
      case 'select':
        this.router.navigate(['/agentos/home'], { queryParams: { ns, project: action.projectId } })
        return
      case 'namespace':
        this.router.navigate(['/agentos/home'], { queryParams: { ns } })
        return
      case 'create':
        this.newProjectOpen.set(true)
        return
      case 'configure':
        void this.router.navigate(['/agentos/projects', action.projectId])
        return
    }
  }

  /** The project was created: close the dialog and open it, its creator being its admin. */
  protected onProjectCreated(project: { id: string }): void {
    this.newProjectOpen.set(false)
    const ns = this.namespaceId()
    if (ns) this.router.navigate(['/agentos/home'], { queryParams: { ns, project: project.id } })
  }

  // ---------------------------------------------------------------------------
  // Namespace sections ("All at once")
  // ---------------------------------------------------------------------------

  /** Whether the caller may open the settings of a namespace: a platform admin, or an admin of that namespace. */
  private canConfigure(namespace: { role?: string }): boolean {
    return this.isAdmin() || namespace.role === 'ADMIN' || namespace.role === 'SUPER-ADMIN'
  }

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
   * The list the active section shows. `cases` is cleared on a namespace switch, so it only counts once
   * CaseStateService says it holds the list of the active namespace; until then the section keeps the last list known for
   * it (cached while it was a non-active section), or null ("Loading…") when there is none. Never `[]` for a namespace
   * whose list has simply not arrived: that would blank the section ("No cases yet…") on every switch.
   */
  private readonly activeCases = computed<Case[] | null>(() => {
    const namespaceId = this.namespaceId()
    if (!namespaceId) return null
    if (this.caseState.listedNamespaceId() === namespaceId) return this.cases()
    return this.sectionsState.casesOf(namespaceId)
  })

  /**
   * What the sidebar draws in "All at once" mode. The active section reads the lists of CaseStateService, which the
   * open chat keeps live; the others read NamespaceSectionsStateService, and only once expanded.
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
        canConfigure: this.canConfigure(namespace),
        canSwitchListMode: listing === AdminCaseListing.SWITCH,
        listMode: active
          ? this.effectiveListMode()
          : (forcedListModeFor(listing) ?? this.sectionsState.listModeOf(namespace.id)),
      }
    })
  })

  /** A search is running and some of the lists it needs have not arrived: "no match" would be premature. */
  protected readonly searchLoading = computed(
    () => this.searchQuery() !== '' && this.sections().some((section) => section.expanded && section.cases === null)
  )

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

    // Follow the list of the active namespace (live patches included), for the hand-over below. A list marked as
    // listed is always of the mode in force: a change of mode resets it until the new list arrives.
    effect(() => {
      const listed = this.caseState.listedNamespaceId()
      const cases = this.caseState.cases()
      const mode = this.caseState.listMode()
      if (listed !== null && listed === this.namespaceId()) this.lastActiveList = { namespaceId: listed, cases, mode }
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
    const nsId = this.selectedNamespace()?.id ?? this.namespaceId()
    this.nsMenuOpen.set(false)
    // It navigates away: the drawer, which may be where the picker was used, closes with it.
    this.mobileDrawerOpen.set(false)
    if (!nsId) return
    void this.router.navigate(['/agentos', nsId, 'edit'])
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
        void this.router.navigate(['/agentos', namespaceId, 'edit'])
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
        // Only the active section draws the group: the projects loaded are those of the namespace of the URL.
        if (isActive) this.onProjectAction(action.action)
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
    this.router.navigate(['/agentos/home'], {
      queryParams: { ...this.placeParams(), case: caseId },
    })
  }

  protected onCreateRequested(): void {
    this.router.navigate(['/agentos/home'], {
      queryParams: this.placeParams(),
    })
  }

  protected onSubCaseCreateRequested(parentCaseId: string): void {
    this.mobileDrawerOpen.set(false)
    this.router.navigate(['/agentos/home'], {
      queryParams: { ...this.placeParams(), parentCase: parentCaseId },
    })
  }

  protected onDeleteRequested(caseId: string): void {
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
    void this.router.navigate(['/agentos/home'], { queryParams: { ns: created.namespaceId, case: created.id } })
  }

  /** The offer was taken (the share panel opened) or declined: it is not made again. */
  protected onShareOfferClosed(): void {
    this.shareOffer.set(null)
  }

  /** Stop (kill) a case from the list. The case stays in the list as KILLED and can be reopened. */
  protected onKillRequested(caseId: string): void {
    this.caseState
      .killCase(caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        error: (err) => {
          console.error(`[CaseShell] Failed to stop case ${caseId}:`, err)
          alert('Could not stop the case. Please try again.')
        },
      })
  }

  protected onStarToggled(event: { id: string; starred: boolean }): void {
    this.caseState
      .setStarred(event.id, event.starred)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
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
    this.caseState
      .renameCase(event.id, event.title)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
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
    if (navigating.includes(action.kind)) this.mobileDrawerOpen.set(false)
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
