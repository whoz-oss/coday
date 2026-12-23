import { TestBed } from '@angular/core/testing'
import { signal } from '@angular/core'
import { By } from '@angular/platform-browser'
import { AutocompleteInputComponent, AutocompleteItem, ConfirmDialogComponent } from '@whoz-oss/design-system'
import {
  AgentConfig,
  CaseMembershipControllerService,
  MemberItem,
  MemberItemRoleEnum,
  NamespaceMembershipControllerService,
  User,
  UserControllerService,
} from '@whoz-oss/agentos-api-client'
import { firstValueFrom, of, Subject, throwError } from 'rxjs'
import { AgentStateService } from '../../services/agent-state.service'
import { CaseAgentRoomStateService } from '../../services/case-agent-room-state.service'
import { UserStateService } from '../../services/user-state.service'
import { CaseMembersComponent } from './case-members.component'

describe('CaseMembersComponent', () => {
  const CASE_ID = 'case-1'
  const NS_ID = 'ns-1'

  const caseMembers: MemberItem[] = [
    { id: 'me', externalId: 'me', email: 'me@example.com', role: MemberItemRoleEnum.ADMIN, guest: false },
  ]
  const namespaceMembers: MemberItem[] = [
    { id: 'me', externalId: 'me', email: 'me@example.com', role: MemberItemRoleEnum.ADMIN, guest: false },
    {
      id: 'ns-colleague',
      externalId: 'colleague',
      email: 'colleague@example.com',
      role: MemberItemRoleEnum.MEMBER,
      guest: false,
    },
  ]

  let caseMembership: {
    getMembersCaseMembership: jest.Mock
    updateMembersCaseMembership: jest.Mock
    inviteGuestCaseMembership: jest.Mock
    searchGuestCandidatesCaseMembership: jest.Mock
  }
  let namespaceMembership: { getMembersNamespaceMembership: jest.Mock }
  let userController: { listAllUser: jest.Mock }
  let agentRoom: { listAgents: jest.Mock; updateAgents: jest.Mock }
  let agentState: { listEffective: jest.Mock }

  /** The agents of the namespace the user may invite, as the effective search would list them. */
  const effectiveAgents: AgentConfig[] = [
    { name: 'Architect', description: 'Reviews the design', modelName: 'm' },
    { name: 'QA-Architect', description: 'Looks for test gaps', modelName: 'm' },
    { name: 'Writer', modelName: 'm' },
  ]

  /** The real CaseMemberStateService runs on top of mocked API services, so the spec sees which endpoints are hit. */
  function render(isAdmin: boolean) {
    TestBed.configureTestingModule({
      imports: [CaseMembersComponent],
      providers: [
        { provide: CaseMembershipControllerService, useValue: caseMembership },
        { provide: NamespaceMembershipControllerService, useValue: namespaceMembership },
        { provide: UserControllerService, useValue: userController },
        { provide: CaseAgentRoomStateService, useValue: agentRoom },
        { provide: AgentStateService, useValue: agentState },
        { provide: UserStateService, useValue: { currentUser: () => ({ id: 'me', isAdmin }), loadMe: jest.fn() } },
      ],
    })
    const fixture = TestBed.createComponent(CaseMembersComponent)
    fixture.componentRef.setInput('caseId', CASE_ID)
    fixture.componentRef.setInput('namespaceId', NS_ID)
    fixture.detectChanges()
    return fixture
  }

  /** Ids the autocomplete would suggest for an empty query. */
  async function suggestedIds(fixture: ReturnType<typeof render>): Promise<string[]> {
    const dataSource = fixture.componentInstance['memberDataSource']
    return (await firstValueFrom(dataSource.search(''))).map((item) => item.id)
  }

  beforeEach(() => {
    caseMembership = {
      getMembersCaseMembership: jest.fn().mockReturnValue(of(caseMembers)),
      updateMembersCaseMembership: jest.fn(),
      inviteGuestCaseMembership: jest.fn(),
      searchGuestCandidatesCaseMembership: jest.fn().mockReturnValue(of([])),
    }
    namespaceMembership = { getMembersNamespaceMembership: jest.fn().mockReturnValue(of(namespaceMembers)) }
    userController = { listAllUser: jest.fn().mockReturnValue(of([])) }
    agentRoom = { listAgents: jest.fn().mockReturnValue(of([])), updateAgents: jest.fn() }
    agentState = { listEffective: jest.fn().mockReturnValue(of(effectiveAgents)) }
  })

  it.each([
    ['a regular user', false],
    ['a super-admin', true],
  ])('shows the add-member autocomplete to %s', (_label, isAdmin) => {
    const fixture = render(isAdmin)
    expect(fixture.nativeElement.querySelector('ds-autocomplete-input')).not.toBeNull()
    expect(fixture.nativeElement.textContent).not.toContain('Only a platform super-admin')
  })

  it.each([
    ['a regular user', false],
    ['a super-admin', true],
  ])(
    'suggests the namespace members (minus current members) to %s, never the platform directory',
    async (_label, isAdmin) => {
      const fixture = render(isAdmin)
      expect(namespaceMembership.getMembersNamespaceMembership).toHaveBeenCalledWith(NS_ID)
      expect(userController.listAllUser).not.toHaveBeenCalled()
      expect(await suggestedIds(fixture)).toEqual(['ns-colleague'])
    }
  )

  it('keeps the roster usable with an empty autocomplete when the candidates cannot be loaded', async () => {
    namespaceMembership.getMembersNamespaceMembership.mockReturnValue(throwError(() => ({ status: 404 })))
    const fixture = render(false)
    expect(fixture.nativeElement.textContent).not.toContain('Failed to load case members')
    expect(fixture.nativeElement.textContent).toContain('me@example.com')
    expect(await suggestedIds(fixture)).toEqual([])
  })

  describe('Participants panel', () => {
    const colleague: MemberItem = {
      id: 'ns-colleague',
      externalId: 'colleague',
      email: 'colleague@example.com',
      role: MemberItemRoleEnum.MEMBER,
      guest: false,
    }
    const rowOf = (fixture: ReturnType<typeof render>, text: string): HTMLElement =>
      Array.from<HTMLElement>(fixture.nativeElement.querySelectorAll('.case-members__member')).find((row) =>
        row.textContent?.includes(text)
      )!

    it('is a side panel titled Participants, with its icon', () => {
      const fixture = render(false)

      const title = fixture.nativeElement.querySelector('.ds-side-panel__title')
      expect(title.textContent).toContain('Participants')
      expect(title.querySelector('.material-symbols-outlined').textContent.trim()).toBe('group')
      expect(fixture.nativeElement.textContent).not.toContain('Share case')
    })

    it('closes through the close button of the header', () => {
      const fixture = render(false)
      const closed = jest.fn()
      fixture.componentInstance.closeRequested.subscribe(closed)

      fixture.nativeElement.querySelector('.ds-side-panel__header button[title="Close participants panel"]').click()

      expect(closed).toHaveBeenCalledTimes(1)
    })

    it('has flat sections, with no fieldset', () => {
      const fixture = render(false)

      expect(fixture.nativeElement.querySelector('fieldset')).toBeNull()
      expect(fixture.nativeElement.querySelectorAll('ds-panel-section')).toHaveLength(3)
    })

    it('shows an avatar for a person and a robot for an agent', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      agentRoom.listAgents.mockReturnValue(of([{ name: 'Architect', description: 'Reviews the design' }]))
      const fixture = render(false)

      expect(rowOf(fixture, 'colleague@example.com').querySelector('ds-avatar')).not.toBeNull()
      const agentRow = rowOf(fixture, '@Architect')
      expect(agentRow.querySelector('ds-avatar')).toBeNull()
      expect(agentRow.querySelector('.case-members__agent-avatar .material-symbols-outlined')?.textContent).toBe(
        'smart_toy'
      )
    })

    it('says (you) on the row of the current user, who has neither a role select nor a remove button', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      const fixture = render(false)

      const me = rowOf(fixture, 'me@example.com')
      expect(me.querySelector('.case-members__you')?.textContent).toContain('(you)')
      expect(me.querySelector('select')).toBeNull()
      expect(me.querySelector('.case-members__member-remove')).toBeNull()
      expect(rowOf(fixture, 'colleague@example.com').querySelector('.case-members__you')).toBeNull()
    })

    it('removes a person with a danger icon button', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      const fixture = render(false)

      const remove: HTMLButtonElement = rowOf(fixture, 'colleague@example.com').querySelector(
        'button.ds-icon-button--danger'
      )!
      expect(remove.getAttribute('aria-label')).toBe('Remove colleague@example.com')
      remove.click()
      fixture.detectChanges()

      expect(rowOf(fixture, 'colleague@example.com')).toBeUndefined()
    })

    it('keeps Save and Cancel in the footer of the panel', () => {
      const fixture = render(false)

      const footer: HTMLElement = fixture.nativeElement.querySelector('.ds-side-panel__footer')
      const labels = Array.from(footer.querySelectorAll('button')).map((b) => b.textContent?.trim())
      expect(labels).toEqual(['Save', 'Cancel'])
    })

    it('labels the add fields', () => {
      const fixture = render(false)

      const labels = Array.from(
        fixture.nativeElement.querySelectorAll('ds-autocomplete-input input') as NodeListOf<HTMLInputElement>
      ).map((input) => input.getAttribute('aria-label'))
      expect(labels).toEqual(['Add a member', 'Invite someone outside the namespace', 'Invite an agent'])
    })
  })

  describe('agents invited into the room', () => {
    const architect = { name: 'Architect', description: 'Reviews the design' }
    const qa = { name: 'QA-Architect', description: 'Looks for test gaps' }
    const colleagueItem: AutocompleteItem = {
      id: 'ns-colleague',
      name: 'colleague',
      description: 'colleague@example.com',
    }

    const agentsSection = (fixture: ReturnType<typeof render>): HTMLElement =>
      fixture.nativeElement.querySelectorAll('.case-members__section')[2]
    const agentAutocomplete = (fixture: ReturnType<typeof render>): AutocompleteInputComponent =>
      fixture.debugElement.queryAll(By.css('ds-autocomplete-input'))[2]!.componentInstance
    const searchAgents = async (fixture: ReturnType<typeof render>, query: string): Promise<string[]> =>
      (await firstValueFrom(fixture.componentInstance['agentDataSource'].search(query))).map((item) => item.id)
    /** Picks [name] in the agent autocomplete, as a click on a suggestion does. */
    const invite = (fixture: ReturnType<typeof render>, name: string): void => {
      fixture.componentInstance['onAgentSelected']({ id: name, name })
      fixture.detectChanges()
    }
    /** Renders the panel and spies on what it asks to close. */
    function renderWithCloseSpy(): { fixture: ReturnType<typeof render>; closed: jest.Mock } {
      const fixture = render(false)
      const closed = jest.fn()
      fixture.componentInstance.closeRequested.subscribe(closed)
      return { fixture, closed }
    }

    it('is a third section, under the members and the guests, that says nobody is invited', () => {
      const fixture = render(false)

      const section = agentsSection(fixture)
      expect(section.querySelector('.ds-panel-section__title')?.textContent).toContain('Agents')
      expect(section.querySelector('.ds-panel-section__hint')?.textContent).toContain('listening to the discussion')
      expect(section.textContent).toContain('No agents invited.')
      expect(section.querySelector('ds-autocomplete-input')).not.toBeNull()
      expect(agentRoom.listAgents).toHaveBeenCalledWith(CASE_ID)
      expect(agentState.listEffective).toHaveBeenCalledWith(NS_ID)
    })

    it('lists the invited agents by name only, removable, and explains what they do', () => {
      agentRoom.listAgents.mockReturnValue(of([architect, { name: 'Dev', description: null }]))
      const fixture = render(false)

      const rows = Array.from(agentsSection(fixture).querySelectorAll<HTMLElement>('.case-members__member'))
      expect(rows).toHaveLength(2)
      expect(rows[0]!.querySelector('.case-members__member-name')?.textContent).toBe('@Architect')
      expect(rows[0]!.querySelector('.case-members__member-name')?.getAttribute('title')).toBe('@Architect')
      expect(rows[0]!.querySelector('.case-members__member-email')).toBeNull()
      expect(rows[0]!.querySelector('.case-members__member-remove')).not.toBeNull()
      expect(agentsSection(fixture).textContent).toContain('listen silently and raise their hand')
      expect(agentsSection(fixture).textContent).not.toContain('No agents invited.')
    })

    it('warns about an invited agent that has no description, and only about that one', () => {
      agentRoom.listAgents.mockReturnValue(
        of([architect, { name: 'Dev', description: null }, { name: 'Ops', description: ' ' }])
      )
      const fixture = render(false)

      const rows = Array.from(agentsSection(fixture).querySelectorAll<HTMLElement>('.case-members__member'))
      expect(rows[0]!.querySelector('.case-members__agent-warning')).toBeNull()
      expect(rows[1]!.querySelector('.case-members__agent-warning')?.textContent).toContain('No description')
      expect(rows[2]!.querySelector('.case-members__agent-warning')).not.toBeNull()
    })

    it('suggests the agents of the namespace by name or description, never the ones already invited', async () => {
      agentRoom.listAgents.mockReturnValue(of([architect]))
      const fixture = render(false)

      expect(await searchAgents(fixture, 'arch')).toEqual(['QA-Architect'])
      expect(await searchAgents(fixture, 'design')).toEqual([])
      expect(await searchAgents(fixture, 'gaps')).toEqual(['QA-Architect'])
    })

    it('keeps the panel usable, with no agents, when they cannot be loaded', async () => {
      const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
      agentRoom.listAgents.mockReturnValue(throwError(() => ({ status: 404 })))
      agentState.listEffective.mockReturnValue(throwError(() => ({ status: 500 })))
      const fixture = render(false)

      expect(fixture.nativeElement.textContent).not.toContain('Failed to load case members')
      expect(agentsSection(fixture).textContent).toContain('No agents invited.')
      expect(await searchAgents(fixture, 'a')).toEqual([])
      warn.mockRestore()
    })

    it('adds a picked agent to the list at once, once, and stops suggesting it', async () => {
      const fixture = render(false)

      invite(fixture, 'Architect')
      invite(fixture, 'Architect')

      const names = Array.from(agentsSection(fixture).querySelectorAll('.case-members__member-name')).map(
        (name) => name.textContent
      )
      expect(names).toEqual(['@Architect'])
      expect(await searchAgents(fixture, 'architect')).toEqual(['QA-Architect'])
      expect(agentRoom.updateAgents).not.toHaveBeenCalled()
    })

    it('saves the invited agents on Save, without touching the members, then closes', () => {
      agentRoom.updateAgents.mockReturnValue(of([architect, qa]))
      const { fixture, closed } = renderWithCloseSpy()
      invite(fixture, 'Architect')
      invite(fixture, 'QA-Architect')

      fixture.componentInstance['submit']()

      expect(agentRoom.updateAgents).toHaveBeenCalledWith(CASE_ID, ['Architect', 'QA-Architect'])
      expect(caseMembership.updateMembersCaseMembership).not.toHaveBeenCalled()
      expect(closed).toHaveBeenCalledTimes(1)
    })

    it('saves the removal of an invited agent, and an emptied room', () => {
      agentRoom.listAgents.mockReturnValue(of([architect, qa]))
      agentRoom.updateAgents.mockReturnValueOnce(of([architect])).mockReturnValueOnce(of([]))
      const { fixture, closed } = renderWithCloseSpy()
      const remove = (name: string) =>
        (
          Array.from(agentsSection(fixture).querySelectorAll<HTMLElement>('.case-members__member'))
            .find((row) => row.textContent?.includes(name))!
            .querySelector('.case-members__member-remove') as HTMLButtonElement
        ).click()

      remove('QA-Architect')
      fixture.detectChanges()
      fixture.componentInstance['submit']()
      expect(agentRoom.updateAgents).toHaveBeenLastCalledWith(CASE_ID, ['Architect'])

      remove('Architect')
      fixture.detectChanges()
      fixture.componentInstance['submit']()
      expect(agentRoom.updateAgents).toHaveBeenLastCalledWith(CASE_ID, [])
      expect(closed).toHaveBeenCalledTimes(2)
    })

    it('closes at once, calling nothing, when neither the members nor the agents changed', () => {
      agentRoom.listAgents.mockReturnValue(of([architect, qa]))
      const { fixture, closed } = renderWithCloseSpy()

      // Same agents, picked again in another order: not a change.
      fixture.componentInstance['removeAgent']('Architect')
      invite(fixture, 'Architect')
      fixture.componentInstance['submit']()

      expect(agentRoom.updateAgents).not.toHaveBeenCalled()
      expect(caseMembership.updateMembersCaseMembership).not.toHaveBeenCalled()
      expect(closed).toHaveBeenCalledTimes(1)
    })

    it('saves only the members when only they changed', () => {
      caseMembership.updateMembersCaseMembership.mockReturnValue(of([...caseMembers, namespaceMembers[1]!]))
      const { fixture, closed } = renderWithCloseSpy()
      fixture.componentInstance['onMemberSelected'](colleagueItem)

      fixture.componentInstance['submit']()

      expect(caseMembership.updateMembersCaseMembership).toHaveBeenCalledTimes(1)
      expect(agentRoom.updateAgents).not.toHaveBeenCalled()
      expect(closed).toHaveBeenCalledTimes(1)
    })

    it('saves both when both changed, and closes once, after the two', () => {
      caseMembership.updateMembersCaseMembership.mockReturnValue(of([...caseMembers, namespaceMembers[1]!]))
      agentRoom.updateAgents.mockReturnValue(of([architect]))
      const { fixture, closed } = renderWithCloseSpy()
      fixture.componentInstance['onMemberSelected'](colleagueItem)
      invite(fixture, 'Architect')

      fixture.componentInstance['submit']()

      expect(caseMembership.updateMembersCaseMembership).toHaveBeenCalledWith(CASE_ID, [
        { userId: 'ns-colleague', role: 'MEMBER' },
      ])
      expect(agentRoom.updateAgents).toHaveBeenCalledWith(CASE_ID, ['Architect'])
      expect(closed).toHaveBeenCalledTimes(1)
    })

    it('says why the server refused the agents, with its own message, and stays open', () => {
      agentRoom.updateAgents.mockReturnValue(
        throwError(() => ({ status: 400, error: { message: "Agent 'Ghost' is not available in this namespace" } }))
      )
      const { fixture, closed } = renderWithCloseSpy()
      invite(fixture, 'Ghost')

      fixture.componentInstance['submit']()
      fixture.detectChanges()

      expect(fixture.nativeElement.querySelector('.case-members__error')?.textContent).toContain('Ghost')
      expect(closed).not.toHaveBeenCalled()
      expect(fixture.componentInstance['isSubmitting']()).toBe(false)
    })

    it('keeps what the members saved when the agents are refused, and stays open', () => {
      caseMembership.updateMembersCaseMembership.mockReturnValue(of([...caseMembers, namespaceMembers[1]!]))
      agentRoom.updateAgents.mockReturnValue(throwError(() => ({ status: 403 })))
      const { fixture, closed } = renderWithCloseSpy()
      fixture.componentInstance['onMemberSelected'](colleagueItem)
      invite(fixture, 'Architect')

      fixture.componentInstance['submit']()
      fixture.detectChanges()

      expect(fixture.nativeElement.querySelector('.case-members__error')?.textContent).toContain(
        'Only a case admin can invite agents'
      )
      expect(closed).not.toHaveBeenCalled()
      // The members are saved: saving again must not send them a second time.
      caseMembership.updateMembersCaseMembership.mockClear()
      agentRoom.updateAgents.mockReturnValue(of([architect]))
      fixture.componentInstance['submit']()
      expect(caseMembership.updateMembersCaseMembership).not.toHaveBeenCalled()
      expect(closed).toHaveBeenCalledTimes(1)
    })

    it('stops at ten agents: the autocomplete is disabled and says why', () => {
      const ten = Array.from({ length: 10 }, (_, i) => ({ name: `agent-${i}`, description: null }))
      agentRoom.listAgents.mockReturnValue(of(ten))
      const fixture = render(false)

      expect(agentAutocomplete(fixture).disabled).toBe(true)
      expect(agentsSection(fixture).textContent).toContain('At most 10 agents')
      invite(fixture, 'Eleventh')
      expect(fixture.componentInstance['selectedAgents']()).toHaveLength(10)
    })

    it('leaves the autocomplete enabled below ten agents', () => {
      agentRoom.listAgents.mockReturnValue(of([architect]))
      const fixture = render(false)

      expect(agentAutocomplete(fixture).disabled).toBe(false)
      expect(agentsSection(fixture).textContent).not.toContain('At most 10 agents')
    })

    it('waits for the current user before listing the agents that can be invited, which depend on who they are', () => {
      const me = signal<User | null>(null)
      const loadedMe = new Subject<User>()
      TestBed.configureTestingModule({
        imports: [CaseMembersComponent],
        providers: [
          { provide: CaseMembershipControllerService, useValue: caseMembership },
          { provide: NamespaceMembershipControllerService, useValue: namespaceMembership },
          { provide: UserControllerService, useValue: userController },
          { provide: CaseAgentRoomStateService, useValue: agentRoom },
          { provide: AgentStateService, useValue: agentState },
          { provide: UserStateService, useValue: { currentUser: me, loadMe: jest.fn(() => loadedMe) } },
        ],
      })
      const fixture = TestBed.createComponent(CaseMembersComponent)
      fixture.componentRef.setInput('caseId', CASE_ID)
      fixture.componentRef.setInput('namespaceId', NS_ID)
      fixture.detectChanges()

      expect(agentState.listEffective).not.toHaveBeenCalled()
      expect(caseMembership.getMembersCaseMembership).not.toHaveBeenCalled()

      // What loadMe does: the user is in the state before the call answers.
      me.set({ id: 'me' } as User)
      loadedMe.next({ id: 'me' } as User)
      fixture.detectChanges()

      expect(agentState.listEffective).toHaveBeenCalledWith(NS_ID)
      expect(fixture.componentInstance['selectedMembers']()).toHaveLength(1)
    })

    it('still loads the panel when the current user cannot be loaded', () => {
      const error = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      TestBed.configureTestingModule({
        imports: [CaseMembersComponent],
        providers: [
          { provide: CaseMembershipControllerService, useValue: caseMembership },
          { provide: NamespaceMembershipControllerService, useValue: namespaceMembership },
          { provide: UserControllerService, useValue: userController },
          { provide: CaseAgentRoomStateService, useValue: agentRoom },
          { provide: AgentStateService, useValue: agentState },
          {
            provide: UserStateService,
            useValue: { currentUser: signal<User | null>(null), loadMe: () => throwError(() => ({ status: 500 })) },
          },
        ],
      })
      const fixture = TestBed.createComponent(CaseMembersComponent)
      fixture.componentRef.setInput('caseId', CASE_ID)
      fixture.componentRef.setInput('namespaceId', NS_ID)
      fixture.detectChanges()

      expect(fixture.componentInstance['selectedMembers']()).toHaveLength(1)
      expect(fixture.nativeElement.textContent).not.toContain('Failed to load case members')
      error.mockRestore()
    })
  })

  describe('guests, invited from outside the namespace', () => {
    const guest: MemberItem = {
      id: 'guest-1',
      externalId: 'jane@acme.com',
      email: 'jane@acme.com',
      role: MemberItemRoleEnum.MEMBER,
      guest: true,
    }
    const colleague: MemberItem = {
      id: 'ns-colleague',
      externalId: 'colleague',
      email: 'colleague@example.com',
      role: MemberItemRoleEnum.MEMBER,
      guest: false,
    }

    const rows = (fixture: ReturnType<typeof render>): HTMLElement[] =>
      Array.from(fixture.nativeElement.querySelectorAll('.case-members__member'))
    const rowOf = (fixture: ReturnType<typeof render>, text: string): HTMLElement =>
      rows(fixture).find((row) => row.textContent?.includes(text))!
    const dialog = (fixture: ReturnType<typeof render>): ConfirmDialogComponent =>
      fixture.debugElement.query((el) => el.componentInstance instanceof ConfirmDialogComponent).componentInstance
    const membersList = (fixture: ReturnType<typeof render>): HTMLElement =>
      fixture.nativeElement.querySelectorAll('.case-members__section')[0]
    const guestsList = (fixture: ReturnType<typeof render>): HTMLElement =>
      fixture.nativeElement.querySelectorAll('.case-members__section')[1]

    /** The suggestion of the search over the platform, as the autocomplete builds it. */
    const janeItem: AutocompleteItem = { id: 'jane@acme.com', name: 'Jane Doe', description: 'jane@acme.com' }

    /** Picks [item] in the guest autocomplete (the second one of the dialog): the confirmation opens. */
    function pickGuest(fixture: ReturnType<typeof render>, item: AutocompleteItem = janeItem): void {
      const autocompletes = fixture.debugElement.queryAll(By.css('ds-autocomplete-input'))
      ;(autocompletes[1]!.componentInstance as AutocompleteInputComponent).itemSelected.emit(item)
      fixture.detectChanges()
    }

    it('lists a guest in the Guests list only, read-only as member and removable, never among the Members', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, guest]))
      const fixture = render(false)

      expect(membersList(fixture).textContent).not.toContain('jane@acme.com')
      const row = rowOf(fixture, 'jane@acme.com')
      expect(guestsList(fixture).contains(row)).toBe(true)
      expect(guestsList(fixture).textContent).toContain('Guests')
      expect(row.querySelector('select')).toBeNull()
      expect(row.querySelector('.case-members__member-role-badge')?.textContent).toContain('member')
      expect(row.querySelector('.case-members__member-remove')).not.toBeNull()
      expect(fixture.nativeElement.textContent).toContain('Guests can read this conversation and its case files')
      expect(fixture.nativeElement.textContent).not.toContain('No guests.')
    })

    it('keeps the role select of a namespace member in the Members list, and says there are no guests', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      const fixture = render(false)

      const row = rowOf(fixture, 'colleague@example.com')
      expect(membersList(fixture).contains(row)).toBe(true)
      expect(row.querySelector('select')).not.toBeNull()
      expect(guestsList(fixture).textContent).toContain('No guests.')
      expect(fixture.nativeElement.textContent).not.toContain('Guests can read')
    })

    it('searches the guest candidates of the case on the server, not the namespace members', async () => {
      caseMembership.searchGuestCandidatesCaseMembership.mockReturnValue(
        of([{ id: 'u-9', externalId: 'jane@acme.com', email: 'jane@acme.com', firstname: 'Jane', lastname: 'Doe' }])
      )
      const fixture = render(false)

      const items = await firstValueFrom(fixture.componentInstance['guestDataSource'].search('ja'))

      expect(caseMembership.searchGuestCandidatesCaseMembership).toHaveBeenCalledWith(CASE_ID, 'ja')
      expect(items).toEqual([janeItem])
    })

    it('asks for confirmation first, with a message that states the risk and names the email of the pick', () => {
      const fixture = render(false)

      pickGuest(fixture)

      const confirmation = dialog(fixture)
      expect(confirmation.open()).toBe(true)
      expect(confirmation.title()).toBe('Share outside the namespace?')
      expect(confirmation.confirmLabel()).toBe('Share with guest')
      expect(confirmation.message()).toContain('jane@acme.com is not a member of this namespace')
      expect(confirmation.message()).toContain('namespace files')
      expect(confirmation.message()).toContain('before you share it or after')
      expect(caseMembership.inviteGuestCaseMembership).not.toHaveBeenCalled()
    })

    it('invites nothing when the confirmation is cancelled', () => {
      const fixture = render(false)
      pickGuest(fixture)

      dialog(fixture).cancelled.emit()
      fixture.detectChanges()

      expect(dialog(fixture).open()).toBe(false)
      expect(caseMembership.inviteGuestCaseMembership).not.toHaveBeenCalled()
    })

    it('invites the picked external id once confirmed, lists the guest and keeps the unsaved edits of the others', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      caseMembership.inviteGuestCaseMembership.mockReturnValue(of([...caseMembers, colleague, guest]))
      const fixture = render(false)
      // An unsaved edit of another row: the colleague is made admin.
      const select: HTMLSelectElement = rowOf(fixture, 'colleague@example.com').querySelector('select')!
      select.value = 'ADMIN'
      select.dispatchEvent(new Event('change'))
      fixture.detectChanges()
      pickGuest(fixture)

      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(caseMembership.inviteGuestCaseMembership).toHaveBeenCalledWith(CASE_ID, {
        externalId: 'jane@acme.com',
        acknowledgedNamespaceRisk: true,
      })
      expect(guestsList(fixture).contains(rowOf(fixture, 'jane@acme.com'))).toBe(true)
      expect(membersList(fixture).textContent).not.toContain('jane@acme.com')
      // The unsaved role change is still there.
      expect(rowOf(fixture, 'colleague@example.com').querySelector('select')!.value).toBe('ADMIN')
      // The guest is offered the link.
      expect(fixture.nativeElement.textContent).toContain('jane@acme.com was added as a guest')
      expect(fixture.nativeElement.querySelector('ds-copy-button')).not.toBeNull()
    })

    it('does not suggest again a guest just added', async () => {
      caseMembership.inviteGuestCaseMembership.mockReturnValue(of([...caseMembers, guest]))
      caseMembership.searchGuestCandidatesCaseMembership.mockReturnValue(
        of([{ id: 'guest-1', externalId: 'jane@acme.com', email: 'jane@acme.com' }])
      )
      const fixture = render(false)
      pickGuest(fixture)
      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(await firstValueFrom(fixture.componentInstance['guestDataSource'].search('jane'))).toEqual([])
    })

    it('does not send the guest again on Save: only the edits of the others are sent', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      caseMembership.inviteGuestCaseMembership.mockReturnValue(of([...caseMembers, colleague, guest]))
      caseMembership.updateMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague, guest]))
      const fixture = render(false)
      pickGuest(fixture)
      dialog(fixture).confirmed.emit()
      fixture.detectChanges()
      const select: HTMLSelectElement = rowOf(fixture, 'colleague@example.com').querySelector('select')!
      select.value = 'ADMIN'
      select.dispatchEvent(new Event('change'))
      fixture.detectChanges()

      fixture.componentInstance['submit']()

      expect(caseMembership.updateMembersCaseMembership).toHaveBeenCalledWith(CASE_ID, [
        { userId: 'ns-colleague', role: 'ADMIN' },
      ])
    })

    it('shows the message of the server when the invitation is refused with a 422', () => {
      caseMembership.inviteGuestCaseMembership.mockReturnValue(
        throwError(() => ({ status: 422, error: { message: 'No AgentOS user with this id: they must sign in once' } }))
      )
      const fixture = render(false)
      pickGuest(fixture, { id: 'ghost@acme.com', name: 'ghost@acme.com', description: 'ghost@acme.com' })

      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(fixture.nativeElement.querySelector('.case-members__error')?.textContent).toContain(
        'No AgentOS user with this id'
      )
      expect(fixture.nativeElement.textContent).not.toContain('was added as a guest')
    })
  })
})
