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
    loadCases: jest.Mock
    refreshCases: jest.Mock
    deleteCase: jest.Mock
    setStarred: jest.Mock
    renameCase: jest.Mock
    listMode: ReturnType<typeof signal<'mine' | 'all'>>
    setListMode: jest.Mock
  }
  let userStateMock: { currentUser: jest.Mock; loadMe: jest.Mock }
  let namespaceControllerMock: { listAllNamespace: jest.Mock; starNamespace: jest.Mock; unstarNamespace: jest.Mock }
  let caseListUpdates$: Subject<string>
  let connected$: Subject<void>
  let globalStreamMock: { caseListInvalidations$: Subject<string>; connected$: Subject<void> }
  let themeMock: { theme: jest.Mock; setTheme: jest.Mock }
  /** The unread count of the notification bell, which the shell reads for the dot of the case bar. */
  let unreadCount: ReturnType<typeof signal<number>>

  function makeComponent(
    queryParams: Record<string, string> = {},
    cases: Case[] = [],
    access: {
      isAdmin?: boolean
      namespaceRole?: NamespaceListItemRoleEnum
      namespacesError?: boolean
      adminCaseListingEffective?: AdminCaseListing
      listMode?: 'mine' | 'all'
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
      loadCases: jest.fn(),
      refreshCases: jest.fn(),
      deleteCase: jest.fn().mockReturnValue(of(undefined)),
      setStarred: jest.fn().mockReturnValue(of(undefined)),
      renameCase: jest.fn().mockReturnValue(of(undefined)),
      listMode: signal<'mine' | 'all'>(access.listMode ?? 'mine'),
      setListMode: jest.fn(),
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
        { provide: ElementRef, useValue: { nativeElement: document.createElement('div') } },
      ],
    })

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

  describe('Continue in…', () => {
    const R = NamespaceListItemRoleEnum
    const two = [
      { id: NS_ID, name: 'Source', role: R.ADMIN },
      { id: 'ns-me', name: 'Me', role: R.ADMIN, personal: true },
    ]
    const adminOfCase = [{ ...caseWith('c-1'), role: CaseRoleEnum.ADMIN } as Case]

    it('is offered to who can write the case when another namespace exists, with the personal one first', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, {
        namespaces: [
          ...two,
          { id: 'ns-z', name: 'Zulu', role: R.MEMBER },
          { id: 'ns-a', name: 'Alpha', role: R.MEMBER },
        ],
      })

      expect(component['canContinueActiveCase']()).toBe(true)
      expect(component['continueTargets']().map((target) => target.id)).toEqual(['ns-me', 'ns-a', 'ns-z'])
    })

    it('is not offered when the case cannot be written', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, [{ ...caseWith('c-1'), role: CaseRoleEnum.MEMBER }], {
        namespaces: [
          { id: NS_ID, name: 'Source', role: R.MEMBER },
          { id: 'ns-me', name: 'Me', role: R.MEMBER, personal: true },
        ],
      })

      expect(component['canWriteActiveCase']()).toBe(false)
      expect(component['canContinueActiveCase']()).toBe(false)
    })

    it('is not offered when the namespace of the case is the only one', () => {
      const component = makeComponent({ ns: NS_ID, case: 'c-1' }, adminOfCase, {
        namespaces: [{ id: NS_ID, name: 'Source', role: R.ADMIN }],
      })

      expect(component['canWriteActiveCase']()).toBe(true)
      expect(component['continueTargets']()).toEqual([])
      expect(component['canContinueActiveCase']()).toBe(false)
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

    function render(): {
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
              loadCases: jest.fn(),
              refreshCases: jest.fn(),
              listMode: signal<'mine' | 'all'>('mine'),
              setListMode: jest.fn(),
            },
          },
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
        ],
      })
      // Every other child of the shell is out of the picture: only the chat is counted.
      TestBed.overrideComponent(CaseShellComponent, {
        set: { imports: [StubCaseChatComponent], schemas: [NO_ERRORS_SCHEMA] },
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
