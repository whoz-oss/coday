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
import { catchError, debounceTime, filter, fromEvent, map, merge, of, pairwise, skip } from 'rxjs'
import { CaseChatComponent } from '../case-chat/case-chat.component'
import { CaseHomeComponent } from '../case-home/case-home.component'
import { ContinueCaseDialogComponent } from '../continue-case-dialog/continue-case-dialog.component'
import { continueTargets } from '../continue-case-dialog/continue-case-targets'
import { compareNamespaceNames } from './namespace-menu/namespace-menu'
import { isSharedWithMe, SHARED_WITH_ME_NS } from '../../services/shared-with-me'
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
import { GlobalStreamService } from '../../services/global-stream.service'
import { ShellContextService } from '../../services/shell-context.service'
import { NamespaceStateService } from '@whoz-oss/agentos-dataflow'
import { AvatarComponent } from '@whoz-oss/design-system'
import { NamespaceSectionsStateService } from '../../services/namespace-sections-state.service'
import { UnreadCasesStateService } from '../../services/unread-cases-state.service'
import { NamespaceSectionAction, NamespaceSectionView } from './namespace-sections/namespace-sections.component'
import { buildNamespaceGroups, sidebarNamespaces } from './namespace-sections/namespace-order'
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
 *
 * `?ns=shared` is not a namespace but the "Shared with me" view: the cases other people shared with the user, across
 * namespaces. The chat then takes the namespace of the case, never the one of the URL (see [chatNamespaceId]).
 */
