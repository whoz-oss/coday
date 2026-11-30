import { TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { AutocompleteItem, ConfirmDialogComponent } from '@whoz-oss/design-system'
import {
  CaseMembershipControllerService,
  MemberItem,
  MemberItemRoleEnum,
  NamespaceMembershipControllerService,
  UserControllerService,
} from '@whoz-oss/agentos-api-client'
import { firstValueFrom, of, throwError } from 'rxjs'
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

  /** The real CaseMemberStateService runs on top of mocked API services, so the spec sees which endpoints are hit. */
  function render(isAdmin: boolean) {
    TestBed.configureTestingModule({
      imports: [CaseMembersComponent],
      providers: [
        { provide: CaseMembershipControllerService, useValue: caseMembership },
        { provide: NamespaceMembershipControllerService, useValue: namespaceMembership },
        { provide: UserControllerService, useValue: userController },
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
