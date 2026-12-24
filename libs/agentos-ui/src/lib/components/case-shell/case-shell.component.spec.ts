import { CaseWorkspaceService } from '../../services/case-workspace.service'
import { Component, ElementRef, input, NO_ERRORS_SCHEMA, OnDestroy, output, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AdminCaseListing,
  Case,
  CaseRoleEnum,
  NamespaceControllerService,
  NamespaceListItemRoleEnum,
} from '@whoz-oss/agentos-api-client'
import { EMPTY, of, Subject, throwError } from 'rxjs'
import { CaseShellComponent } from './case-shell.component'
import { CaseStateService } from '../../services/case-state.service'
import { GlobalStreamService } from '../../services/global-stream.service'
import { UserStateService } from '../../services/user-state.service'
import { NotificationInboxStateService } from '../../services/notification-inbox-state.service'
import { THEME_PORT } from '../../services/theme.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { NamespaceSectionsStateService } from '../../services/namespace-sections-state.service'
import { ProjectCasesStateService } from '../../services/project-cases-state.service'
import { UnreadCasesStateService } from '../../services/unread-cases-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { ProjectPanelRequestService } from '../../services/project-panel-request.service'
import { ExchangeStateService } from '../../services/exchange-state.service'

/** A stand-in for the project state: the shell only selects and lists, the service has its own spec. */
function makeProjectStateStub() {
  return {
    projects: signal<unknown[]>([]),
    listedNamespaceId: signal<string | null>(null),
    myProjects: signal<unknown[]>([]),
    selectedProject: signal<unknown | null>(null),
    selectedProjectId: signal<string | null>(null),
    selectionError: signal<string | null>(null),
    canContribute: signal(false),
    canAdminister: signal(false),
    isNamespaceAdmin: signal(false),
    namespaceName: signal<string | null>(null),
    administeredProjectIds: signal(new Set<string>()),
    loadProjects: jest.fn(),
    loadMine: jest.fn(),
    select: jest.fn(),
    refresh: jest.fn(),
    create: jest.fn(),
    setFavorite: jest.fn().mockReturnValue(of(undefined)),
    setArchived: jest.fn().mockReturnValue(of({})),
  }
}

/** A stand-in for the projects-cases service: the shell only drives it, the service has its own spec. */
function makeProjectCasesStub() {
  return {
    casesOf: jest.fn().mockReturnValue(null),
    locate: jest.fn().mockReturnValue(null),
    hold: jest.fn(),
    release: jest.fn(),
    seed: jest.fn(),
    refresh: jest.fn(),
    setStarred: jest.fn().mockReturnValue(of(undefined)),
    rename: jest.fn().mockReturnValue(of(undefined)),
    delete: jest.fn().mockReturnValue(of(undefined)),
    kill: jest.fn().mockReturnValue(of(undefined)),
  }
}

/** A stand-in for the unread state: the shell only reads its signals and marks a case read. */
function makeUnreadStub() {
  return {
    unreadCaseIds: signal<ReadonlySet<string>>(new Set<string>()),
    unreadNamespaceIds: signal<ReadonlySet<string>>(new Set<string>()),
    start: jest.fn(),
    markCaseRead: jest.fn(),
  }
}

/** A stand-in for the sections service: the shell only drives it, the service has its own spec. */
function makeSectionsStateStub() {
  const overrides = signal<Record<string, boolean>>({})
  return {
    overrides,
    setExpanded: jest.fn((id: string, expanded: boolean) =>
      overrides.update((current) => ({ ...current, [id]: expanded }))
    ),
    casesOf: jest.fn().mockReturnValue(null),
    projectsOf: jest.fn().mockReturnValue(null),
    listModeOf: jest.fn().mockReturnValue('mine'),
    hold: jest.fn(),
    seed: jest.fn(),
    release: jest.fn(),
    setListMode: jest.fn(),
    setStarred: jest.fn().mockReturnValue(of(undefined)),
    rename: jest.fn().mockReturnValue(of(undefined)),
    delete: jest.fn().mockReturnValue(of(undefined)),
    kill: jest.fn().mockReturnValue(of(undefined)),
  }
}

/** Stands in for the chat in the rendered tests: it only counts how many instances the shell built and destroyed. */
@Component({ selector: 'agentos-case-chat', template: '' })
class StubCaseChatComponent implements OnDestroy {
  static constructed = 0
  static destroyed = 0
  static last: StubCaseChatComponent | null = null
  readonly showToolCallsOverride = input(true)
  readonly canContinue = input(false)
  readonly compactNav = input(false)
  readonly navUnread = input(false)
  readonly shareOffer = input<{ namespaceName: string } | null>(null)
  readonly starToggled = output<unknown>()
  readonly deleteRequested = output<string>()
  readonly continueRequested = output<string>()
  readonly shareOfferClosed = output<void>()
  readonly updateRequested = output<unknown>()
  readonly navRequested = output<void>()
  readonly createRequested = output<void>()

  constructor() {
    StubCaseChatComponent.constructed++
    StubCaseChatComponent.last = this
  }

  ngOnDestroy(): void {
    StubCaseChatComponent.destroyed++
  }
}