@Component({
  selector: 'agentos-case-shell',
  imports: [
    AvatarComponent,
    CaseWorkspaceComponent,
    CaseChatComponent,
    CaseHomeComponent,
    ContinueCaseDialogComponent,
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
  private readonly globalStream = inject(GlobalStreamService)
  protected readonly workspaceService = inject(CaseWorkspaceService)
  private readonly namespaceState = inject(NamespaceStateService)
  private readonly shellContext = inject(ShellContextService)
  private readonly sectionsState = inject(NamespaceSectionsStateService)
  private readonly unreadCases = inject(UnreadCasesStateService)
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

  /** Whether the namespace dropdown is open */
  protected readonly nsMenuOpen = signal(false)

  /** Whether the desktop sidebar is expanded — persisted in localStorage */
  protected readonly sidebarOpen = signal(localStorage.getItem('agentos.sidebar.open') !== 'false')

  /** Whether the mobile case drawer is open */
  protected readonly mobileDrawerOpen = signal(false)

  private static readonly SHOW_TOOL_CALLS_KEY = 'agentos.case-chat.showToolCalls'

  /** Global toggle for tool calls — visible by default and persisted in localStorage. */
  protected readonly showToolCalls = signal(localStorage.getItem(CaseShellComponent.SHOW_TOOL_CALLS_KEY) !== 'false')

  /** Whether to show the namespace picker (admin or multiple namespaces), or keep a way back from Shared with me. */
  protected readonly showNsPicker = computed(
    () => this.isAdmin() || this.namespaces().length > 1 || this.isSharedView()
  )

  /**
   * "All at once": the user opted in and has a namespace choice (admin or multiple namespaces). The Shared with me
   * route can keep the picker available as a way back, but does not by itself enable this mode.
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

  /**
   * The search that goes through every namespace: the text of the search box, in "All at once" mode, on the expanded
   * sidebar, once it is long enough (see [searchQueryOf]). Empty otherwise: the compact rail only filters the active
   * namespace, and a closed sidebar searches nothing.
   */
  private readonly searchQuery = computed(() =>
    this.allNamespacesMode() && this.sidebarOpen() && !this.sidebarCompact() ? searchQueryOf(this.sidebarFilter()) : ''
  )

  // ---------------------------------------------------------------------------
  // Query param streams
  // ---------------------------------------------------------------------------

  private readonly namespaceId$ = this.route.queryParams.pipe(map((p) => (p['ns'] as string) ?? null))

  private readonly _namespaceIdRaw = toSignal(this.namespaceId$)
  protected readonly namespaceId = computed(() => this._namespaceIdRaw() ?? null)

  /** Whether the "Shared with me" view is open (`?ns=shared`): not a namespace, its list is the caller's shared cases. */
  protected readonly isSharedView = computed(() => isSharedWithMe(this.namespaceId()))

  private readonly _activeCaseIdRaw = toSignal(this.route.queryParams.pipe(map((p) => (p['case'] as string) ?? null)))
  protected readonly activeCaseId = computed(() => this._activeCaseIdRaw() ?? null)

  private readonly _parentCaseIdRaw = toSignal(
    this.route.queryParams.pipe(map((p) => (p['parentCase'] as string) ?? null))
  )
  protected readonly parentCaseId = computed(() => this._parentCaseIdRaw() ?? null)

  /** True on the home composer of a top-level case: "New case" would navigate to the screen already shown. */
  protected readonly isOnNewCaseComposer = computed(() => !this.activeCaseId() && !this.parentCaseId())

  // ---------------------------------------------------------------------------
  // Data
  // ---------------------------------------------------------------------------

  /** Cases from the state service (loaded via /mine — direct ADMIN/MEMBER edge only). */
  protected readonly cases = this.caseState.cases

  /** Shared cases stay alongside the active namespace list in "All at once" mode. */
  protected readonly sharedCasesForSidebar = computed(() =>
    this.isSharedView() ? this.cases() : this.caseState.sharedCases()
  )

  /**
   * Writable (not a toSignal) so that a star can be applied at once, before the server answers.
   *
   * A source that errors would make a toSignal THROW on read, and the template reads it: one failed request
   * (AgentOS booting, a 401/502 through the proxy) would abort the whole shell render, i.e. a blank page.
   * Degrade to an empty list instead (the home composer still renders).
   */
  protected readonly namespaces = signal<NamespaceListItem[]>([])

  /** True once the namespace list answered, successfully or not: before that, an unknown `?ns` may just be unlisted yet. */
  private readonly namespacesLoaded = signal(false)

  /** True when the namespace list could not be loaded: it then says nothing about which namespaces the user can see. */
  private readonly namespacesFailed = signal(false)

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

  /** The namespaces the open case can be continued in: personal first, the namespace of the case left out. */
  protected readonly continueTargets = computed(() =>
    continueTargets(this.namespaces(), this.chatNamespaceId() ?? this.namespaceId())
  )

  /** "Continue in…" is offered to who can write the case, when there is another namespace to go to. */
  protected readonly canContinueActiveCase = computed(
    () => this.canWriteActiveCase() && this.continueTargets().length > 0
  )

  /** The case the "Continue in…" dialog is open on, or null when it is closed. */
  protected readonly continueSourceId = signal<string | null>(null)

  // ---------------------------------------------------------------------------
  // Cases opened without namespace access (deep links, "Shared with me")
  // ---------------------------------------------------------------------------

  /**
   * The case read through `CaseStateService.getCase` to learn its namespace, or `case: null` when that answered an
   * error (not found, or hidden). Kept with its id: it only counts for the case on display.
   */
  private readonly resolved = signal<{ caseId: string; case: Case | null } | null>(null)
  private readonly resolvedActive = computed(() => {
    const resolved = this.resolved()
    return resolved && resolved.caseId === this.activeCaseId() ? resolved : null
  })

  /**
   * The (namespace, case) pair a deep link was resolved for, the case the shared view last read, and the case last seen
   * in the shared list: each is acted on once, so that nothing loops.
   */
  private deepLinkKey: string | null = null
  private sharedResolutionKey: string | null = null

  /**
   * A link to a case of a namespace that is not in the list of the user (a guest's case, typically, who may have no
   * namespace at all): which namespace the case is in, and so where to open it, is for the server to say. Only known
   * once the namespace list answered, and not when it failed to load (it then says nothing).
   */
  private readonly deepLinkPending = computed(() => {
    const nsId = this.namespaceId()
    return (
      this.namespacesLoaded() &&
      !this.namespacesFailed() &&
      !!nsId &&
      !!this.activeCaseId() &&
      !isSharedWithMe(nsId) &&
      !this.namespaces().some((ns) => ns.id === nsId)
    )
  })

  // ---------------------------------------------------------------------------
  // Namespace sections ("All at once")
  // ---------------------------------------------------------------------------

  /** Whether the caller may open the settings of a namespace: a platform admin, or an admin of that namespace. */
  private canConfigure(namespace: { role?: string }): boolean {
    return this.isAdmin() || namespace.role === 'ADMIN' || namespace.role === 'SUPER-ADMIN'
  }

  /**
   * The namespaces of the "All at once" sidebar: every one for a regular user, the pinned ones (personal, starred, open)
   * plus those a search names for a platform admin, whose list is the whole platform (see [sidebarNamespaces]).
   */
  private readonly sidebarNamespaceSplit = computed(() =>
    this.allNamespacesMode()
      ? sidebarNamespaces(this.namespaces(), this.namespaceId(), this.searchQuery())
      : { shown: [], hidden: [] }
  )

  /** The namespaces left out of the sections, counted on their "N more namespaces" line. */
  protected readonly hiddenNamespaces = computed(() => this.sidebarNamespaceSplit().hidden)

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
   * Whether the list of the cases of `?ns` may be asked of the server: the "Shared with me" view always, any other
   * namespace only once the namespace list has answered, and then only a namespace of that list. Never a namespace
   * nobody vouched for, which a guest would be refused (403): not while the list loads, not for the unlisted namespace
   * of a link. A list that failed, or came back empty on a URL without a case, vouches for nothing and refuses
   * nothing: the list is asked as it always was.
   */
  private readonly mayLoadCaseList = computed(() => {
    const nsId = this.namespaceId()
    if (!nsId) return false
    if (isSharedWithMe(nsId)) return true
    if (!this.namespacesLoaded()) return false
    const list = this.namespaces()
    if (list.some((ns) => ns.id === nsId)) return true
    return (list.length === 0 || this.namespacesFailed()) && !this.deepLinkPending()
  })

  /**
   * The namespace the chat works in: the one of the open case, never the pseudo-namespace of the URL.
   * - "Shared with me": the namespace of the case, from the list or from its own request; null until known.
   * - Before the namespace list has answered: null, since the namespace of the URL may be one the user cannot see.
   * - A deep link to an unlisted namespace: null until the case says where it is, and still null once it did: the
   *   navigation that follows moves the URL to the right `?ns`, and only then is the chat created, so that it never
   *   keeps the unlisted namespace as the one of its address. If the case cannot be read, the namespace of the URL as
   *   ever (the chat shows its usual notice).
   * - Otherwise the namespace of the URL.
   */
  protected readonly chatNamespaceId = computed<string | null>(() => {
    if (this.isSharedView()) {
      const listed = this.cases().find((item) => item.id === this.activeCaseId())
      return listed?.namespaceId ?? this.resolvedActive()?.case?.namespaceId ?? null
    }
    if (!this.namespacesLoaded()) return null
    if (this.deepLinkPending()) {
      const resolved = this.resolvedActive()
      return resolved !== null && resolved.case === null ? this.namespaceId() : null
    }
    return this.namespaceId()
  })

  /** In "Shared with me": the open case is neither listed nor readable, e.g. the share was revoked. */
  protected readonly sharedCaseGone = computed(
    () =>
      this.isSharedView() &&
      !!this.activeCaseId() &&
      this.chatNamespaceId() === null &&
      this.resolvedActive()?.case === null
  )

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
        cases: active ? this.cases() : open ? this.sectionsState.casesOf(namespace.id) : null,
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
   * The offer to share the case that "Continue in…" just created, with the name of the namespace it lives in. Held in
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

  constructor() {
    this.namespaceController
      .listAllNamespace()
      .pipe(
        catchError((err) => {
          console.error('[CaseShell] Failed to load namespaces', err)
          this.namespacesFailed.set(true)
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
    toObservable(this.activeCaseId)
      .pipe(pairwise(), takeUntilDestroyed(this.destroyRef))
      .subscribe(([previous, current]) => {
        const offer = this.shareOffer()
        if (offer && previous === offer.caseId && current !== offer.caseId) this.shareOffer.set(null)
      })

    effect((cleanup) => {
      const namespaceId = this.selectedNamespace()?.id
      if (!namespaceId) return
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
    effect(() => {
      const nsList = this.namespaces()
      const nsId = this.namespaceId()
      // "Shared with me" is no namespace: none is selected, and nothing is redirected nor sent to the server.
      if (isSharedWithMe(nsId)) {
        this.selectedNamespace.set(null)
        return
      }
      if (!nsList.length) return
      this.shellContext.rememberNamespaceNames(nsList)
      const defaultNamespace = nsList.find((ns) => ns.personal) ?? [...nsList].sort(compareNamespaceNames)[0]

      if (nsId) {
        const found = nsList.find((ns) => ns.id === nsId)
        const next = found ?? defaultNamespace ?? null
        // Keep the current object when the namespace did not change: a star patches the list, and a new object here
        // would restart the effects that follow the selected namespace (the workspace watch).
        this.selectedNamespace.update((current) => (current?.id === next?.id ? current : next))
        // Sync into the shared service so other parts of the app (e.g. ShellTopbarComponent)
        // can read the current namespace without needing the query param.
        this.namespaceState.selectNamespace(nsId)
      } else {
        if (defaultNamespace?.id) {
          this.router.navigate(['/agentos/home'], { queryParams: { ns: defaultNamespace.id }, replaceUrl: true })
        }
      }
    })

    // Load the list, then watch the invalidations of this namespace. They ride the aggregated
    // stream, which one tab holds for the whole browser: a stream per namespace and per tab spent
    // a connection out of the six a browser grants per origin (#1616).
    // Live refreshes go through CaseStateService.refreshCases, which follows the current list mode.
    effect((cleanup) => {
      const nsId = this.namespaceId()
      // Never ask for the list of a namespace nobody vouched for: a guest's link to an unlisted namespace would be
      // refused. The deep link effect below moves such a view to the right place first.
      if (!nsId || !this.mayLoadCaseList()) return

      this.caseState.loadCases(nsId)
      // "Shared with me" has no namespace invalidation to follow: it reloads when the stream (re)connects, and when
      // the window gets the focus back, which is when a share granted or revoked meanwhile is worth seeing.
      if (isSharedWithMe(nsId)) {
        const sharedRefresh = merge(this.globalStream.connected$, fromEvent(window, 'focus')).subscribe(() =>
          this.caseState.refreshCases(nsId)
        )
        cleanup(() => sharedRefresh.unsubscribe())
        return
      }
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

    // Keep the global section fresh without replacing the list held for the active namespace. The dedicated shared view
    // uses the regular list loader above, so this separate request only runs while namespace sections are displayed.
    effect((cleanup) => {
      if (!this.allNamespacesMode() || this.isSharedView()) return
      this.caseState.refreshSharedCases()
      const subscription = merge(this.globalStream.connected$, fromEvent(window, 'focus')).subscribe(() =>
        this.caseState.refreshSharedCases()
      )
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

    // A link to a case of a namespace the user cannot see: ask the case where it is. In a namespace of the list, go
    // there; otherwise the case was shared with the user, who finds it in "Shared with me". Once per link.
    effect(() => {
      if (!this.deepLinkPending()) return
      const nsId = this.namespaceId()!
      const caseId = this.activeCaseId()!
      untracked(() => {
        const key = `${nsId}|${caseId}`
        if (this.deepLinkKey === key) return
        this.deepLinkKey = key
        this.resolved.set(null)
        this.fetchCase(caseId, (found) => {
          const listed = this.namespaces().some((ns) => ns.id === found.namespaceId)
          // The shared view is about to open on this very case, already read: it needs no second reading.
          if (!listed) this.sharedResolutionKey = found.id ?? caseId
          void this.router.navigate(['/agentos/home'], {
            queryParams: { ns: listed ? found.namespaceId : SHARED_WITH_ME_NS, case: found.id },
            replaceUrl: true,
          })
        })
      })
    })

    // "Shared with me" on a case that is not in the list, a link typically, or one that just left it (share revoked,
    // case deleted): read it for its namespace, or for the not-found message. Tracks the list, so that a case that
    // disappears is read once more; once per disappearance, never in a loop.
    effect(() => {
      const caseId = this.activeCaseId()
      const listed = this.cases().some((item) => item.id === caseId)
      if (!this.isSharedView() || !caseId) return
      untracked(() => {
        if (listed) {
          // Back in the list (or never out of it): a later disappearance is a new one.
          if (this.sharedResolutionKey === caseId) this.sharedResolutionKey = null
          return
        }
        if (this.sharedResolutionKey === caseId) return
        this.sharedResolutionKey = caseId
        this.fetchCase(caseId)
      })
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
          this.sectionsState.hold(namespaceId, forced)
          this.heldSections.add(namespaceId)
        }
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

  /** Reads a case, to learn its namespace; [onFound] runs once it is known. An error is remembered as "not readable". */
  private fetchCase(caseId: string, onFound?: (found: Case) => void): void {
    this.caseState
      .getCase(caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (found) => {
          this.resolved.set({ caseId, case: found })
          onFound?.(found)
        },
        error: () => this.resolved.set({ caseId, case: null }),
      })
  }

  // ---------------------------------------------------------------------------
  // Namespace
  // ---------------------------------------------------------------------------

  protected onNamespaceSelected(ns: NamespaceListItem): void {
    this.selectedNamespace.set(ns)
    this.nsMenuOpen.set(false)
    this.router.navigate(['/agentos/home'], { queryParams: { ns: ns.id } })
  }

  /** The "Shared with me" entry of the picker: the view of the cases other people shared with the user. */
  protected onSharedSelected(): void {
    this.nsMenuOpen.set(false)
    this.router.navigate(['/agentos/home'], { queryParams: { ns: SHARED_WITH_ME_NS } })
  }

  /** Open a row from the global section using the guarded pseudo-namespace route. */
  protected onSharedCaseSelected(caseId: string): void {
    this.mobileDrawerOpen.set(false)
    this.router.navigate(['/agentos/home'], { queryParams: { ns: SHARED_WITH_ME_NS, case: caseId } })
  }

  protected onConfigureNamespace(): void {
    const nsId = this.selectedNamespace()?.id ?? this.namespaceId()
    this.nsMenuOpen.set(false)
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
    switch (action.kind) {
      case 'select-shared-view':
        this.onSharedSelected()
        return
      case 'select-shared-case':
        this.onSharedCaseSelected(action.caseId)
        return
      case 'star-shared-case':
        this.onStarToggled({ id: action.caseId, starred: action.starred })
        return
      case 'rename-shared-case':
        this.onRenameRequested({ id: action.caseId, title: action.title })
        return
      case 'delete-shared-case':
        this.onSharedDeleteRequested(action.caseId)
        return
      case 'kill-shared-case':
        this.onKillRequested(action.caseId)
        return
    }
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
      queryParams: { ns: this.namespaceId(), case: caseId },
    })
  }

  protected onCreateRequested(): void {
    // "Shared with me" is not a namespace: there is nowhere to create a case.
    if (this.isSharedView()) return
    this.router.navigate(['/agentos/home'], {
      queryParams: { ns: this.namespaceId() },
    })
  }

  protected onSubCaseCreateRequested(parentCaseId: string): void {
    if (this.isSharedView()) return
    this.mobileDrawerOpen.set(false)
    this.router.navigate(['/agentos/home'], {
      queryParams: { ns: this.namespaceId(), parentCase: parentCaseId },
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
            this.router.navigate(['/agentos/home'], { queryParams: { ns: this.namespaceId() } })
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
   * The "Continue in…" dialog created the new case: close it and open that case, in its namespace. The list of the
   * target namespace is loaded by the shell on the navigation, like for any other namespace switch.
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
    this.router.navigate(['/agentos/home'], nsId ? { queryParams: { ns: nsId } } : {})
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

  /** Delete from the global shared list and leave the shared view if its open case disappears. */
  private onSharedDeleteRequested(caseId: string): void {
    const openCaseGoesAway = this.isSelfOrDescendant(this.activeCaseId(), caseId, this.sharedCasesForSidebar())
    this.caseState
      .deleteCase(caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          if (openCaseGoesAway) {
            this.router.navigate(['/agentos/home'], { queryParams: { ns: SHARED_WITH_ME_NS } })
          }
        },
        error: (err) => console.error(`[CaseShell] Failed to delete shared case ${caseId}:`, err),
      })
  }

  // ---------------------------------------------------------------------------
  // Mobile drawer
  // ---------------------------------------------------------------------------

  protected toggleMobileDrawer(): void {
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