describe('CaseShellComponent', () => {
  const NS_ID = 'ns-1'

  const caseWith = (id: string, title?: string): Case => ({ id, namespaceId: NS_ID, title }) as unknown as Case

  let routerMock: { navigate: jest.Mock; events: typeof EMPTY }
  let queryParams$: Subject<Record<string, string>>
  let casesMock: ReturnType<typeof signal<Case[]>>
  let caseStateMock: {
    cases: ReturnType<typeof signal<Case[]>>
    /** The namespace whose list `cases` holds: null between a namespace switch and the answer. */
    listedNamespaceId: ReturnType<typeof signal<string | null>>
    listedProjectId: ReturnType<typeof signal<string | null>>
    loadCases: jest.Mock
    refreshCases: jest.Mock
    reloadCurrent: jest.Mock
    deleteCase: jest.Mock
    setStarred: jest.Mock
    renameCase: jest.Mock
    listMode: ReturnType<typeof signal<'mine' | 'all'>>
    setListMode: jest.Mock
    resolveCaseNamespace: jest.Mock
    resolveCaseProject: jest.Mock
  }
  let userStateMock: { currentUser: jest.Mock; loadMe: jest.Mock }
  let namespaceControllerMock: { listAllNamespace: jest.Mock; starNamespace: jest.Mock; unstarNamespace: jest.Mock }
  let caseListUpdates$: Subject<string>
  let connected$: Subject<void>
  let globalStreamMock: { caseListInvalidations$: Subject<string>; connected$: Subject<void> }
  let themeMock: { theme: jest.Mock; setTheme: jest.Mock }
  /** The unread count of the notification bell, which the shell reads for the dot of the case bar. */
  let unreadCount: ReturnType<typeof signal<number>>
  let sectionsMock: ReturnType<typeof makeSectionsStateStub>
  let projectCasesMock: ReturnType<typeof makeProjectCasesStub>
  let unreadMock: ReturnType<typeof makeUnreadStub>
  let projectStateMock: ReturnType<typeof makeProjectStateStub>
  let exchangeStateMock: { selectProject: jest.Mock }
  let allNamespacesPref: ReturnType<typeof signal<boolean>>

  function makeComponent(
    queryParams: Record<string, string> = {},
    cases: Case[] = [],
    access: {
      isAdmin?: boolean
      namespaceRole?: NamespaceListItemRoleEnum
      namespacesError?: boolean
      adminCaseListingEffective?: AdminCaseListing
      listMode?: 'mine' | 'all'
      /** Whether the user opted in to "All at once" (default: off). */
      allNamespaces?: boolean
      /** The namespace the server gives for the case of a link without `ns` (null: the case cannot be read). */
      caseNamespace?: string | null
      /** What the server answers for the project of a case the list does not hold (null: not answered). */
      caseProject?: { projectId: string | null } | null
      /** Runs once the stubs are built and before the shell is created: to seed what the shell reads at start. */
      beforeInit?: () => void
      /** Overrides the single namespace built from namespaceRole, to test a switch between namespaces. */
      namespaces?: Array<{
        id: string
        name: string
        role: NamespaceListItemRoleEnum
        adminCaseListingEffective?: AdminCaseListing
        favorite?: boolean
        personal?: boolean
      }>
    } = {}
  ): CaseShellComponent {
    queryParams$ = new Subject()
    routerMock = { navigate: jest.fn(), events: EMPTY }
    casesMock = signal(cases)
    caseStateMock = {
      cases: casesMock,
      // The list of the namespace of the URL is there from the start, unless a test says otherwise.
      listedNamespaceId: signal<string | null>(queryParams['ns'] ?? null),
      listedProjectId: signal<string | null>(queryParams['project'] ?? null),
      loadCases: jest.fn(),
      refreshCases: jest.fn(),
      reloadCurrent: jest.fn(),
      deleteCase: jest.fn().mockReturnValue(of(undefined)),
      setStarred: jest.fn().mockReturnValue(of(undefined)),
      renameCase: jest.fn().mockReturnValue(of(undefined)),
      listMode: signal<'mine' | 'all'>(access.listMode ?? 'mine'),
      setListMode: jest.fn(),
      resolveCaseNamespace: jest.fn().mockReturnValue(of(access.caseNamespace ?? null)),
      resolveCaseProject: jest.fn().mockReturnValue(of(access.caseProject ?? null)),
    }
    userStateMock = {
      currentUser: jest.fn().mockReturnValue(access.isAdmin ? { isAdmin: true } : null),
      loadMe: jest.fn().mockReturnValue(EMPTY),
    }
    caseListUpdates$ = new Subject()
    connected$ = new Subject<void>()
    globalStreamMock = { caseListInvalidations$: caseListUpdates$, connected$ }
    namespaceControllerMock = {
      listAllNamespace: jest.fn().mockReturnValue(
        access.namespacesError
          ? throwError(() => new Error('502'))
          : of(
              access.namespaces ??
                (access.namespaceRole
                  ? [
                      {
                        id: NS_ID,
                        name: 'Namespace',
                        role: access.namespaceRole,
                        adminCaseListingEffective: access.adminCaseListingEffective,
                      },
                    ]
                  : [])
            )
      ),
      starNamespace: jest.fn().mockReturnValue(of(undefined)),
      unstarNamespace: jest.fn().mockReturnValue(of(undefined)),
    }
    themeMock = {
      theme: jest.fn().mockReturnValue('light'),
      setTheme: jest.fn(),
    }
    unreadCount = signal(0)
    sectionsMock = makeSectionsStateStub()
    projectCasesMock = makeProjectCasesStub()
    unreadMock = makeUnreadStub()
    projectStateMock = makeProjectStateStub()
    exchangeStateMock = { selectProject: jest.fn() }
    allNamespacesPref = signal(access.allNamespaces ?? false)

    TestBed.configureTestingModule({
      providers: [
        { provide: NotificationInboxStateService, useValue: { unreadCount, start: jest.fn() } },
        {
          provide: CaseWorkspaceService,
          useValue: { byRoot: signal({}), watchNamespace: () => EMPTY },
        },
        { provide: Router, useValue: routerMock },
        {
          provide: ActivatedRoute,
          useValue: {
            queryParams: queryParams$.asObservable(),
            snapshot: { params: {} },
          },
        },
        { provide: CaseStateService, useValue: caseStateMock },
        { provide: UserStateService, useValue: userStateMock },
        { provide: NamespaceControllerService, useValue: namespaceControllerMock },
        { provide: GlobalStreamService, useValue: globalStreamMock },
        { provide: THEME_PORT, useValue: themeMock },
        { provide: USER_PREFERENCES_PORT, useValue: { allNamespacesInSidebar: allNamespacesPref } },
        { provide: NamespaceSectionsStateService, useValue: sectionsMock },
        { provide: ProjectCasesStateService, useValue: projectCasesMock },
        { provide: UnreadCasesStateService, useValue: unreadMock },
        { provide: ProjectStateService, useValue: projectStateMock },
        { provide: ExchangeStateService, useValue: exchangeStateMock },
        { provide: ElementRef, useValue: { nativeElement: document.createElement('div') } },
      ],
    })

    access.beforeInit?.()
    const component = TestBed.runInInjectionContext(() => new CaseShellComponent())
    // Emit initial query params to drive activeCaseId / namespaceId signals
    queryParams$.next(queryParams)
    TestBed.flushEffects()
    return component
  }

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  it('refreshes the active namespace on its invalidations, and ignores those of the others', () => {
    makeComponent({ ns: NS_ID })

    caseListUpdates$.next(NS_ID)
    caseListUpdates$.next(NS_ID)
    // The aggregated stream carries every namespace the user can read: only ours concerns us.
    caseListUpdates$.next('ns-other')

    expect(caseStateMock.refreshCases).toHaveBeenCalledTimes(2)
    expect(caseStateMock.refreshCases).toHaveBeenNthCalledWith(1, NS_ID)
    expect(caseStateMock.refreshCases).toHaveBeenNthCalledWith(2, NS_ID)
  })

  it('reloads the list on every (re)connection of the stream, which replays nothing', () => {
    makeComponent({ ns: NS_ID })

    connected$.next()
    connected$.next()

    // Whatever was published while the stream was down is gone: reloading is the only recovery.
    expect(caseStateMock.refreshCases).toHaveBeenCalledTimes(2)
    expect(caseStateMock.refreshCases).toHaveBeenCalledWith(NS_ID)
  })

  it('follows the namespace it is switched to, and stops following the previous one', () => {
    makeComponent({ ns: NS_ID })

    queryParams$.next({ ns: 'ns-3' })
    TestBed.flushEffects()
    caseListUpdates$.next(NS_ID)
    caseListUpdates$.next('ns-3')

    expect(caseStateMock.refreshCases).toHaveBeenCalledTimes(1)
    expect(caseStateMock.refreshCases).toHaveBeenCalledWith('ns-3')
  })

  it('opens the sub-case composer for the chosen parent and closes the mobile drawer', () => {
    const component = makeComponent({ ns: NS_ID, case: 'root' })
    component['mobileDrawerOpen'].set(true)

    component['onSubCaseCreateRequested']('root')

    expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
      queryParams: { ns: NS_ID, parentCase: 'root' },
    })
    expect(component['mobileDrawerOpen']()).toBe(false)
  })

  it.each([
    { caseRole: CaseRoleEnum.MEMBER, namespaceRole: NamespaceListItemRoleEnum.MEMBER, expected: false },
    { caseRole: CaseRoleEnum.ADMIN, namespaceRole: NamespaceListItemRoleEnum.MEMBER, expected: true },
    { caseRole: CaseRoleEnum.MEMBER, namespaceRole: NamespaceListItemRoleEnum.ADMIN, expected: true },
    { caseRole: CaseRoleEnum.MEMBER, namespaceRole: NamespaceListItemRoleEnum.MAINTAINER, expected: false },
    { caseRole: undefined, namespaceRole: NamespaceListItemRoleEnum.SUPER_ADMIN, expected: true },
  ])('derives workspace WRITE access from case and namespace roles: %j', ({ caseRole, namespaceRole, expected }) => {
    const component = makeComponent({ ns: NS_ID, case: 'root' }, [{ ...caseWith('root'), role: caseRole }], {
      namespaceRole,
    })
    expect(component['canWriteActiveCase']()).toBe(expected)
  })

  it('does not throw on read when the namespace list fails to load (would render a blank page)', () => {
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const component = makeComponent({ ns: NS_ID }, [], { namespacesError: true })
    expect(component['namespaces']()).toEqual([])
    expect(component['showNsPicker']()).toBe(false)
  })

  it('keeps workspace actions unavailable without a known permission', () => {
    const component = makeComponent({ ns: NS_ID, case: 'root' })
    expect(component['canWriteActiveCase']()).toBe(false)
  })

  it('allows platform admins to manage workspaces', () => {
    const component = makeComponent({ ns: NS_ID, case: 'root' }, [], { isAdmin: true })
    expect(component['canWriteActiveCase']()).toBe(true)
  })

  describe('case list for admins (adminCaseListing)', () => {
    const R = NamespaceListItemRoleEnum
    const L = AdminCaseListing

    describe('an administrator of the namespace', () => {
      it.each([R.ADMIN, R.SUPER_ADMIN])('with OWN (%s): lists mine, no switch, nothing to force', (role) => {
        const component = makeComponent({ ns: NS_ID }, [], { namespaceRole: role, adminCaseListingEffective: L.OWN })

        expect(component['canSwitchListMode']()).toBe(false)
        expect(component['effectiveListMode']()).toBe('mine')
        expect(caseStateMock.setListMode).not.toHaveBeenCalled()
      })

      it.each([R.ADMIN, R.SUPER_ADMIN])('with SWITCH (%s): offers the switch and lets the user choose', (role) => {
        const component = makeComponent({ ns: NS_ID }, [], {
          namespaceRole: role,
          adminCaseListingEffective: L.SWITCH,
        })

        expect(component['canSwitchListMode']()).toBe(true)
        expect(component['effectiveListMode']()).toBe('mine')
        expect(caseStateMock.setListMode).not.toHaveBeenCalled()
      })

      it('with SWITCH keeps the choice of the user, mine or all', () => {
        const all = makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.ADMIN,
          adminCaseListingEffective: L.SWITCH,
          listMode: 'all',
        })

        expect(all['effectiveListMode']()).toBe('all')
        expect(caseStateMock.setListMode).not.toHaveBeenCalled()
      })

      it.each([R.ADMIN, R.SUPER_ADMIN])('with ALL (%s): lists all, no switch', (role) => {
        const component = makeComponent({ ns: NS_ID }, [], { namespaceRole: role, adminCaseListingEffective: L.ALL })

        expect(component['canSwitchListMode']()).toBe(false)
        expect(component['effectiveListMode']()).toBe('all')
      })

      it('with ALL forces the state to all', () => {
        makeComponent({ ns: NS_ID }, [], { namespaceRole: R.ADMIN, adminCaseListingEffective: L.ALL })

        expect(caseStateMock.setListMode).toHaveBeenCalledWith('all')
      })

      it('with OWN forces the state back to mine when it held all', () => {
        makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.ADMIN,
          adminCaseListingEffective: L.OWN,
          listMode: 'all',
        })

        expect(caseStateMock.setListMode).toHaveBeenCalledWith('mine')
      })

      it('lists mine when the server sends no effective value', () => {
        const component = makeComponent({ ns: NS_ID }, [], { namespaceRole: R.ADMIN })

        expect(component['canSwitchListMode']()).toBe(false)
        expect(component['effectiveListMode']()).toBe('mine')
      })
    })

    describe('a member', () => {
      it.each([L.OWN, L.SWITCH, L.ALL])('with %s: always mine, no switch, nothing forced', (listing) => {
        const component = makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.MEMBER,
          adminCaseListingEffective: listing,
          listMode: 'all',
        })

        expect(component['canSwitchListMode']()).toBe(false)
        expect(component['effectiveListMode']()).toBe('mine')
      })

      it('is brought back to mine when the state held all', () => {
        makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.MEMBER,
          adminCaseListingEffective: L.ALL,
          listMode: 'all',
        })

        expect(caseStateMock.setListMode).toHaveBeenCalledWith('mine')
      })

      it('cannot reach all through the handler', () => {
        const component = makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.MEMBER,
          adminCaseListingEffective: L.SWITCH,
        })

        component['onListModeChanged']('all')

        expect(caseStateMock.setListMode).not.toHaveBeenCalled()
      })
    })

    it('is not offered to a platform admin who has no role in the namespace list', () => {
      const component = makeComponent({ ns: NS_ID }, [], { isAdmin: true })

      expect(component['canSwitchListMode']()).toBe(false)
      expect(component['effectiveListMode']()).toBe('mine')
    })

    it('lists mine while the namespaces have not loaded', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const component = makeComponent({ ns: NS_ID }, [], { namespacesError: true })

      expect(component['canSwitchListMode']()).toBe(false)
      expect(component['effectiveListMode']()).toBe('mine')
    })

    describe('the handler of the switch', () => {
      it('forwards a pick to the state service when the setting is SWITCH', () => {
        const component = makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.ADMIN,
          adminCaseListingEffective: L.SWITCH,
        })

        component['onListModeChanged']('all')
        component['onListModeChanged']('mine')

        expect(caseStateMock.setListMode).toHaveBeenNthCalledWith(1, 'all')
        expect(caseStateMock.setListMode).toHaveBeenNthCalledWith(2, 'mine')
      })

      it.each([L.OWN, L.ALL])('ignores a pick when the setting is %s', (listing) => {
        const component = makeComponent({ ns: NS_ID }, [], {
          namespaceRole: R.ADMIN,
          adminCaseListingEffective: listing,
        })
        caseStateMock.setListMode.mockClear()

        component['onListModeChanged']('mine')
        component['onListModeChanged']('all')

        expect(caseStateMock.setListMode).not.toHaveBeenCalled()
      })
    })

    describe('when the effective value changes', () => {
      const namespaces = (listing: AdminCaseListing, role = R.ADMIN) => [
        { id: NS_ID, name: 'Namespace', role, adminCaseListingEffective: listing },
      ]

      it('recomputes on a switch from one namespace to another with another value', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [
            { ...namespaces(L.ALL)[0], id: 'ns-a', name: 'ns-a', role: NamespaceListItemRoleEnum.SUPER_ADMIN },
            { ...namespaces(L.OWN)[0], id: 'ns-b', name: 'ns-b', role: NamespaceListItemRoleEnum.SUPER_ADMIN },
          ],
        })
        expect(component['effectiveListMode']()).toBe('all')

        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()

        expect(component['effectiveListMode']()).toBe('mine')
        expect(component['canSwitchListMode']()).toBe(false)
      })

      it('goes from SWITCH to OWN: the switch disappears and mine is forced', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [
            { ...namespaces(L.SWITCH)[0], id: 'ns-a', name: 'ns-a', role: NamespaceListItemRoleEnum.SUPER_ADMIN },
            { ...namespaces(L.OWN)[0], id: 'ns-b', name: 'ns-b', role: NamespaceListItemRoleEnum.SUPER_ADMIN },
          ],
        })
        expect(component['canSwitchListMode']()).toBe(true)
        caseStateMock.listMode.set('all')
        TestBed.flushEffects()

        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()

        expect(component['canSwitchListMode']()).toBe(false)
        expect(caseStateMock.setListMode).toHaveBeenCalledWith('mine')
      })

      it('goes from SWITCH to ALL: the switch disappears and all is forced', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [
            { ...namespaces(L.SWITCH)[0], id: 'ns-a', name: 'ns-a', role: NamespaceListItemRoleEnum.SUPER_ADMIN },
            { ...namespaces(L.ALL)[0], id: 'ns-b', name: 'ns-b', role: NamespaceListItemRoleEnum.SUPER_ADMIN },
          ],
        })
        expect(component['canSwitchListMode']()).toBe(true)

        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()

        expect(component['canSwitchListMode']()).toBe(false)
        expect(caseStateMock.setListMode).toHaveBeenCalledWith('all')
      })
    })
  })

  describe('Continue in a new case…', () => {
    const R = NamespaceListItemRoleEnum
    const two = [
      { id: NS_ID, name: 'Source', role: R.ADMIN },
      { id: 'ns-me', name: 'Me', role: R.ADMIN, personal: true },
    ]
    const adminOfCase = [{ ...caseWith('c-1'), role: CaseRoleEnum.ADMIN } as Case]

    it('lists the namespace of the case first, then the personal one, then the others alphabetically', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, {
        namespaces: [
          { id: 'ns-z', name: 'Zulu', role: R.MEMBER },
          ...two,
          { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
        ],
      })

      expect(component['canWriteActiveCase']()).toBe(true)
      expect(component['continueTargets']().map((target) => target.id)).toEqual([NS_ID, 'ns-me', 'ns-a', 'ns-z'])
    })

    it('is offered with a single namespace: the targets hold the namespace of the case', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, {
        namespaces: [{ id: NS_ID, name: 'Source', role: R.ADMIN }],
      })

      expect(component['canWriteActiveCase']()).toBe(true)
      expect(component['continueTargets']().map((target) => target.id)).toEqual([NS_ID])
    })

    it('is not offered when the case cannot be written', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, [{ ...caseWith('c-1'), role: CaseRoleEnum.MEMBER }], {
        namespaces: [
          { id: NS_ID, name: 'Source', role: R.MEMBER },
          { id: 'ns-me', name: 'Me', role: R.MEMBER, personal: true },
        ],
      })

      expect(component['canWriteActiveCase']()).toBe(false)
    })

    it('opens the dialog on the case the chat asks for, and closes it on cancel', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: two })
      expect(component['continueSourceId']()).toBeNull()

      component['continueSourceId'].set('c-1')
      expect(component['continueSourceId']()).toBe('c-1')

      component['continueSourceId'].set(null)
      expect(component['continueSourceId']()).toBeNull()
    })

    it('opens the new case in its namespace, and closes the dialog, once the case is created', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: two })
      component['continueSourceId'].set('c-1')

      component['onCaseContinued']({ id: 'new-1', namespaceId: 'ns-me' } as unknown as Case)

      expect(component['continueSourceId']()).toBeNull()
      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: 'ns-me', case: 'new-1' },
      })
    })

    it('opens the new case in its project when the server says it belongs to one', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: two })
      component['continueSourceId'].set('c-1')

      component['onCaseContinued']({ id: 'new-1', namespaceId: NS_ID, projectId: 'p-1' } as unknown as Case)

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: 'p-1', case: 'new-1' },
      })
    })

    describe('name of the project of the case to continue', () => {
      const inProject = [{ ...caseWith('c-1'), role: CaseRoleEnum.ADMIN, projectId: 'p-1' } as unknown as Case]

      it('is the name of the project the case belongs to', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, inProject, { namespaces: two })
        projectStateMock.projects.set([{ id: 'p-1', name: 'Apollo' }])

        component['continueSourceId'].set('c-1')

        expect(component['continueSourceProjectName']()).toBe('Apollo')
      })

      it('is null for a namespace-level case', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: two })
        projectStateMock.projects.set([{ id: 'p-1', name: 'Apollo' }])

        component['continueSourceId'].set('c-1')

        expect(component['continueSourceProjectName']()).toBeNull()
      })

      it('is null while the dialog is closed, or when the name of the project is unknown', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, inProject, { namespaces: two })
        expect(component['continueSourceProjectName']()).toBeNull()

        component['continueSourceId'].set('c-1')
        expect(component['continueSourceProjectName']()).toBeNull()
      })
    })

    /**
     * The offer to share the new case (#1902): in memory in the shell, given to the chat only while the case it was made
     * for is on display, and spent when the user declines it, takes it, or leaves the case.
     */
    describe('offer to share the new case', () => {
      const withAlpha = [...two, { id: 'ns-a', name: 'Alpha', role: R.MEMBER }]
      const created = { id: 'new-1', namespaceId: 'ns-a' } as unknown as Case

      /** Moves the route, the way the navigation of the shell does once it lands. */
      function goTo(params: Record<string, string>): void {
        queryParams$.next(params)
        TestBed.flushEffects()
      }

      it('names the target namespace once the new case is on display', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })

        component['onCaseContinued'](created)
        goTo({ ns: 'ns-a', case: 'new-1' })

        expect(component['activeShareOffer']()).toEqual({ namespaceName: 'Alpha' })
      })

      it('names the namespace of the case itself after a same-namespace continuation', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })

        component['onCaseContinued']({ id: 'new-1', namespaceId: NS_ID } as unknown as Case)

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, case: 'new-1' },
        })
        goTo({ ns: NS_ID, case: 'new-1' })
        expect(component['activeShareOffer']()).toEqual({ namespaceName: 'Source' })
      })

      it('makes no offer on the source case while the navigation has not landed', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })

        component['onCaseContinued'](created)
        TestBed.flushEffects()

        expect(component['activeShareOffer']()).toBeNull()
      })

      it('is spent when the user leaves the case, and does not come back with it', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })
        component['onCaseContinued'](created)
        goTo({ ns: 'ns-a', case: 'new-1' })

        goTo({ ns: 'ns-a', case: 'other' })
        expect(component['activeShareOffer']()).toBeNull()

        goTo({ ns: 'ns-a', case: 'new-1' })
        expect(component['activeShareOffer']()).toBeNull()
      })

      it('is spent when the user goes back to the home of the namespace', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })
        component['onCaseContinued'](created)
        goTo({ ns: 'ns-a', case: 'new-1' })

        goTo({ ns: 'ns-a' })
        goTo({ ns: 'ns-a', case: 'new-1' })

        expect(component['activeShareOffer']()).toBeNull()
      })

      it('is spent when the chat says it was taken or declined', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })
        component['onCaseContinued'](created)
        goTo({ ns: 'ns-a', case: 'new-1' })
        expect(component['activeShareOffer']()).not.toBeNull()

        component['onShareOfferClosed']()

        expect(component['activeShareOffer']()).toBeNull()
      })

      it('is never made when the page opens on the case, as after a reload or a later visit', () => {
        const component = makeComponent({ ns: 'ns-a', case: 'new-1' }, [], { namespaces: withAlpha })

        expect(component['activeShareOffer']()).toBeNull()
      })

      it('is never made for a case that was selected or created, only for one that was continued', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: withAlpha })

        component['onCaseSelected']('c-9')
        goTo({ ns: 'ns-a', case: 'c-9' })
        expect(component['activeShareOffer']()).toBeNull()

        component['onCreateRequested']()
        goTo({ ns: 'ns-a' })
        goTo({ ns: 'ns-a', case: 'new-1' })
        expect(component['activeShareOffer']()).toBeNull()
      })

      it('is not made when the name of the target namespace is unknown: no banner is better than a wrong one', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, { namespaces: withAlpha })

        component['onCaseContinued']({ id: 'new-2', namespaceId: 'ns-gone' } as unknown as Case)
        goTo({ ns: 'ns-gone', case: 'new-2' })

        expect(component['activeShareOffer']()).toBeNull()
      })
    })
  })

  /**
   * The chat reads its namespace once (autocomplete, /model, # files, members), so a case of another namespace, which
   * "Continue in…" opens, needs a new chat; a case of the same namespace keeps the instance (#1887).
   */
  describe('chat keyed on the namespace', () => {
    const R = NamespaceListItemRoleEnum

    function render(allNamespaces = false): {
      fixture: ComponentFixture<CaseShellComponent>
      open: (params: Record<string, string>) => void
      navigate: jest.Mock
    } {
      StubCaseChatComponent.constructed = 0
      StubCaseChatComponent.destroyed = 0
      StubCaseChatComponent.last = null
      const params$ = new Subject<Record<string, string>>()
      const routerNavigate = jest.fn()
      TestBed.configureTestingModule({
        providers: [
          { provide: NotificationInboxStateService, useValue: { unreadCount, start: jest.fn() } },
          { provide: CaseWorkspaceService, useValue: { byRoot: signal({}), watchNamespace: () => EMPTY } },
          { provide: Router, useValue: { navigate: routerNavigate, events: EMPTY } },
          { provide: ActivatedRoute, useValue: { queryParams: params$.asObservable(), snapshot: { params: {} } } },
          {
            provide: CaseStateService,
            useValue: {
              cases: signal<Case[]>([]),
              listedNamespaceId: signal<string | null>(null),
              listedProjectId: signal<string | null>(null),
              loadCases: jest.fn(),
              refreshCases: jest.fn(),
              listMode: signal<'mine' | 'all'>('mine'),
              setListMode: jest.fn(),
              resolveCaseProject: jest.fn().mockReturnValue(of(null)),
            },
          },
          { provide: ProjectStateService, useValue: makeProjectStateStub() },
          { provide: ExchangeStateService, useValue: { selectProject: jest.fn() } },
          {
            provide: UserStateService,
            useValue: { currentUser: jest.fn().mockReturnValue(null), loadMe: () => EMPTY, avatarUrl: signal(null) },
          },
          {
            provide: NamespaceControllerService,
            useValue: {
              listAllNamespace: () =>
                of([
                  { id: 'ns-a', name: 'Alpha', role: R.ADMIN },
                  { id: 'ns-b', name: 'Bravo', role: R.ADMIN },
                ]),
            },
          },
          { provide: GlobalStreamService, useValue: { caseListInvalidations$: EMPTY, connected$: EMPTY } },
          {
            provide: THEME_PORT,
            useValue: { theme: () => ({ variant: 'industry', mode: 'light' }), setTheme: jest.fn() },
          },
          { provide: USER_PREFERENCES_PORT, useValue: { allNamespacesInSidebar: signal(allNamespaces) } },
          { provide: UnreadCasesStateService, useValue: makeUnreadStub() },
        ],
      })
      // Every other child of the shell is out of the picture: only the chat is counted. The sections service the shell
      // provides itself is replaced too, as it needs the HTTP client.
      TestBed.overrideComponent(CaseShellComponent, {
        set: {
          imports: [StubCaseChatComponent],
          schemas: [NO_ERRORS_SCHEMA],
          providers: [
            { provide: NamespaceSectionsStateService, useValue: makeSectionsStateStub() },
            { provide: ProjectCasesStateService, useValue: makeProjectCasesStub() },
          ],
        },
      })
      const fixture = TestBed.createComponent(CaseShellComponent)
      return {
        fixture,
        navigate: routerNavigate,
        open: (params) => {
          params$.next(params)
          fixture.detectChanges()
        },
      }
    }

    it('builds one chat, keeps it from case to case in the same namespace, and builds another for another namespace', () => {
      const { fixture, open } = render()

      open({ ns: 'ns-a', case: 'c-1' })
      expect(StubCaseChatComponent.constructed).toBe(1)
      expect(StubCaseChatComponent.destroyed).toBe(0)

      open({ ns: 'ns-a', case: 'c-2' })
      expect(StubCaseChatComponent.constructed).toBe(1)
      expect(StubCaseChatComponent.destroyed).toBe(0)

      open({ ns: 'ns-b', case: 'c-3' })
      expect(StubCaseChatComponent.constructed).toBe(2)
      expect(StubCaseChatComponent.destroyed).toBe(1)

      fixture.destroy()
    })

    it('renders the avatar after the main area, so the case header drag region of the desktop app cannot cover it', () => {
      const { fixture, open } = render(true)
      open({ ns: 'ns-a', case: 'c-1' })
      const host = fixture.nativeElement as HTMLElement
      const main = host.querySelector('main.case-shell__main')!
      const user = host.querySelector('.case-shell__user')

      expect(user).not.toBeNull()
      // Electron applies drag regions in document order: the avatar's no-drag box must come after the case header.
      expect(main.compareDocumentPosition(user!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()

      fixture.destroy()
    })

    it('builds no chat on the home of a namespace, and one when a case opens', () => {
      const { fixture, open } = render()

      open({ ns: 'ns-a' })
      expect(StubCaseChatComponent.constructed).toBe(0)

      open({ ns: 'ns-a', case: 'c-1' })
      expect(StubCaseChatComponent.constructed).toBe(1)

      fixture.destroy()
    })

    it('shows the mobile top bar on the home only: with a case open the case bar of the chat replaces it', () => {
      const { fixture, open } = render()
      const topbar = () => (fixture.nativeElement as HTMLElement).querySelector('agentos-shell-topbar-mobile')

      open({ ns: 'ns-a' })
      expect(topbar()).not.toBeNull()

      open({ ns: 'ns-a', case: 'c-1' })
      expect(topbar()).toBeNull()

      open({ ns: 'ns-a' })
      expect(topbar()).not.toBeNull()

      fixture.destroy()
    })

    it('lets the case bar carry the navigation: ☰ toggles the drawer, (+) opens the composer and closes it', () => {
      const { fixture, open, navigate } = render()
      open({ ns: 'ns-a', case: 'c-1' })
      const chat = StubCaseChatComponent.last!
      const component = fixture.componentInstance

      expect(chat.compactNav()).toBe(true)

      chat.navRequested.emit()
      expect(component['mobileDrawerOpen']()).toBe(true)
      chat.navRequested.emit()
      expect(component['mobileDrawerOpen']()).toBe(false)

      chat.navRequested.emit()
      chat.createRequested.emit()
      expect(component['mobileDrawerOpen']()).toBe(false)
      expect(navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-a' } })

      fixture.destroy()
    })

    it('gives the chat the dot of the unread notifications, from the state of the bell', () => {
      const { fixture, open } = render()
      open({ ns: 'ns-a', case: 'c-1' })
      const chat = StubCaseChatComponent.last!
      expect(chat.navUnread()).toBe(false)

      unreadCount.set(2)
      fixture.detectChanges()
      expect(chat.navUnread()).toBe(true)

      unreadCount.set(0)
      fixture.detectChanges()
      expect(chat.navUnread()).toBe(false)

      fixture.destroy()
    })

    it('closes the drawer when the open case changes, and the namespace menu when the drawer is toggled', () => {
      const { fixture, open } = render()
      open({ ns: 'ns-a', case: 'c-1' })
      const component = fixture.componentInstance

      component['mobileDrawerOpen'].set(true)
      open({ ns: 'ns-a', case: 'c-2' })
      expect(component['mobileDrawerOpen']()).toBe(false)

      // The same case again (a refresh of the params) leaves the drawer alone.
      component['mobileDrawerOpen'].set(true)
      open({ ns: 'ns-a', case: 'c-2' })
      expect(component['mobileDrawerOpen']()).toBe(true)

      component['nsMenuOpen'].set(true)
      component['toggleMobileDrawer']()
      expect(component['nsMenuOpen']()).toBe(false)

      fixture.destroy()
    })
  })

  describe('namespace sections (All at once)', () => {
    const R = NamespaceListItemRoleEnum
    // Alpha is the open namespace, Bravo is starred, Charlie is neither: order Bravo | Alpha, Charlie.
    const three = [
      { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
      { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
      { id: 'ns-c', name: 'Charlie', role: R.MEMBER },
    ]
    const two = three.slice(0, 2)
    const one = three.slice(0, 1)
    const idsOf = (component: CaseShellComponent): string[] => component['sections']().map((s) => s.namespace.id)
    const section = (component: CaseShellComponent, id: string) =>
      component['sections']().find((item) => item.namespace.id === id)!

    describe('mode', () => {
      it('is off by default, and then has no section', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: two })

        expect(component['allNamespacesMode']()).toBe(false)
        expect(component['sections']()).toEqual([])
      })

      it('is on when the user opted in and has two namespaces', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: two, allNamespaces: true })

        expect(component['allNamespacesMode']()).toBe(true)
      })

      it('is off when the user opted in but has a single namespace and is not an admin', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: one, allNamespaces: true })

        expect(component['allNamespacesMode']()).toBe(false)
      })

      it('is on for a platform admin with a single namespace who opted in', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: one, allNamespaces: true, isAdmin: true })

        expect(component['allNamespacesMode']()).toBe(true)
      })

      it('follows the preference live', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: two })

        allNamespacesPref.set(true)

        expect(component['allNamespacesMode']()).toBe(true)
        expect(idsOf(component)).toHaveLength(2)
      })
    })

    describe('sections', () => {
      it('lists every namespace: personal, then starred, then the others, a divider before each group but the first', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [...three, { id: 'ns-me', name: 'Me', role: R.ADMIN, personal: true }],
          allNamespaces: true,
        })

        expect(idsOf(component)).toEqual(['ns-me', 'ns-b', 'ns-a', 'ns-c'])
        expect(component['sections']().map((item) => item.separatorBefore)).toEqual([false, true, true, false])
      })

      it('expands the open, the starred and the personal namespaces, and collapses the others', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

        expect(section(component, 'ns-a').expanded).toBe(true)
        expect(section(component, 'ns-b').expanded).toBe(true)
        expect(section(component, 'ns-c').expanded).toBe(false)
      })

      it('marks the namespace of the URL as active, and follows a navigation', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
        expect(section(component, 'ns-a').active).toBe(true)

        queryParams$.next({ ns: 'ns-c' })
        TestBed.flushEffects()

        expect(section(component, 'ns-c').active).toBe(true)
        expect(section(component, 'ns-a').active).toBe(false)
        expect(section(component, 'ns-c').expanded).toBe(true)
      })

      it('gives the active section the cases of the case state, and the others those of the sections service', () => {
        const component = makeComponent({ ns: 'ns-a' }, [caseWith('c-active')], {
          namespaces: three,
          allNamespaces: true,
        })
        const heldCase = { id: 'c-b' } as Case
        sectionsMock.casesOf.mockImplementation((id: string) => (id === 'ns-b' ? [heldCase] : null))
        sectionsMock.overrides.set({ ...sectionsMock.overrides() })

        expect(section(component, 'ns-a').cases?.map((item) => item.id)).toEqual(['c-active'])
        expect(section(component, 'ns-b').cases).toEqual([heldCase])
      })

      it('gives a collapsed section no cases', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
        sectionsMock.casesOf.mockReturnValue([{ id: 'x' } as Case])
        sectionsMock.overrides.set({ ...sectionsMock.overrides() })

        expect(section(component, 'ns-c').cases).toBeNull()
      })

      describe('projects of a section (#2158)', () => {
        const projectOf = (id: string, ns: string, accessible = true) => ({ id, namespaceId: ns, name: id, accessible })

        it('gives the active section its accessible projects once they are listed for it, and null before', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          projectStateMock.projects.set([projectOf('p-1', 'ns-a'), projectOf('p-locked', 'ns-a', false)])

          // Not listed for the namespace of the URL yet: the section waits.
          expect(section(component, 'ns-a').projects).toBeNull()

          projectStateMock.listedNamespaceId.set('ns-a')
          expect(section(component, 'ns-a').projects?.map((p) => p.id)).toEqual(['p-1'])
        })

        it('does not give the active section the projects listed for another namespace', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          projectStateMock.projects.set([projectOf('p-x', 'ns-z')])
          projectStateMock.listedNamespaceId.set('ns-z')

          expect(section(component, 'ns-a').projects).toBeNull()
        })

        it('gives an expanded section that is not active the accessible projects its service holds', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          sectionsMock.projectsOf.mockImplementation((id: string) =>
            id === 'ns-b' ? [projectOf('p-b', 'ns-b'), projectOf('p-hidden', 'ns-b', false)] : null
          )
          sectionsMock.overrides.set({ ...sectionsMock.overrides() })

          expect(section(component, 'ns-b').projects?.map((p) => p.id)).toEqual(['p-b'])
          expect(sectionsMock.projectsOf).toHaveBeenCalledWith('ns-b')
        })

        it('gives a section whose projects are not held yet null', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

          expect(section(component, 'ns-b').projects).toBeNull()
        })

        it('gives a collapsed section no projects, held or not', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          sectionsMock.projectsOf.mockReturnValue([projectOf('p-c', 'ns-c')])
          sectionsMock.overrides.set({ ...sectionsMock.overrides() })

          expect(section(component, 'ns-c').projects).toBeNull()
        })

        it('opens a project of another namespace in that namespace', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          routerMock.navigate.mockClear()

          component['onSectionAction']({
            kind: 'project',
            namespaceId: 'ns-b',
            action: { kind: 'open-project', projectId: 'p-b' },
          })

          expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
            queryParams: { ns: 'ns-b', project: 'p-b' },
          })
        })

        it('ignores any other action on the projects of another namespace: nothing folds or opens a menu there', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          routerMock.navigate.mockClear()

          component['onSectionAction']({
            kind: 'project',
            namespaceId: 'ns-b',
            action: { kind: 'toggle', projectId: 'p-b' },
          })
          component['onSectionAction']({ kind: 'project', namespaceId: 'ns-b', action: { kind: 'create-project' } })

          expect(routerMock.navigate).not.toHaveBeenCalled()
          expect(projectStateMock.setFavorite).not.toHaveBeenCalled()
        })

        it('keeps the actions of the active section going through the tree handlers', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
          routerMock.navigate.mockClear()

          component['onSectionAction']({
            kind: 'project',
            namespaceId: 'ns-a',
            action: { kind: 'open-project', projectId: 'p-1' },
          })

          expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
            queryParams: { ns: 'ns-a', project: 'p-1' },
          })
        })
      })

      it.each([
        [R.MEMBER, false],
        [R.MAINTAINER, false],
        [R.ADMIN, true],
      ])('gives a %s of the namespace case write rights: %s', (role, canWrite) => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [{ id: 'ns-a', name: 'Alpha', role }],
          allNamespaces: true,
        })

        expect(component['canWriteCasesOfNamespace']()).toBe(canWrite)
        expect(component['canWriteActiveCase']()).toBe(canWrite)
      })

      it('gives a platform admin case write rights', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [{ id: 'ns-a', name: 'Alpha', role: R.MEMBER }],
          allNamespaces: true,
          isAdmin: true,
        })

        expect(component['canWriteCasesOfNamespace']()).toBe(true)
      })

      it.each([R.MEMBER, R.MAINTAINER])(
        'lists only their own cases for a %s, whatever the namespace setting',
        (role) => {
          const component = makeComponent({ ns: 'ns-a' }, [], {
            namespaces: [{ id: 'ns-a', name: 'Alpha', role, adminCaseListingEffective: AdminCaseListing.ALL }],
            allNamespaces: true,
          })

          expect(component['adminCaseListing']()).toBe(AdminCaseListing.OWN)
          expect(component['effectiveListMode']()).toBe('mine')
        }
      )

      it('offers the Mine / All switch only on the namespaces set to SWITCH for an administrator', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [
            { id: 'ns-a', name: 'Alpha', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.SWITCH },
            { id: 'ns-b', name: 'Bravo', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.ALL },
            { id: 'ns-c', name: 'Charlie', role: R.MEMBER, adminCaseListingEffective: AdminCaseListing.SWITCH },
          ],
          allNamespaces: true,
        })

        expect(section(component, 'ns-a').canSwitchListMode).toBe(true)
        expect(section(component, 'ns-b').canSwitchListMode).toBe(false)
        expect(section(component, 'ns-c').canSwitchListMode).toBe(false)
      })

      it('shows the list in force: the active one from the case state, the others imposed or chosen', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [
            { id: 'ns-a', name: 'Alpha', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.SWITCH },
            { id: 'ns-b', name: 'Bravo', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.ALL },
            { id: 'ns-c', name: 'Charlie', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.SWITCH },
          ],
          allNamespaces: true,
          listMode: 'all',
        })
        sectionsMock.listModeOf.mockReturnValue('all')
        sectionsMock.overrides.set({ ...sectionsMock.overrides() })

        expect(section(component, 'ns-a').listMode).toBe('all')
        expect(section(component, 'ns-b').listMode).toBe('all')
        expect(section(component, 'ns-c').listMode).toBe('all')
      })
    })

    describe('with a project in view (#2156)', () => {
      const starred = [
        { id: 'ns-a', name: 'Alpha', role: R.MEMBER, favorite: true },
        { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
      ]
      /** The namespace-level list the projects-cases service holds while a project is in view. */
      const holdNamespaceLevel = (): void =>
        projectCasesMock.casesOf.mockImplementation((key: string) =>
          key === 'namespace:ns-a' ? [caseWith('ns-level')] : null
        )
      const idsOfCases = (cases: Case[] | null): string[] | undefined => cases?.map((item) => item.id)

      it('keeps the namespace-level cases in the active section, never the project ones', () => {
        const component = makeComponent({ ns: 'ns-a', project: 'p-1' }, [caseWith('in-project')], {
          namespaces: three,
          allNamespaces: true,
          beforeInit: holdNamespaceLevel,
        })

        expect(idsOfCases(section(component, 'ns-a').cases)).toEqual(['ns-level'])
      })

      it('shows no project cases while the namespace-level list is not known yet: loading', () => {
        const component = makeComponent({ ns: 'ns-a', project: 'p-1' }, [caseWith('in-project')], {
          namespaces: three,
          allNamespaces: true,
        })

        expect(section(component, 'ns-a').cases).toBeNull()
      })

      it('falls back on the list cached for the namespace while the namespace-level list is not known yet', () => {
        const cached = caseWith('cached')
        const component = makeComponent({ ns: 'ns-a', project: 'p-1' }, [caseWith('in-project')], {
          namespaces: three,
          allNamespaces: true,
          beforeInit: () => sectionsMock.casesOf.mockImplementation((id: string) => (id === 'ns-a' ? [cached] : null)),
        })

        expect(section(component, 'ns-a').cases).toEqual([cached])
      })

      it('returns to the live namespace-level list once the project is deselected', () => {
        const component = makeComponent({ ns: 'ns-a', project: 'p-1' }, [caseWith('in-project')], {
          namespaces: three,
          allNamespaces: true,
          beforeInit: holdNamespaceLevel,
        })

        caseStateMock.listedProjectId.set(null)
        casesMock.set([caseWith('live')])
        queryParams$.next({ ns: 'ns-a' })
        TestBed.flushEffects()

        expect(idsOfCases(section(component, 'ns-a').cases)).toEqual(['live'])
      })

      it('hands the namespace-level list, not the project cases, to the section of the namespace it leaves', () => {
        makeComponent({ ns: 'ns-a', project: 'p-1' }, [caseWith('in-project')], {
          namespaces: starred,
          allNamespaces: true,
          beforeInit: holdNamespaceLevel,
        })
        sectionsMock.seed.mockClear()

        caseStateMock.listedNamespaceId.set(null)
        casesMock.set([])
        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()

        expect(sectionsMock.seed).toHaveBeenCalledTimes(1)
        expect(sectionsMock.seed).toHaveBeenCalledWith('ns-a', [expect.objectContaining({ id: 'ns-level' })], 'mine')
      })
    })

    describe('across a namespace switch', () => {
      const starred = [
        { id: 'ns-a', name: 'Alpha', role: R.MEMBER, favorite: true },
        { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
      ]
      const caseA = { id: 'c-a' } as Case
      const caseB = { id: 'c-b' } as Case

      /** Switches to ns-b the way the state service does: the list is cleared and its namespace unknown until the answer. */
      function switchToB(): void {
        caseStateMock.listedNamespaceId.set(null)
        casesMock.set([])
        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()
      }

      it('keeps showing the cached list of the namespace it switches to until its own list arrives', () => {
        const cachedB = { id: 'c-cached' } as Case
        const component = makeComponent({ ns: 'ns-a' }, [caseA], { namespaces: starred, allNamespaces: true })
        sectionsMock.casesOf.mockImplementation((id: string) => (id === 'ns-b' ? [cachedB] : null))

        switchToB()

        expect(section(component, 'ns-b').active).toBe(true)
        expect(section(component, 'ns-b').cases).toEqual([cachedB])
      })

      it('shows the list of the new namespace as soon as the case state holds it', () => {
        const component = makeComponent({ ns: 'ns-a' }, [caseA], { namespaces: starred, allNamespaces: true })
        sectionsMock.casesOf.mockImplementation((id: string) => (id === 'ns-b' ? [{ id: 'c-cached' } as Case] : null))
        switchToB()

        casesMock.set([caseB])
        caseStateMock.listedNamespaceId.set('ns-b')

        expect(section(component, 'ns-b').cases).toEqual([caseB])
      })

      it('loads (null) rather than shows an empty list when nothing is cached for the new namespace', () => {
        const component = makeComponent({ ns: 'ns-a' }, [caseA], { namespaces: starred, allNamespaces: true })

        switchToB()

        expect(section(component, 'ns-b').cases).toBeNull()
      })

      it('hands the list of the namespace it leaves to the sections service, before holding it', () => {
        makeComponent({ ns: 'ns-a' }, [caseA], { namespaces: starred, allNamespaces: true })
        sectionsMock.hold.mockClear()

        switchToB()

        expect(sectionsMock.seed).toHaveBeenCalledWith('ns-a', [caseA], 'mine')
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-a', 'mine')
        expect(sectionsMock.seed.mock.invocationCallOrder[0]).toBeLessThan(
          sectionsMock.hold.mock.invocationCallOrder[sectionsMock.hold.mock.calls.length - 1]
        )
      })

      it('hands over the list as the open chat left it, live patches included', () => {
        makeComponent({ ns: 'ns-a' }, [caseA], { namespaces: starred, allNamespaces: true })
        const patched = { id: 'c-a', title: 'Renamed' } as Case
        casesMock.set([patched])
        TestBed.flushEffects()

        switchToB()

        expect(sectionsMock.seed).toHaveBeenCalledWith('ns-a', [patched], 'mine')
      })

      it('hands over the list mode the namespace was viewed in, so that its hold does not wipe the list', () => {
        makeComponent({ ns: 'ns-a' }, [caseA], {
          namespaces: [
            {
              id: 'ns-a',
              name: 'Alpha',
              role: R.ADMIN,
              favorite: true,
              adminCaseListingEffective: AdminCaseListing.ALL,
            },
            { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
          ],
          allNamespaces: true,
          listMode: 'all',
        })
        sectionsMock.hold.mockClear()

        switchToB()

        expect(sectionsMock.seed).toHaveBeenCalledWith('ns-a', [caseA], 'all')
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-a', 'all')
      })

      it('never seeds a namespace left collapsed, not even when it is expanded later', () => {
        const component = makeComponent({ ns: 'ns-a' }, [caseA], {
          namespaces: [
            { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
            { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
          ],
          allNamespaces: true,
        })

        switchToB()
        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-a' })
        TestBed.flushEffects()

        expect(sectionsMock.setExpanded).toHaveBeenCalledWith('ns-a', true)
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-a', 'mine')
        expect(sectionsMock.seed).not.toHaveBeenCalled()
      })

      it('hands nothing over for a namespace that is not shown as a held section once left', () => {
        makeComponent({ ns: 'ns-a' }, [caseA], {
          namespaces: [
            { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
            { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
          ],
          allNamespaces: true,
        })

        switchToB()

        expect(sectionsMock.seed).not.toHaveBeenCalled()
      })

      it('keeps the single list (menu mode, mobile drawer) on the cleared list of the case state', () => {
        const component = makeComponent({ ns: 'ns-a' }, [caseA], { namespaces: starred, allNamespaces: true })

        switchToB()

        expect(component['cases']()).toEqual([])
      })
    })

    describe('which lists are held', () => {
      it('holds the expanded namespaces that are not the active one, and nothing else', () => {
        makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

        expect(sectionsMock.hold).toHaveBeenCalledTimes(1)
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-b', 'mine')
      })

      it('holds nothing when the mode is off', () => {
        makeComponent({ ns: 'ns-a' }, [], { namespaces: three })

        expect(sectionsMock.hold).not.toHaveBeenCalled()
      })

      it('holds a section once the user expands it', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-c' })
        TestBed.flushEffects()

        expect(sectionsMock.setExpanded).toHaveBeenCalledWith('ns-c', true)
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-c', 'mine')
      })

      it('releases a section the user collapses', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-b' })
        TestBed.flushEffects()

        expect(sectionsMock.setExpanded).toHaveBeenCalledWith('ns-b', false)
        expect(sectionsMock.release).toHaveBeenCalledWith('ns-b')
      })

      it('releases the namespace that becomes active, and holds the one that stops being active when it stays expanded', () => {
        const starred = [
          { id: 'ns-a', name: 'Alpha', role: R.MEMBER, favorite: true },
          { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
        ]
        makeComponent({ ns: 'ns-a' }, [], { namespaces: starred, allNamespaces: true })
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-b', 'mine')
        sectionsMock.hold.mockClear()

        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()

        expect(sectionsMock.release).toHaveBeenCalledWith('ns-b')
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-a', 'mine')
      })

      it('lets a namespace that was only expanded because it was active collapse once it is left', () => {
        makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
        sectionsMock.hold.mockClear()

        queryParams$.next({ ns: 'ns-b' })
        TestBed.flushEffects()

        expect(sectionsMock.hold).not.toHaveBeenCalledWith('ns-a', expect.anything())
      })

      it('releases everything when the mode is turned off', () => {
        makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

        allNamespacesPref.set(false)
        TestBed.flushEffects()

        expect(sectionsMock.release).toHaveBeenCalledWith('ns-b')
      })

      it('imposes the list a namespace sets, and leaves a SWITCH one to the caller', () => {
        makeComponent({ ns: 'ns-a' }, [], {
          namespaces: [
            { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
            {
              id: 'ns-b',
              name: 'Bravo',
              role: R.ADMIN,
              favorite: true,
              adminCaseListingEffective: AdminCaseListing.ALL,
            },
            {
              id: 'ns-c',
              name: 'Charlie',
              role: R.ADMIN,
              favorite: true,
              adminCaseListingEffective: AdminCaseListing.SWITCH,
            },
          ],
          allNamespaces: true,
        })

        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-b', 'all')
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-c', null)
      })
    })

    describe('actions', () => {
      function makeSections() {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
        routerMock.navigate.mockClear()
        return component
      }

      it('folds and unfolds the active namespace without navigating, and keeps its list', () => {
        const component = makeComponent({ ns: 'ns-a' }, [caseWith('c-1')], { namespaces: three, allNamespaces: true })
        routerMock.navigate.mockClear()

        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-a' })
        TestBed.flushEffects()

        expect(sectionsMock.setExpanded).toHaveBeenLastCalledWith('ns-a', false)
        expect(section(component, 'ns-a').expanded).toBe(false)
        expect(section(component, 'ns-a').active).toBe(true)
        expect(section(component, 'ns-a').cases?.map((item) => item.id)).toEqual(['c-1'])

        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-a' })
        TestBed.flushEffects()

        expect(sectionsMock.setExpanded).toHaveBeenLastCalledWith('ns-a', true)
        expect(section(component, 'ns-a').expanded).toBe(true)
        expect(routerMock.navigate).not.toHaveBeenCalled()
        expect(sectionsMock.hold).not.toHaveBeenCalledWith('ns-a', expect.anything())
      })

      it('can fold every namespace at once', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-a' })
        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-b' })
        TestBed.flushEffects()

        expect(component['sections']().every((item) => !item.expanded)).toBe(true)
      })

      it('folds the active personal namespace too', () => {
        const component = makeComponent({ ns: 'ns-me' }, [], {
          namespaces: [{ id: 'ns-me', name: 'Me', role: R.ADMIN, personal: true }, ...three],
          allNamespaces: true,
        })

        component['onSectionAction']({ kind: 'toggle', namespaceId: 'ns-me' })
        TestBed.flushEffects()

        expect(sectionsMock.setExpanded).toHaveBeenCalledWith('ns-me', false)
        expect(section(component, 'ns-me').expanded).toBe(false)
      })

      it('opens the composer of the namespace a new case is asked in', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'create', namespaceId: 'ns-b' })

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-b' } })
      })

      it('opens the settings of the namespace it is asked for', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'configure', namespaceId: 'ns-b' })

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos', 'ns-b'])
      })

      it('stars a namespace through the existing handler', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'star-namespace', namespaceId: 'ns-c', starred: true })

        expect(namespaceControllerMock.starNamespace).toHaveBeenCalledWith('ns-c')
        expect(component['namespaces']().find((item) => item.id === 'ns-c')?.favorite).toBe(true)
      })

      it('opens a case of the active namespace like the single list does', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'select-case', namespaceId: 'ns-a', caseId: 'c-1' })

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: 'ns-a', case: 'c-1' },
        })
      })

      it('opens a case of another namespace in that namespace, which becomes the active one', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'select-case', namespaceId: 'ns-b', caseId: 'c-9' })

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: 'ns-b', case: 'c-9' },
        })
      })

      it('opens the sub-case composer in the namespace of the parent', () => {
        const component = makeSections()

        component['onSectionAction']({ kind: 'create-sub-case', namespaceId: 'ns-b', parentCaseId: 'root' })
        component['onSectionAction']({ kind: 'create-sub-case', namespaceId: 'ns-a', parentCaseId: 'root' })

        expect(routerMock.navigate).toHaveBeenNthCalledWith(1, ['/agentos/home'], {
          queryParams: { ns: 'ns-b', parentCase: 'root' },
        })
        expect(routerMock.navigate).toHaveBeenNthCalledWith(2, ['/agentos/home'], {
          queryParams: { ns: 'ns-a', parentCase: 'root' },
        })
      })

      describe('on a case of the active namespace', () => {
        it('goes through the case state, never the sections service', () => {
          const component = makeSections()

          component['onSectionAction']({ kind: 'star-case', namespaceId: 'ns-a', caseId: 'c-1', starred: true })
          component['onSectionAction']({ kind: 'rename-case', namespaceId: 'ns-a', caseId: 'c-1', title: 'New' })
          component['onSectionAction']({ kind: 'delete-case', namespaceId: 'ns-a', caseId: 'c-1' })

          expect(caseStateMock.setStarred).toHaveBeenCalledWith('c-1', true)
          expect(caseStateMock.renameCase).toHaveBeenCalledWith('c-1', 'New')
          expect(caseStateMock.deleteCase).toHaveBeenCalledWith('c-1')
          expect(sectionsMock.setStarred).not.toHaveBeenCalled()
          expect(sectionsMock.rename).not.toHaveBeenCalled()
          expect(sectionsMock.delete).not.toHaveBeenCalled()
        })

        it('still leaves the open case when it is deleted', () => {
          const component = makeComponent({ ns: 'ns-a', case: 'c-1' }, [caseWith('c-1')], {
            namespaces: three,
            allNamespaces: true,
          })
          routerMock.navigate.mockClear()

          component['onSectionAction']({ kind: 'delete-case', namespaceId: 'ns-a', caseId: 'c-1' })

          expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-a' } })
        })

        it('follows the Mine / All pick of the active namespace through the case state', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], {
            namespaces: [
              { id: 'ns-a', name: 'Alpha', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.SWITCH },
            ],
            allNamespaces: true,
            isAdmin: true,
          })

          component['onSectionAction']({ kind: 'list-mode', namespaceId: 'ns-a', mode: 'all' })

          expect(caseStateMock.setListMode).toHaveBeenCalledWith('all')
          expect(sectionsMock.setListMode).not.toHaveBeenCalled()
        })
      })

      describe('on a case of another namespace', () => {
        it('goes through the sections service, never the case state', () => {
          const component = makeSections()

          component['onSectionAction']({ kind: 'star-case', namespaceId: 'ns-b', caseId: 'c-9', starred: true })
          component['onSectionAction']({ kind: 'rename-case', namespaceId: 'ns-b', caseId: 'c-9', title: 'New' })
          component['onSectionAction']({ kind: 'delete-case', namespaceId: 'ns-b', caseId: 'c-9' })
          component['onSectionAction']({ kind: 'kill-case', namespaceId: 'ns-b', caseId: 'c-9' })

          expect(sectionsMock.setStarred).toHaveBeenCalledWith('ns-b', 'c-9', true)
          expect(sectionsMock.rename).toHaveBeenCalledWith('ns-b', 'c-9', 'New')
          expect(sectionsMock.delete).toHaveBeenCalledWith('ns-b', 'c-9')
          expect(sectionsMock.kill).toHaveBeenCalledWith('ns-b', 'c-9')
          expect(caseStateMock.setStarred).not.toHaveBeenCalled()
          expect(caseStateMock.renameCase).not.toHaveBeenCalled()
          expect(caseStateMock.deleteCase).not.toHaveBeenCalled()
        })

        it('does not navigate when a case is deleted there: the open case is in the active namespace', () => {
          const component = makeComponent({ ns: 'ns-a', case: 'c-1' }, [caseWith('c-1')], {
            namespaces: three,
            allNamespaces: true,
          })
          routerMock.navigate.mockClear()

          component['onSectionAction']({ kind: 'delete-case', namespaceId: 'ns-b', caseId: 'c-9' })

          expect(routerMock.navigate).not.toHaveBeenCalled()
        })

        it.each([
          { kind: 'star-case' as const, extra: { starred: true }, mock: 'setStarred' as const },
          { kind: 'rename-case' as const, extra: { title: 'New' }, mock: 'rename' as const },
          { kind: 'kill-case' as const, extra: {}, mock: 'kill' as const },
        ])('logs and alerts when the server refuses ($kind)', ({ kind, extra, mock }) => {
          const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
          const alertSpy = jest.spyOn(window, 'alert').mockImplementation(() => undefined)
          const component = makeSections()
          sectionsMock[mock].mockReturnValue(throwError(() => new Error('boom')))

          component['onSectionAction']({ kind, namespaceId: 'ns-b', caseId: 'c-9', ...extra } as never)

          expect(errorSpy).toHaveBeenCalled()
          expect(alertSpy).toHaveBeenCalled()
        })

        it('applies the Mine / All pick only to a namespace set to SWITCH', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], {
            namespaces: [
              { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
              { id: 'ns-b', name: 'Bravo', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.SWITCH },
              { id: 'ns-c', name: 'Charlie', role: R.ADMIN, adminCaseListingEffective: AdminCaseListing.ALL },
            ],
            allNamespaces: true,
          })

          component['onSectionAction']({ kind: 'list-mode', namespaceId: 'ns-b', mode: 'all' })
          component['onSectionAction']({ kind: 'list-mode', namespaceId: 'ns-c', mode: 'mine' })

          expect(sectionsMock.setListMode).toHaveBeenCalledTimes(1)
          expect(sectionsMock.setListMode).toHaveBeenCalledWith('ns-b', 'all')
        })
      })
    })

    it('switches namespace like the menu does when a badge of the compact sidebar emits a pick', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: two, allNamespaces: true })
      routerMock.navigate.mockClear()

      component['onNamespaceSelected'](two[1] as never)

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-b' } })
      expect(component['selectedNamespace']()?.id).toBe('ns-b')
    })

    describe('search', () => {
      const searchable = () => makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })

      it('opens every section and holds every namespace once the text is long enough', () => {
        const component = searchable()
        sectionsMock.hold.mockClear()

        component['sidebarFilter'].set('plan')
        TestBed.flushEffects()

        expect(component['sections']().every((item) => item.expanded)).toBe(true)
        expect(sectionsMock.hold).toHaveBeenCalledWith('ns-c', 'mine')
      })

      it('does not search with a single letter: nothing more is opened or loaded', () => {
        const component = searchable()
        sectionsMock.hold.mockClear()

        component['sidebarFilter'].set('p')
        TestBed.flushEffects()

        expect(section(component, 'ns-c').expanded).toBe(false)
        expect(sectionsMock.hold).not.toHaveBeenCalled()
      })

      it('does not change what the user chose: the sections go back when the search ends', () => {
        const component = searchable()
        component['sidebarFilter'].set('plan')
        TestBed.flushEffects()

        component['sidebarFilter'].set('')
        TestBed.flushEffects()

        expect(section(component, 'ns-c').expanded).toBe(false)
        expect(sectionsMock.release).toHaveBeenCalledWith('ns-c')
        expect(sectionsMock.setExpanded).not.toHaveBeenCalled()
      })

      it('says it is still searching while the list of an opened namespace has not arrived', () => {
        const component = searchable()
        component['sidebarFilter'].set('plan')
        TestBed.flushEffects()
        expect(component['searchLoading']()).toBe(true)

        sectionsMock.casesOf.mockReturnValue([])
        sectionsMock.overrides.set({ ...sectionsMock.overrides() })

        expect(component['searchLoading']()).toBe(false)
      })

      it('is not searching without a text, nor in the compact rail, nor with the sidebar closed', () => {
        const component = searchable()
        expect(component['searchLoading']()).toBe(false)

        component['sidebarFilter'].set('plan')
        component['sidebarCompact'].set(true)
        TestBed.flushEffects()
        expect(section(component, 'ns-c').expanded).toBe(false)

        component['sidebarCompact'].set(false)
        component['sidebarOpen'].set(false)
        TestBed.flushEffects()
        expect(section(component, 'ns-c').expanded).toBe(false)
      })

      it('is off in menu mode: nothing is loaded for the other namespaces', () => {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three })

        component['sidebarFilter'].set('plan')
        TestBed.flushEffects()

        expect(sectionsMock.hold).not.toHaveBeenCalled()
      })

      describe('from the mobile drawer', () => {
        it('follows the search box of the drawer while it is open: every section opens and every namespace is held', () => {
          const component = searchable()
          sectionsMock.hold.mockClear()

          component['mobileDrawerOpen'].set(true)
          component['mobileFilter'].set('plan')
          TestBed.flushEffects()

          expect(component['sections']().every((item) => item.expanded)).toBe(true)
          expect(sectionsMock.hold).toHaveBeenCalledWith('ns-c', 'mine')
        })

        it('does not search with a single letter', () => {
          const component = searchable()
          sectionsMock.hold.mockClear()

          component['mobileDrawerOpen'].set(true)
          component['mobileFilter'].set('p')
          TestBed.flushEffects()

          expect(section(component, 'ns-c').expanded).toBe(false)
          expect(sectionsMock.hold).not.toHaveBeenCalled()
        })

        it('ends with the drawer, and releases what it held without changing the sections the user chose', () => {
          const component = searchable()
          component['mobileDrawerOpen'].set(true)
          component['mobileFilter'].set('plan')
          TestBed.flushEffects()

          component['mobileDrawerOpen'].set(false)
          TestBed.flushEffects()

          expect(section(component, 'ns-c').expanded).toBe(false)
          expect(sectionsMock.release).toHaveBeenCalledWith('ns-c')
          expect(sectionsMock.setExpanded).not.toHaveBeenCalled()
        })

        it('reads the box of the drawer, not the one of the sidebar, while the drawer is open', () => {
          const component = searchable()
          sectionsMock.hold.mockClear()

          component['sidebarFilter'].set('plan')
          component['mobileDrawerOpen'].set(true)
          TestBed.flushEffects()

          expect(section(component, 'ns-c').expanded).toBe(false)
          expect(sectionsMock.hold).not.toHaveBeenCalledWith('ns-c', expect.anything())
        })

        it('is off in menu mode: the drawer filters its one list and nothing else is loaded', () => {
          const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three })

          component['mobileDrawerOpen'].set(true)
          component['mobileFilter'].set('plan')
          TestBed.flushEffects()

          expect(sectionsMock.hold).not.toHaveBeenCalled()
        })
      })
    })

    describe('actions of the mobile drawer', () => {
      function makeDrawer() {
        const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: three, allNamespaces: true })
        component['mobileDrawerOpen'].set(true)
        routerMock.navigate.mockClear()
        return component
      }

      it.each([
        { kind: 'select-case' as const, extra: { caseId: 'c-1' } },
        { kind: 'create' as const, extra: {} },
        { kind: 'create-sub-case' as const, extra: { parentCaseId: 'c-1' } },
        { kind: 'configure' as const, extra: {} },
      ])('closes the drawer when it navigates ($kind)', ({ kind, extra }) => {
        const component = makeDrawer()

        component['onMobileSectionAction']({ kind, namespaceId: 'ns-b', ...extra } as never)

        expect(component['mobileDrawerOpen']()).toBe(false)
        expect(routerMock.navigate).toHaveBeenCalled()
      })

      it.each([
        { action: { kind: 'toggle' as const, namespaceId: 'ns-b' } },
        { action: { kind: 'star-namespace' as const, namespaceId: 'ns-b', starred: true } },
        { action: { kind: 'list-mode' as const, namespaceId: 'ns-b', mode: 'all' as const } },
        { action: { kind: 'star-case' as const, namespaceId: 'ns-b', caseId: 'c-9', starred: true } },
      ])('keeps the drawer open for $action.kind', ({ action }) => {
        const component = makeDrawer()

        component['onMobileSectionAction'](action)

        expect(component['mobileDrawerOpen']()).toBe(true)
      })

      it('opens a case of another namespace in that namespace, and closes the drawer', () => {
        const component = makeDrawer()

        component['onMobileSectionAction']({ kind: 'select-case', namespaceId: 'ns-b', caseId: 'c-9' })

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: 'ns-b', case: 'c-9' },
        })
        expect(component['mobileDrawerOpen']()).toBe(false)
      })

      it('folds a section through the sections state, leaving the drawer open', () => {
        const component = makeDrawer()

        component['onMobileSectionAction']({ kind: 'toggle', namespaceId: 'ns-b' })

        expect(sectionsMock.setExpanded).toHaveBeenCalledWith('ns-b', expect.any(Boolean))
        expect(component['mobileDrawerOpen']()).toBe(true)
      })
    })
  })

  describe('namespace visibility rule', () => {
    const S = NamespaceListItemRoleEnum.SUPER_ADMIN
    const R = NamespaceListItemRoleEnum
    const SHOW_ALL_KEY = 'agentos.sidebar.namespaces.showAll'
    /** Six namespaces: one over the threshold. */
    const platform = [
      { id: 'ns-me', name: 'Me', role: S, personal: true },
      { id: 'ns-a', name: 'Alpha', role: S },
      { id: 'ns-b', name: 'Bravo', role: S, favorite: true },
      { id: 'ns-c', name: 'Charlie', role: S },
      { id: 'ns-d', name: 'Delta team', role: S },
      { id: 'ns-e', name: 'Echo', role: S },
    ]
    const sectionIds = (component: CaseShellComponent): string[] =>
      component['sections']().map((item) => item.namespace.id)

    beforeEach(() => localStorage.removeItem(SHOW_ALL_KEY))
    afterEach(() => localStorage.removeItem(SHOW_ALL_KEY))

    it('collapsed: gets a section for the personal, starred and open namespaces, the others counted as hidden', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: platform, allNamespaces: true, isAdmin: true })

      expect(sectionIds(component)).toEqual(['ns-me', 'ns-b', 'ns-a'])
      expect(component['hiddenNamespaces']().map((item) => item.id)).toEqual(['ns-c', 'ns-d', 'ns-e'])
      expect(component['canShowLessNamespaces']()).toBe(false)
    })

    it('expands every namespace into a section on onNamespaceListToggled, and offers Show less', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: platform, allNamespaces: true, isAdmin: true })

      component['onNamespaceListToggled']()

      expect(sectionIds(component)).toEqual(['ns-me', 'ns-b', 'ns-a', 'ns-c', 'ns-d', 'ns-e'])
      expect(component['hiddenNamespaces']()).toEqual([])
      expect(component['canShowLessNamespaces']()).toBe(true)
      expect(localStorage.getItem(SHOW_ALL_KEY)).toBe('true')
    })

    it('collapses again on a second onNamespaceListToggled', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: platform, allNamespaces: true, isAdmin: true })

      component['onNamespaceListToggled']()
      component['onNamespaceListToggled']()

      expect(sectionIds(component)).toEqual(['ns-me', 'ns-b', 'ns-a'])
      expect(component['canShowLessNamespaces']()).toBe(false)
    })

    it('starts expanded when the stored choice says so', () => {
      localStorage.setItem(SHOW_ALL_KEY, 'true')

      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: platform, allNamespaces: true })

      expect(sectionIds(component)).toHaveLength(6)
      expect(component['canShowLessNamespaces']()).toBe(true)
    })

    it('gets a section for a hidden namespace whose name is searched, and loads only what is shown', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: platform, allNamespaces: true, isAdmin: true })
      sectionsMock.hold.mockClear()

      component['sidebarFilter'].set('delta')
      TestBed.flushEffects()

      expect(sectionIds(component)).toContain('ns-d')
      expect(sectionsMock.hold).toHaveBeenCalledWith('ns-d', 'mine')
      expect(sectionsMock.hold).not.toHaveBeenCalledWith('ns-c', expect.anything())
      expect(sectionsMock.hold).not.toHaveBeenCalledWith('ns-e', expect.anything())
    })

    it('hides nothing with 5 namespaces or fewer, for a platform admin too', () => {
      const five = platform.slice(0, 5)
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: five, allNamespaces: true, isAdmin: true })

      expect(sectionIds(component)).toHaveLength(5)
      expect(component['hiddenNamespaces']()).toEqual([])
      expect(component['canShowLessNamespaces']()).toBe(false)
    })

    it('hides nothing for a regular user with few namespaces, even after starring one', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], {
        namespaces: [
          { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
          { id: 'ns-b', name: 'Bravo', role: R.ADMIN, favorite: true },
        ],
        allNamespaces: true,
      })

      expect(sectionIds(component)).toEqual(['ns-b', 'ns-a'])
      expect(component['hiddenNamespaces']()).toEqual([])
    })

    it('applies to a regular user above the threshold exactly like to a platform admin', () => {
      const member = platform.map((item) => ({ ...item, role: R.MEMBER }))
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: member, allNamespaces: true })

      expect(sectionIds(component)).toEqual(['ns-me', 'ns-b', 'ns-a'])
      expect(component['hiddenNamespaces']()).toHaveLength(3)
    })

    it('has nothing hidden and no Show less outside the "All at once" mode', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: platform, isAdmin: true })

      expect(component['hiddenNamespaces']()).toEqual([])
      expect(component['canShowLessNamespaces']()).toBe(false)
    })
  })

  describe('sidebar width', () => {
    afterEach(() => localStorage.removeItem('agentos.sidebar.width'))

    it('never starts narrower than 300px, even from an older stored width', () => {
      localStorage.setItem('agentos.sidebar.width', '220')
      const component = makeComponent({ ns: NS_ID })

      expect(component['sidebarWidth']()).toBe(300)
    })

    it('keeps a stored width of 300px or more', () => {
      localStorage.setItem('agentos.sidebar.width', '480')
      const component = makeComponent({ ns: NS_ID })

      expect(component['sidebarWidth']()).toBe(480)
    })
  })

  describe('unread cases', () => {
    it('starts the unread state, and hands its ids to the sidebar', () => {
      const component = makeComponent({ ns: NS_ID })
      unreadMock.unreadCaseIds.set(new Set(['c-9']))

      expect(unreadMock.start).toHaveBeenCalledTimes(1)
      expect(component['unreadCaseIds']().has('c-9')).toBe(true)
    })

    it('marks the case read when it is opened, so that its title stops being bold', () => {
      unreadMock = makeUnreadStub()
      makeComponent({ ns: NS_ID, case: 'c-1' })
      unreadMock.unreadCaseIds.set(new Set(['c-1']))
      TestBed.flushEffects()

      expect(unreadMock.markCaseRead).toHaveBeenCalledWith('c-1')
    })

    it('leaves the unread cases that are not open alone', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' })
      unreadMock.unreadCaseIds.set(new Set(['c-2']))
      TestBed.flushEffects()

      expect(unreadMock.markCaseRead).not.toHaveBeenCalled()
      expect(component['unreadCaseIds']().has('c-2')).toBe(true)
    })
  })

  describe('projects (#2121)', () => {
    const P_ID = 'p-1'
    const projectCase = (id: string, projectId: string | null): Case =>
      ({ id, namespaceId: NS_ID, projectId }) as unknown as Case

    it('loads the case list of the project in view, and selects it', () => {
      makeComponent({ ns: NS_ID, project: P_ID })

      expect(caseStateMock.loadCases).toHaveBeenCalledWith(NS_ID, P_ID)
      expect(projectStateMock.select).toHaveBeenCalledWith(P_ID)
    })

    it('loads the namespace-level list, and selects no project, without the param', () => {
      makeComponent({ ns: NS_ID })

      expect(caseStateMock.loadCases).toHaveBeenCalledWith(NS_ID, null)
      expect(projectStateMock.select).toHaveBeenCalledWith(null)
    })

    describe('moving a case to a project or back', () => {
      const admin = NamespaceListItemRoleEnum.ADMIN
      const inProject = (id: string, projectId: string | null, parentCaseId?: string): Case =>
        ({ id, namespaceId: NS_ID, projectId, ...(parentCaseId ? { parentCaseId } : {}) }) as unknown as Case

      it('is offered to an admin of the namespace only', () => {
        expect(makeComponent({ ns: NS_ID }, [], { namespaceRole: admin })['canMoveCases']()).toBe(true)
        TestBed.resetTestingModule()
        expect(
          makeComponent({ ns: NS_ID }, [], { namespaceRole: NamespaceListItemRoleEnum.MEMBER })['canMoveCases']()
        ).toBe(false)
      })

      it('opens the dialog on the case, and refuses it to a caller who cannot move', () => {
        const allowed = makeComponent({ ns: NS_ID }, [inProject('c-1', null)], { namespaceRole: admin })
        allowed['onMoveRequested']('c-1')
        expect(allowed['moveCaseId']()).toBe('c-1')

        TestBed.resetTestingModule()
        const member = makeComponent({ ns: NS_ID }, [inProject('c-1', null)], {
          namespaceRole: NamespaceListItemRoleEnum.MEMBER,
        })
        member['onMoveRequested']('c-1')
        expect(member['moveCaseId']()).toBeNull()
      })

      it('gives the dialog the project the case is in now', () => {
        const component = makeComponent({ ns: NS_ID }, [inProject('c-1', P_ID)], { namespaceRole: admin })

        component['onMoveRequested']('c-1')

        expect(component['moveCaseProjectId']()).toBe(P_ID)
      })

      it('opens it from the "All at once" sections, for the active namespace only', () => {
        const component = makeComponent({ ns: NS_ID }, [inProject('c-1', null)], { namespaceRole: admin })

        component['onSectionAction']({ kind: 'move-case', namespaceId: 'ns-other', caseId: 'c-1' })
        expect(component['moveCaseId']()).toBeNull()

        component['onSectionAction']({ kind: 'move-case', namespaceId: NS_ID, caseId: 'c-1' })
        expect(component['moveCaseId']()).toBe('c-1')
      })

      it('closes the mobile drawer before opening it', () => {
        const component = makeComponent({ ns: NS_ID }, [inProject('c-1', null)], { namespaceRole: admin })
        component['mobileDrawerOpen'].set(true)

        component['onMobileMoveRequested']('c-1')

        expect(component['mobileDrawerOpen']()).toBe(false)
        expect(component['moveCaseId']()).toBe('c-1')
      })

      it('reloads the list and the projects once the case is moved', () => {
        const component = makeComponent({ ns: NS_ID }, [inProject('c-1', null)], { namespaceRole: admin })
        component['onMoveRequested']('c-1')

        component['onCaseMoved'](inProject('c-1', P_ID) as never)

        expect(component['moveCaseId']()).toBeNull()
        expect(caseStateMock.reloadCurrent).toHaveBeenCalled()
        expect(projectStateMock.refresh).toHaveBeenCalled()
      })

      it('follows the open case to its new project', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' }, [inProject('c-1', null)], {
          namespaceRole: admin,
        })
        routerMock.navigate.mockClear()
        component['onMoveRequested']('c-1')

        component['onCaseMoved'](inProject('c-1', P_ID) as never)

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: P_ID, case: 'c-1' },
        })
      })

      it('follows a sub-case of the moved case too, and drops the project when moved back to the namespace', () => {
        const component = makeComponent(
          { ns: NS_ID, project: P_ID, case: 'child' },
          [inProject('root', P_ID), inProject('child', P_ID, 'root')],
          { namespaceRole: admin }
        )
        routerMock.navigate.mockClear()
        component['onMoveRequested']('root')

        component['onCaseMoved'](inProject('root', null) as never)

        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, case: 'child' },
        })
      })

      it('leaves the URL alone when the moved case is not the one open', () => {
        const component = makeComponent(
          { ns: NS_ID, case: 'other' },
          [inProject('c-1', null), inProject('other', null)],
          {
            namespaceRole: admin,
          }
        )
        routerMock.navigate.mockClear()
        component['onMoveRequested']('c-1')

        component['onCaseMoved'](inProject('c-1', P_ID) as never)

        expect(routerMock.navigate).not.toHaveBeenCalled()
      })
    })

    describe('project-only mode: a guest reaches a namespace through a project only', () => {
      const GUEST_NS = 'ns-guest'
      const shared = {
        id: P_ID,
        namespaceId: GUEST_NS,
        namespaceName: 'Acme',
        name: 'Roadmap',
        role: 'MEMBER',
        guest: true,
      }
      /** A member of one other namespace, and a guest of a project of GUEST_NS. */
      const asGuest = (queryParams: Record<string, string>) => {
        const component = makeComponent(queryParams, [], {
          namespaces: [{ id: NS_ID, name: 'Mine', role: NamespaceListItemRoleEnum.MEMBER }],
          beforeInit: () => projectStateMock.myProjects.set([shared]),
        })
        TestBed.flushEffects()
        return component
      }

      it("is on when the namespace of the URL is not the caller's but a project of it is", () => {
        const component = asGuest({ ns: GUEST_NS, project: P_ID })

        expect(component['projectOnly']()).toBe(true)
      })

      it('is off for a namespace the caller belongs to', () => {
        const component = asGuest({ ns: NS_ID })

        expect(component['projectOnly']()).toBe(false)
      })

      it('is off for a namespace the caller knows nothing of: no project of it is theirs', () => {
        const component = asGuest({ ns: 'ns-stranger' })

        expect(component['projectOnly']()).toBe(false)
      })

      it('opens no namespace settings: onConfigureNamespace navigates nowhere', () => {
        const component = asGuest({ ns: GUEST_NS, project: P_ID })
        routerMock.navigate.mockClear()

        component['onConfigureNamespace']()

        expect(routerMock.navigate).not.toHaveBeenCalled()
      })

      it('is not redirected to the default namespace: the stand-in is the selected one', () => {
        const component = asGuest({ ns: GUEST_NS, project: P_ID })

        expect(component['selectedNamespace']()?.id).toBe(GUEST_NS)
        expect(component['selectedNamespace']()?.name).toBe('Acme')
        expect(routerMock.navigate).not.toHaveBeenCalledWith(
          ['/agentos/home'],
          expect.objectContaining({ queryParams: { ns: NS_ID } })
        )
      })

      it('loads the cases of the project, never a namespace-level list', () => {
        asGuest({ ns: GUEST_NS, project: P_ID })

        expect(caseStateMock.loadCases).toHaveBeenCalledWith(GUEST_NS, P_ID)
        expect(caseStateMock.loadCases).not.toHaveBeenCalledWith(GUEST_NS, null)
      })

      it('asks for no namespace-level list while no project is chosen, and opens the first project instead', () => {
        asGuest({ ns: GUEST_NS })

        expect(caseStateMock.loadCases).not.toHaveBeenCalled()
        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: GUEST_NS, project: P_ID },
          replaceUrl: true,
        })
      })

      it('does not list the projects of a namespace the caller cannot read', () => {
        asGuest({ ns: GUEST_NS, project: P_ID })

        expect(projectStateMock.loadProjects).not.toHaveBeenCalledWith(GUEST_NS)
      })

      it('lists the own projects of the guest in the sidebar, all accessible', () => {
        const component = asGuest({ ns: GUEST_NS, project: P_ID })

        expect(component['sidebarProjects']()).toEqual([expect.objectContaining({ id: P_ID, accessible: true })])
      })

      it('offers the project in the namespace menu, as long as the caller is outside its namespace', () => {
        const component = asGuest({ ns: NS_ID })

        expect(component['sharedProjects']().map((project: { id: string }) => project.id)).toEqual([P_ID])
        expect(component['showNsPicker']()).toBe(true)
      })

      it('does not offer as shared a project of a namespace the caller belongs to', () => {
        const component = makeComponent({ ns: NS_ID }, [], {
          namespaces: [{ id: GUEST_NS, name: 'Acme', role: NamespaceListItemRoleEnum.MEMBER }],
          beforeInit: () => projectStateMock.myProjects.set([shared]),
        })
        TestBed.flushEffects()

        expect(component['sharedProjects']()).toEqual([])
      })

      it('opens a shared project in its namespace and closes the menu', () => {
        const component = asGuest({ ns: NS_ID })
        component['nsMenuOpen'].set(true)

        component['onSharedProjectSelected'](shared as never)

        expect(component['nsMenuOpen']()).toBe(false)
        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: GUEST_NS, project: P_ID },
        })
      })
    })

    describe('the Projects tree of the sidebar', () => {
      beforeEach(() => localStorage.removeItem('agentos.sidebar.projectNodes'))
      afterEach(() => localStorage.removeItem('agentos.sidebar.projectNodes'))

      it('opens a project in the namespace, keeping nothing of the case, and unfolds its node', () => {
        const component = makeComponent({ ns: NS_ID, case: 'c-1' })

        component['onProjectAction']({ kind: 'open-project', projectId: P_ID })

        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: P_ID },
        })
        expect(component['projectNodeOverrides']()).toEqual({ [P_ID]: true })
      })

      it('folds and unfolds a node without leaving the page, and remembers it in the browser', () => {
        const component = makeComponent({ ns: NS_ID })

        component['onProjectAction']({ kind: 'toggle', projectId: P_ID })
        expect(component['projectNodeOverrides']()).toEqual({ [P_ID]: true })
        component['onProjectAction']({ kind: 'toggle', projectId: P_ID })
        expect(component['projectNodeOverrides']()).toEqual({ [P_ID]: false })

        expect(routerMock.navigate).not.toHaveBeenCalled()
        expect(JSON.parse(localStorage.getItem('agentos.sidebar.projectNodes')!)).toEqual({ [P_ID]: false })
      })

      it('opens the New project dialog, and closes it once the project is created and opened', () => {
        const component = makeComponent({ ns: NS_ID })

        component['onProjectAction']({ kind: 'create-project' })
        expect(component['newProjectOpen']()).toBe(true)

        component['onProjectCreated']({ id: 'p-new' })

        expect(component['newProjectOpen']()).toBe(false)
        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: 'p-new' },
        })
      })

      it('serves the full projects tree of the "All at once" active section, and only the opening of a project of another namespace', () => {
        const component = makeComponent({ ns: NS_ID })

        // Another namespace lists its projects to browse: the name opens the project there...
        component['onSectionAction']({
          kind: 'project',
          namespaceId: 'ns-other',
          action: { kind: 'open-project', projectId: P_ID },
        })
        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: 'ns-other', project: P_ID },
        })

        // ...and nothing else exists there: no fold, no menu, no creation.
        routerMock.navigate.mockClear()
        component['onSectionAction']({
          kind: 'project',
          namespaceId: 'ns-other',
          action: { kind: 'toggle', projectId: P_ID },
        })
        component['onSectionAction']({ kind: 'project', namespaceId: 'ns-other', action: { kind: 'create-project' } })
        expect(routerMock.navigate).not.toHaveBeenCalled()
        expect(component['newProjectOpen']()).toBe(false)
        expect(component['projectNodeOverrides']()).toEqual({})

        component['onSectionAction']({
          kind: 'project',
          namespaceId: NS_ID,
          action: { kind: 'open-project', projectId: P_ID },
        })
        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: P_ID },
        })

        component['onSectionAction']({ kind: 'project', namespaceId: NS_ID, action: { kind: 'create-project' } })
        expect(component['newProjectOpen']()).toBe(true)
      })

      it('closes the mobile drawer when a project of its tree is opened, not when a node is folded', () => {
        const component = makeComponent({ ns: NS_ID })
        component['mobileDrawerOpen'].set(true)

        component['onMobileProjectAction']({ kind: 'toggle', projectId: P_ID })
        expect(component['mobileDrawerOpen']()).toBe(true)

        component['onMobileProjectAction']({ kind: 'open-project', projectId: P_ID })
        expect(component['mobileDrawerOpen']()).toBe(false)
        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: P_ID },
        })
      })

      it('closes the mobile drawer when a project of its "All at once" sections is opened, not when a node is folded', () => {
        const component = makeComponent({ ns: NS_ID })
        component['mobileDrawerOpen'].set(true)

        component['onMobileSectionAction']({
          kind: 'project',
          namespaceId: NS_ID,
          action: { kind: 'toggle', projectId: P_ID },
        })
        expect(component['mobileDrawerOpen']()).toBe(true)

        component['onMobileSectionAction']({
          kind: 'project',
          namespaceId: NS_ID,
          action: { kind: 'open-project', projectId: P_ID },
        })

        expect(component['mobileDrawerOpen']()).toBe(false)
        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: P_ID },
        })
      })

      it('opens the settings page of the project from its menu', () => {
        const component = makeComponent({ ns: NS_ID, project: P_ID })

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'settings' })

        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/projects', P_ID])
      })

      it('asks the project page to open Members or Files, and goes to the project page, from the menu of a project', () => {
        const component = makeComponent({ ns: NS_ID })
        const request = TestBed.inject(ProjectPanelRequestService)

        for (const key of ['members', 'files'] as const) {
          component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key })

          expect(request.pending()).toEqual({ projectId: P_ID, panel: key })
          expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
            queryParams: { ns: NS_ID, project: P_ID },
          })
        }
      })

      it('stars a project that is not, and unstars one that is, from its menu', () => {
        const component = makeComponent({ ns: NS_ID }, [], {
          beforeInit: () =>
            projectStateMock.projects.set([
              { id: P_ID, namespaceId: NS_ID, name: 'a', accessible: true },
              { id: 'p-2', namespaceId: NS_ID, name: 'b', accessible: true, favorite: true },
            ]),
        })

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'favorite' })
        component['onProjectAction']({ kind: 'project-menu', projectId: 'p-2', key: 'favorite' })

        expect(projectStateMock.setFavorite).toHaveBeenCalledWith(P_ID, true)
        expect(projectStateMock.setFavorite).toHaveBeenCalledWith('p-2', false)
      })

      it('archives and unarchives a project from its menu, then reloads the lists', () => {
        const component = makeComponent({ ns: NS_ID })

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'archive' })
        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'unarchive' })

        expect(projectStateMock.setArchived).toHaveBeenCalledWith(P_ID, true)
        expect(projectStateMock.setArchived).toHaveBeenCalledWith(P_ID, false)
        expect(projectStateMock.refresh).toHaveBeenCalledTimes(2)
      })

      it('alerts the user when the archive request is refused', () => {
        const alertSpy = jest.spyOn(window, 'alert').mockImplementation(() => undefined)
        const component = makeComponent({ ns: NS_ID })
        projectStateMock.setArchived.mockReturnValue(throwError(() => ({ status: 403 })))

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'archive' })

        expect(alertSpy).toHaveBeenCalled()
      })

      it('alerts the user when the star request is refused', () => {
        const alertSpy = jest.spyOn(window, 'alert').mockImplementation(() => undefined)
        const component = makeComponent({ ns: NS_ID })
        projectStateMock.setFavorite.mockReturnValue(throwError(() => ({ status: 404 })))

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'favorite' })

        expect(alertSpy).toHaveBeenCalled()
      })

      it('opens the delete confirmation for the project, and navigates nowhere', () => {
        const component = makeComponent({ ns: NS_ID })
        routerMock.navigate.mockClear()

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'delete' })

        expect(component['deleteProjectId']()).toBe(P_ID)
        expect(routerMock.navigate).not.toHaveBeenCalled()
      })

      it('names the project the delete dialog is open for, from the list, whichever list holds it', () => {
        const component = makeComponent({ ns: NS_ID }, [], {
          beforeInit: () =>
            projectStateMock.projects.set([{ id: P_ID, namespaceId: NS_ID, name: 'Alpha', accessible: true }]),
        })
        expect(component['deleteProjectName']()).toBe('')

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'delete' })

        expect(component['deleteProjectName']()).toBe('Alpha')
      })

      it('leaves the project page when the project in view was deleted, and stops holding its cases', () => {
        const component = makeComponent({ ns: NS_ID, project: P_ID })
        component['deleteProjectId'].set(P_ID)
        routerMock.navigate.mockClear()

        component['onProjectDeleted'](P_ID)

        expect(component['deleteProjectId']()).toBeNull()
        expect(projectCasesMock.release).toHaveBeenCalledWith(`project:${P_ID}`)
        expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID },
          replaceUrl: true,
        })
      })

      it('stays where it is when another project than the one in view was deleted', () => {
        const component = makeComponent({ ns: NS_ID, project: P_ID })
        component['deleteProjectId'].set('p-2')
        routerMock.navigate.mockClear()

        component['onProjectDeleted']('p-2')

        expect(component['deleteProjectId']()).toBeNull()
        expect(projectCasesMock.release).toHaveBeenCalledWith('project:p-2')
        expect(routerMock.navigate).not.toHaveBeenCalled()
      })

      it('copies the link of the project', async () => {
        const writeText = jest.fn().mockResolvedValue(undefined)
        Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
        const component = makeComponent({ ns: NS_ID })

        component['onProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'copyLink' })
        await Promise.resolve()

        expect(writeText).toHaveBeenCalledWith(expect.stringContaining(`/agentos/home?ns=${NS_ID}&project=${P_ID}`))
      })

      it('keeps the mobile drawer open for the entries that change a project in place, and closes it for the others', () => {
        const component = makeComponent({ ns: NS_ID })

        for (const key of ['favorite', 'archive', 'unarchive', 'copyLink'] as const) {
          component['mobileDrawerOpen'].set(true)
          component['onMobileProjectAction']({ kind: 'project-menu', projectId: P_ID, key })
          expect(component['mobileDrawerOpen']()).toBe(true)
        }
        component['onMobileProjectAction']({ kind: 'project-menu', projectId: P_ID, key: 'settings' })
        expect(component['mobileDrawerOpen']()).toBe(false)
      })

      it('opens a case of a project node in its project, whatever place is in view', () => {
        const component = makeComponent({ ns: NS_ID })

        component['onProjectAction']({ kind: 'select-case', projectId: P_ID, caseId: 'c-9' })

        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: P_ID, case: 'c-9' },
        })
      })

      describe('New case (#2158)', () => {
        it('keeps the project in view when the caller may contribute to it', () => {
          const component = makeComponent({ ns: NS_ID, project: P_ID })
          projectStateMock.selectedProject.set({ id: P_ID, canContribute: true })
          projectStateMock.canContribute.set(true)

          component['onCreateRequested']()

          expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
            queryParams: { ns: NS_ID, project: P_ID },
          })
        })

        it('drops the project in view when the caller cannot contribute to it (a guest of the project)', () => {
          const component = makeComponent({ ns: NS_ID, project: P_ID })
          projectStateMock.selectedProject.set({ id: P_ID, canContribute: false })
          projectStateMock.canContribute.set(false)

          component['onCreateRequested']()

          expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], { queryParams: { ns: NS_ID } })
        })

        it('keeps the project while its rights are not loaded yet', () => {
          const component = makeComponent({ ns: NS_ID, project: P_ID })
          projectStateMock.selectedProject.set(null)

          component['onCreateRequested']()

          expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
            queryParams: { ns: NS_ID, project: P_ID },
          })
        })

        it('preselects no project at namespace level', () => {
          const component = makeComponent({ ns: NS_ID })

          component['onCreateRequested']()

          expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], { queryParams: { ns: NS_ID } })
        })

        it('is not offered, and navigates nowhere, in project-only mode (a guest without the namespace)', () => {
          const guestNs = 'ns-guest'
          const component = makeComponent({ ns: guestNs, project: P_ID }, [], {
            namespaces: [{ id: NS_ID, name: 'Mine', role: NamespaceListItemRoleEnum.MEMBER }],
            beforeInit: () =>
              projectStateMock.myProjects.set([
                { id: P_ID, namespaceId: guestNs, namespaceName: 'Acme', name: 'Roadmap', role: 'MEMBER', guest: true },
              ]),
          })
          TestBed.flushEffects()
          routerMock.navigate.mockClear()

          expect(component['projectOnly']()).toBe(true)
          expect(component['canCreateCase']()).toBe(false)
          component['onCreateRequested']()

          expect(routerMock.navigate).not.toHaveBeenCalled()
        })

        it('is offered when the caller reads the namespace', () => {
          const component = makeComponent({ ns: NS_ID })

          expect(component['canCreateCase']()).toBe(true)
        })
      })
    })

    describe('the places the sidebar lists (#2121)', () => {
      const projectItem = (id: string, accessible = true) => ({ id, namespaceId: NS_ID, name: id, accessible })

      it('holds no list for a folded project, and the namespace level while a project is in view', () => {
        makeComponent({ ns: NS_ID, project: P_ID }, [], {
          beforeInit: () => projectStateMock.projects.set([projectItem(P_ID), projectItem('p-2')]),
        })

        expect(projectCasesMock.hold).toHaveBeenCalledTimes(1)
        expect(projectCasesMock.hold).toHaveBeenCalledWith(
          expect.objectContaining({ namespaceId: NS_ID, projectId: null })
        )
      })

      it('holds an unfolded project that is not the one in view', () => {
        localStorage.setItem('agentos.sidebar.projectNodes', JSON.stringify({ 'p-2': true }))
        makeComponent({ ns: NS_ID, project: P_ID }, [], {
          beforeInit: () => projectStateMock.projects.set([projectItem(P_ID), projectItem('p-2')]),
        })

        expect(projectCasesMock.hold).toHaveBeenCalledWith({ namespaceId: NS_ID, projectId: 'p-2' })
        localStorage.removeItem('agentos.sidebar.projectNodes')
      })

      it('never holds a locked project', () => {
        localStorage.setItem('agentos.sidebar.projectNodes', JSON.stringify({ 'p-2': true }))
        makeComponent({ ns: NS_ID }, [], {
          beforeInit: () => projectStateMock.projects.set([projectItem('p-2', false)]),
        })

        expect(projectCasesMock.hold).not.toHaveBeenCalled()
        localStorage.removeItem('agentos.sidebar.projectNodes')
      })

      it('holds nothing at namespace level when no project is unfolded: the place in view is the live one', () => {
        makeComponent({ ns: NS_ID }, [], { beforeInit: () => projectStateMock.projects.set([projectItem('p-2')]) })

        expect(projectCasesMock.hold).not.toHaveBeenCalled()
      })

      it('lists the live cases as Recent when no project is in view', () => {
        const component = makeComponent({ ns: NS_ID }, [caseWith('c-1')])

        expect(component['recentCases']()?.map((item) => item.id)).toEqual(['c-1'])
      })

      it('lists the held namespace-level cases as Recent while a project is in view', () => {
        const component = makeComponent({ ns: NS_ID, project: P_ID }, [caseWith('in-project')])
        projectCasesMock.casesOf.mockImplementation((key: string) =>
          key === `namespace:${NS_ID}` ? [caseWith('held')] : null
        )

        expect(component['recentCases']()?.map((item) => item.id)).toEqual(['held'])
      })

      it('hands the list of the place just left over to the service, so its node does not blank', () => {
        const component = makeComponent({ ns: NS_ID }, [caseWith('c-1')], {
          beforeInit: () => projectStateMock.projects.set([projectItem(P_ID)]),
        })
        projectCasesMock.seed.mockClear()

        queryParams$.next({ ns: NS_ID, project: P_ID })
        TestBed.flushEffects()

        expect(projectCasesMock.seed).toHaveBeenCalledWith(`namespace:${NS_ID}`, [
          expect.objectContaining({ id: 'c-1' }),
        ])
        expect(component['projectId']()).toBe(P_ID)
      })

      it('routes a row action on a case of a held list through the service that owns it', () => {
        const component = makeComponent({ ns: NS_ID }, [caseWith('mine')])
        projectCasesMock.locate.mockReturnValue({ key: `project:p-2`, case: caseWith('held') })

        component['onProjectAction']({ kind: 'star-case', projectId: 'p-2', caseId: 'held', starred: true })
        component['onProjectAction']({ kind: 'rename-case', projectId: 'p-2', caseId: 'held', title: 'new' })
        component['onProjectAction']({ kind: 'kill-case', projectId: 'p-2', caseId: 'held' })
        component['onProjectAction']({ kind: 'delete-case', projectId: 'p-2', caseId: 'held' })

        expect(projectCasesMock.setStarred).toHaveBeenCalledWith('project:p-2', 'held', true)
        expect(projectCasesMock.rename).toHaveBeenCalledWith('project:p-2', 'held', 'new')
        expect(projectCasesMock.kill).toHaveBeenCalledWith('project:p-2', 'held')
        expect(projectCasesMock.delete).toHaveBeenCalledWith('project:p-2', 'held')
        expect(caseStateMock.setStarred).not.toHaveBeenCalled()
        expect(caseStateMock.renameCase).not.toHaveBeenCalled()
        expect(caseStateMock.deleteCase).not.toHaveBeenCalled()
      })

      it('routes a row action on a case of the place in view through CaseStateService', () => {
        const component = makeComponent({ ns: NS_ID }, [caseWith('mine')])

        component['onProjectAction']({ kind: 'star-case', projectId: null, caseId: 'mine', starred: true })

        expect(caseStateMock.setStarred).toHaveBeenCalledWith('mine', true)
        expect(projectCasesMock.setStarred).not.toHaveBeenCalled()
      })

      it('opens a case in its own project: the one of its list, not the one in view', () => {
        const component = makeComponent({ ns: NS_ID, project: P_ID })
        projectCasesMock.locate.mockReturnValue({
          key: 'project:p-2',
          case: { ...caseWith('held'), projectId: 'p-2' } as never,
        })

        component['onCaseSelected']('held')

        expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
          queryParams: { ns: NS_ID, project: 'p-2', case: 'held' },
        })
      })
    })

    it('selects the project files of the drawer with the project in view, and drops them without it', () => {
      makeComponent({ ns: NS_ID, project: P_ID })
      expect(exchangeStateMock.selectProject).toHaveBeenLastCalledWith(P_ID)

      TestBed.resetTestingModule()
      makeComponent({ ns: NS_ID })
      expect(exchangeStateMock.selectProject).toHaveBeenLastCalledWith(null)
    })

    it('lists the projects of the namespace, and the own projects of the caller', () => {
      makeComponent({ ns: NS_ID })

      expect(projectStateMock.loadProjects).toHaveBeenCalledWith(NS_ID)
      expect(projectStateMock.loadMine).toHaveBeenCalled()
    })

    it('keeps the project in every navigation that stays in it', () => {
      const component = makeComponent({ ns: NS_ID, project: P_ID })

      component['onCaseSelected']('c-1')
      expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: P_ID, case: 'c-1' },
      })

      component['onCreateRequested']()
      expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: P_ID },
      })

      component['onSubCaseCreateRequested']('c-1')
      expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: P_ID, parentCase: 'c-1' },
      })

      component['navigateHome']()
      expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: P_ID },
      })
    })

    it('adds no project to a namespace-level navigation', () => {
      const component = makeComponent({ ns: NS_ID })

      component['onCaseSelected']('c-1')

      expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, case: 'c-1' },
      })
    })

    it('drops the project when another namespace is picked', () => {
      const component = makeComponent({ ns: NS_ID, project: P_ID })

      component['onNamespaceSelected']({ id: 'ns-2', name: 'Other' } as never)

      expect(routerMock.navigate).toHaveBeenLastCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-2' } })
    })

    it('adopts the project of the open case when the URL names another one', () => {
      makeComponent({ ns: NS_ID, case: 'c-1' }, [projectCase('c-1', P_ID)])

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: P_ID, case: 'c-1' },
        replaceUrl: true,
      })
    })

    it('drops the project of the URL when the open case is at namespace level', () => {
      makeComponent({ ns: NS_ID, project: P_ID, case: 'c-1' }, [projectCase('c-1', null)])

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, case: 'c-1' },
        replaceUrl: true,
      })
    })

    it('does not rewrite the URL when the open case is already in the project in view', () => {
      makeComponent({ ns: NS_ID, project: P_ID, case: 'c-1' }, [projectCase('c-1', P_ID)])

      expect(routerMock.navigate).not.toHaveBeenCalled()
      expect(caseStateMock.resolveCaseProject).not.toHaveBeenCalled()
    })

    it('asks the server for the project of a case the list does not hold, once', () => {
      makeComponent({ ns: NS_ID, case: 'c-9' }, [], { caseProject: { projectId: P_ID } })
      TestBed.flushEffects()

      expect(caseStateMock.resolveCaseProject).toHaveBeenCalledTimes(1)
      expect(caseStateMock.resolveCaseProject).toHaveBeenCalledWith('c-9')
      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: NS_ID, project: P_ID, case: 'c-9' },
        replaceUrl: true,
      })
    })

    it('leaves the URL alone when the project of the case cannot be resolved', () => {
      makeComponent({ ns: NS_ID, project: P_ID, case: 'c-9' }, [], { caseProject: null })
      TestBed.flushEffects()

      expect(routerMock.navigate).not.toHaveBeenCalled()
    })
  })

  describe('user menu at the top right', () => {
    const R = NamespaceListItemRoleEnum
    const two = [
      { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
      { id: 'ns-b', name: 'Bravo', role: R.MEMBER },
    ]

    it('is the shell\'s own in "All at once", and only there', () => {
      expect(makeComponent({ ns: 'ns-a' }, [], { namespaces: two, allNamespaces: true })['allNamespacesMode']()).toBe(
        true
      )
      TestBed.resetTestingModule()
      expect(makeComponent({ ns: 'ns-a' }, [], { namespaces: two })['allNamespacesMode']()).toBe(false)
    })

    it('opens and closes through the same handlers as the sidebar one', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: two, allNamespaces: true })

      component['toggleMenu']()
      expect(component['menuOpen']()).toBe(true)

      component['closeMenu'](new Event('click'))
      expect(component['menuOpen']()).toBe(false)
    })
  })

  describe('new case button state', () => {
    it('is on the new case composer on the home of a namespace (no case, no parent case)', () => {
      const component = makeComponent({ ns: NS_ID })

      expect(component['isOnNewCaseComposer']()).toBe(true)
    })

    it('is not on the new case composer when a case is open', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' })

      expect(component['isOnNewCaseComposer']()).toBe(false)
    })

    it('is not on the new case composer in the sub-case composer', () => {
      const component = makeComponent({ ns: NS_ID, parentCase: 'root' })

      expect(component['isOnNewCaseComposer']()).toBe(false)
    })

    it('follows the navigation between home, a case and a sub-case composer', () => {
      const component = makeComponent({ ns: NS_ID })
      expect(component['isOnNewCaseComposer']()).toBe(true)

      queryParams$.next({ ns: NS_ID, case: 'c-1' })
      TestBed.flushEffects()
      expect(component['isOnNewCaseComposer']()).toBe(false)

      queryParams$.next({ ns: NS_ID })
      TestBed.flushEffects()
      expect(component['isOnNewCaseComposer']()).toBe(true)

      queryParams$.next({ ns: NS_ID, parentCase: 'root' })
      TestBed.flushEffects()
      expect(component['isOnNewCaseComposer']()).toBe(false)
    })
  })

  describe('theme', () => {
    // The mocked port is not a signal: the computed values below are read once, after the mock is set.
    it('is dark for a dark industry theme', () => {
      const component = makeComponent({ ns: NS_ID })
      themeMock.theme.mockReturnValue({ variant: 'industry', mode: 'dark' })

      expect(component['isDark']()).toBe(true)
      expect(component['canToggleMode']()).toBe(true)
    })

    it('is dark for a dark whoz-oss theme and offers the light/dark switch', () => {
      const component = makeComponent({ ns: NS_ID })
      themeMock.theme.mockReturnValue({ variant: 'whoz-oss', mode: 'dark' })

      expect(component['isDark']()).toBe(true)
      expect(component['canToggleMode']()).toBe(true)
    })

    it('switches the mode from the menu under a variant that supports both', () => {
      const component = makeComponent({ ns: NS_ID })
      themeMock.theme.mockReturnValue({ variant: 'industry', mode: 'light' })

      component['onMenuToggleTheme']()

      expect(themeMock.setTheme).toHaveBeenCalledWith({ variant: 'industry', mode: 'dark' })
    })

    it('switches the mode from the menu under whoz-oss, which now has both', () => {
      const component = makeComponent({ ns: NS_ID })
      themeMock.theme.mockReturnValue({ variant: 'whoz-oss', mode: 'light' })

      component['onMenuToggleTheme']()

      expect(themeMock.setTheme).toHaveBeenCalledWith({ variant: 'whoz-oss', mode: 'dark' })
    })

    it('keeps the stored mode when changing variant, and ignores an unknown variant id', () => {
      const component = makeComponent({ ns: NS_ID })
      themeMock.theme.mockReturnValue({ variant: 'industry', mode: 'dark' })

      component['onMenuThemeVariantChanged']('whoz-oss')
      expect(themeMock.setTheme).toHaveBeenCalledWith({ variant: 'whoz-oss', mode: 'dark' })

      themeMock.setTheme.mockClear()
      component['onMenuThemeVariantChanged']('rainbow')
      expect(themeMock.setTheme).not.toHaveBeenCalled()
    })
  })

  describe('soft-delete', () => {
    it('calls deleteCase on the state service', () => {
      const component = makeComponent({ ns: NS_ID })

      component['onDeleteRequested']('case-1')

      expect(caseStateMock.deleteCase).toHaveBeenCalledWith('case-1')
    })

    it('navigates away when the deleted case is the active one', () => {
      const component = makeComponent({ ns: NS_ID, case: 'active-1' })

      component['onDeleteRequested']('active-1')

      expect(routerMock.navigate).toHaveBeenCalled()
    })

    it('navigates away when the active case is a descendant of the deleted case', () => {
      const parent = caseWith('parent')
      const child = { ...caseWith('child'), parentCaseId: 'parent' } as Case
      const grandchild = { ...caseWith('grandchild'), parentCaseId: 'child' } as Case
      const component = makeComponent({ ns: NS_ID, case: 'grandchild' }, [parent, child, grandchild])

      component['onDeleteRequested']('parent')

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: NS_ID } })
    })

    it('does not navigate when the active case is the parent of the deleted sub-case', () => {
      const parent = caseWith('parent')
      const child = { ...caseWith('child'), parentCaseId: 'parent' } as Case
      const component = makeComponent({ ns: NS_ID, case: 'parent' }, [parent, child])

      component['onDeleteRequested']('child')

      expect(routerMock.navigate).not.toHaveBeenCalled()
    })

    it('does not navigate when the active case is a sibling of the deleted sub-case', () => {
      const parent = caseWith('parent')
      const child = { ...caseWith('child'), parentCaseId: 'parent' } as Case
      const sibling = { ...caseWith('sibling'), parentCaseId: 'parent' } as Case
      const component = makeComponent({ ns: NS_ID, case: 'sibling' }, [parent, child, sibling])

      component['onDeleteRequested']('child')

      expect(routerMock.navigate).not.toHaveBeenCalled()
    })

    it('does not navigate when the deleted case is not the active one', () => {
      const component = makeComponent({ ns: NS_ID, case: 'active-1' })

      component['onDeleteRequested']('other-2')

      expect(routerMock.navigate).not.toHaveBeenCalled()
    })

    it('logs an error when the delete request fails', () => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const component = makeComponent({ ns: NS_ID, case: 'active-1' })
      caseStateMock.deleteCase.mockReturnValue(throwError(() => new Error('boom')))

      component['onDeleteRequested']('active-1')

      expect(routerMock.navigate).not.toHaveBeenCalled()
      expect(errorSpy).toHaveBeenCalled()
    })
  })

  describe('star', () => {
    it('calls setStarred(id, true) when starring a case', () => {
      const component = makeComponent({ ns: NS_ID })

      component['onStarToggled']({ id: 'case-1', starred: true })

      expect(caseStateMock.setStarred).toHaveBeenCalledWith('case-1', true)
    })

    it('calls setStarred(id, false) when unstarring a case', () => {
      const component = makeComponent({ ns: NS_ID })

      component['onStarToggled']({ id: 'case-1', starred: false })

      expect(caseStateMock.setStarred).toHaveBeenCalledWith('case-1', false)
    })

    it('alerts the user when the star request fails', () => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const alertSpy = jest.spyOn(window, 'alert').mockImplementation(() => undefined)
      const component = makeComponent({ ns: NS_ID })
      caseStateMock.setStarred.mockReturnValue(throwError(() => new Error('boom')))

      component['onStarToggled']({ id: 'case-1', starred: true })

      expect(errorSpy).toHaveBeenCalled()
      expect(alertSpy).toHaveBeenCalled()
    })
  })

  describe('namespace star', () => {
    const R = NamespaceListItemRoleEnum
    const twoNamespaces = [
      { id: 'ns-a', name: 'Alpha', role: R.MEMBER, favorite: false },
      { id: 'ns-b', name: 'Bravo', role: R.MEMBER, favorite: true },
    ]
    const favoriteOf = (component: CaseShellComponent, id: string): boolean | undefined =>
      component['namespaces']().find((item) => item.id === id)?.favorite

    it('stars at once and calls starNamespace', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: twoNamespaces })

      component['onNamespaceStarToggled']({ id: 'ns-a', starred: true })

      expect(namespaceControllerMock.starNamespace).toHaveBeenCalledWith('ns-a')
      expect(namespaceControllerMock.unstarNamespace).not.toHaveBeenCalled()
      expect(favoriteOf(component, 'ns-a')).toBe(true)
      expect(favoriteOf(component, 'ns-b')).toBe(true)
    })

    it('unstars and calls unstarNamespace', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: twoNamespaces })

      component['onNamespaceStarToggled']({ id: 'ns-b', starred: false })

      expect(namespaceControllerMock.unstarNamespace).toHaveBeenCalledWith('ns-b')
      expect(namespaceControllerMock.starNamespace).not.toHaveBeenCalled()
      expect(favoriteOf(component, 'ns-b')).toBe(false)
    })

    it('applies the star before the server answers', () => {
      const answer$ = new Subject<void>()
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: twoNamespaces })
      namespaceControllerMock.starNamespace.mockReturnValue(answer$)

      component['onNamespaceStarToggled']({ id: 'ns-a', starred: true })

      expect(favoriteOf(component, 'ns-a')).toBe(true)
      answer$.complete()
      expect(favoriteOf(component, 'ns-a')).toBe(true)
    })

    it.each([
      { starred: true, id: 'ns-a', before: false },
      { starred: false, id: 'ns-b', before: true },
    ])('reverts and alerts when the server refuses (starred=$starred)', ({ starred, id, before }) => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const alertSpy = jest.spyOn(window, 'alert').mockImplementation(() => undefined)
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: twoNamespaces })
      const failing = throwError(() => new Error('boom'))
      namespaceControllerMock.starNamespace.mockReturnValue(failing)
      namespaceControllerMock.unstarNamespace.mockReturnValue(failing)

      component['onNamespaceStarToggled']({ id, starred })

      expect(favoriteOf(component, id)).toBe(before)
      expect(errorSpy).toHaveBeenCalled()
      expect(alertSpy).toHaveBeenCalled()
    })

    it('keeps the selected namespace object when a star patches the list', () => {
      const component = makeComponent({ ns: 'ns-a' }, [], { namespaces: twoNamespaces })
      const before = component['selectedNamespace']()

      component['onNamespaceStarToggled']({ id: 'ns-a', starred: true })
      TestBed.flushEffects()

      expect(component['selectedNamespace']()).toBe(before)
    })
  })

  describe('namespace opened when the URL has none', () => {
    const R = NamespaceListItemRoleEnum
    const list = [
      { id: 'ns-z', name: 'Zulu', role: R.MEMBER },
      { id: 'ns-me', name: 'Me', role: R.ADMIN, personal: true },
      { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
    ]

    it('opens the personal namespace when there is one', () => {
      makeComponent({}, [], { namespaces: list })

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: 'ns-me' },
        replaceUrl: true,
      })
    })

    it('opens the first namespace by name, not the first the server sent, when there is no personal one', () => {
      makeComponent({}, [], { namespaces: list.filter((item) => !item.personal) })

      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: 'ns-a' },
        replaceUrl: true,
      })
    })

    it('falls back to the same default when the ns of the URL is unknown', () => {
      const component = makeComponent({ ns: 'ns-gone' }, [], { namespaces: list })

      expect(component['selectedNamespace']()?.id).toBe('ns-me')
    })

    it('keeps the namespace of the URL when it exists', () => {
      const component = makeComponent({ ns: 'ns-z' }, [], { namespaces: list })

      expect(component['selectedNamespace']()?.id).toBe('ns-z')
      expect(routerMock.navigate).not.toHaveBeenCalled()
    })
  })

  describe('a case opened without its namespace (a case reference: /home?case=<id>)', () => {
    const R = NamespaceListItemRoleEnum
    const list = [
      { id: 'ns-z', name: 'Zulu', role: R.MEMBER },
      { id: 'ns-me', name: 'Me', role: R.ADMIN, personal: true },
    ]

    it('is opened in the namespace of the case, the URL being rewritten with it', () => {
      makeComponent({ case: 'c-1' }, [], { namespaces: list, caseNamespace: 'ns-z' })

      expect(caseStateMock.resolveCaseNamespace).toHaveBeenCalledWith('c-1')
      expect(routerMock.navigate).toHaveBeenCalledWith(['/home'], {
        queryParams: { ns: 'ns-z', case: 'c-1' },
        replaceUrl: true,
      })
      // Never through the legacy `/agentos` shim: its redirect would drop replaceUrl and leave a Back trap.
      expect(routerMock.navigate).not.toHaveBeenCalledWith(['/agentos/home'], expect.anything())
    })

    it('is opened in the default namespace, the case being kept, when the case cannot be read', () => {
      makeComponent({ case: 'c-1' }, [], { namespaces: list, caseNamespace: null })

      expect(routerMock.navigate).toHaveBeenCalledWith(['/home'], {
        queryParams: { ns: 'ns-me', case: 'c-1' },
        replaceUrl: true,
      })
      expect(routerMock.navigate).not.toHaveBeenCalledWith(['/agentos/home'], expect.anything())
    })

    it('asks once for a case, however often the namespaces or the route change', () => {
      makeComponent({ case: 'c-1' }, [], { namespaces: list, caseNamespace: 'ns-z' })

      queryParams$.next({ case: 'c-1' })
      TestBed.flushEffects()
      queryParams$.next({ case: 'c-1' })
      TestBed.flushEffects()

      expect(caseStateMock.resolveCaseNamespace).toHaveBeenCalledTimes(1)
    })

    it('does not look anything up when the namespace is given: the behaviour is unchanged', () => {
      makeComponent({ ns: 'ns-z', case: 'c-1' }, [], { namespaces: list })

      expect(caseStateMock.resolveCaseNamespace).not.toHaveBeenCalled()
      expect(routerMock.navigate).not.toHaveBeenCalled()
    })

    it('keeps the plain redirection to the default namespace when neither the namespace nor the case is given', () => {
      makeComponent({}, [], { namespaces: list })

      expect(caseStateMock.resolveCaseNamespace).not.toHaveBeenCalled()
      expect(routerMock.navigate).toHaveBeenCalledWith(['/agentos/home'], {
        queryParams: { ns: 'ns-me' },
        replaceUrl: true,
      })
    })

    it('does not loop: once the URL carries the namespace, nothing more is navigated', () => {
      makeComponent({ case: 'c-1' }, [], { namespaces: list, caseNamespace: 'ns-z' })
      routerMock.navigate.mockClear()

      queryParams$.next({ ns: 'ns-z', case: 'c-1' })
      TestBed.flushEffects()

      expect(routerMock.navigate).not.toHaveBeenCalled()
      expect(caseStateMock.resolveCaseNamespace).toHaveBeenCalledTimes(1)
    })

    it('looks up the next case again when another case is opened without a namespace', () => {
      makeComponent({ case: 'c-1' }, [], { namespaces: list, caseNamespace: 'ns-z' })

      queryParams$.next({ case: 'c-2' })
      TestBed.flushEffects()

      expect(caseStateMock.resolveCaseNamespace).toHaveBeenLastCalledWith('c-2')
      expect(caseStateMock.resolveCaseNamespace).toHaveBeenCalledTimes(2)
    })
  })

  describe('rename', () => {
    it('delegates the rename to the state service', () => {
      const confirmSpy = jest.spyOn(window, 'confirm')
      const component = makeComponent({ ns: NS_ID })

      component['onRenameRequested']({ id: 'case-1', title: 'New name' })

      expect(caseStateMock.renameCase).toHaveBeenCalledWith('case-1', 'New name')
      // The drawer already validated the title, so nothing is confirmed here.
      expect(confirmSpy).not.toHaveBeenCalled()
    })

    it('stays on the active case', () => {
      const component = makeComponent({ ns: NS_ID, case: 'case-1' })

      component['onRenameRequested']({ id: 'case-1', title: 'New name' })

      expect(routerMock.navigate).not.toHaveBeenCalled()
    })

    it('alerts the user when the rename request fails', () => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const alertSpy = jest.spyOn(window, 'alert').mockImplementation(() => undefined)
      const component = makeComponent({ ns: NS_ID })
      caseStateMock.renameCase.mockReturnValue(throwError(() => new Error('boom')))

      component['onRenameRequested']({ id: 'case-1', title: 'New name' })

      expect(errorSpy).toHaveBeenCalled()
      expect(alertSpy).toHaveBeenCalled()
    })
  })
})
