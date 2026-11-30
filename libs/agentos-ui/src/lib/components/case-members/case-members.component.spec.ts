import { TestBed } from '@angular/core/testing'
import { ConfirmDialogComponent } from '@whoz-oss/design-system'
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

    /** Types [email] in the guest field and clicks Invite: the confirmation opens. */
    function typeAndInvite(fixture: ReturnType<typeof render>, email: string): void {
      const input: HTMLInputElement = fixture.nativeElement.querySelector('.case-members__guest-input')
      input.value = email
      input.dispatchEvent(new Event('input'))
      fixture.detectChanges()
      fixture.nativeElement.querySelector('.case-members__guest-invite').click()
      fixture.detectChanges()
    }

    it('marks a guest with a badge and gives them no role select, but keeps the remove button', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, guest]))
      const fixture = render(false)

      const row = rowOf(fixture, 'jane@acme.com')
      expect(row.querySelector('.case-members__member-guest')?.textContent).toContain('Guest')
      expect(row.querySelector('select')).toBeNull()
      expect(row.querySelector('.case-members__member-role-badge')?.textContent).toContain('member')
      expect(row.querySelector('.case-members__member-remove')).not.toBeNull()
      expect(fixture.nativeElement.textContent).toContain('Guests can read this conversation and its case files')
    })

    it('shows no badge, no hint, and keeps the role select, for a namespace member', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      const fixture = render(false)

      const row = rowOf(fixture, 'colleague@example.com')
      expect(row.querySelector('.case-members__member-guest')).toBeNull()
      expect(row.querySelector('select')).not.toBeNull()
      expect(fixture.nativeElement.textContent).not.toContain('Guests can read')
    })

    it('disables Invite until an email is typed', () => {
      const fixture = render(false)
      const button = (): HTMLButtonElement => fixture.nativeElement.querySelector('.case-members__guest-invite')
      expect(button().disabled).toBe(true)

      const input: HTMLInputElement = fixture.nativeElement.querySelector('.case-members__guest-input')
      input.value = '   '
      input.dispatchEvent(new Event('input'))
      fixture.detectChanges()
      expect(button().disabled).toBe(true)

      input.value = 'jane@acme.com'
      input.dispatchEvent(new Event('input'))
      fixture.detectChanges()
      expect(button().disabled).toBe(false)
    })

    it('asks for confirmation first, with a message that states the risk and names the email', () => {
      const fixture = render(false)

      typeAndInvite(fixture, ' jane@acme.com ')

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
      typeAndInvite(fixture, 'jane@acme.com')

      dialog(fixture).cancelled.emit()
      fixture.detectChanges()

      expect(dialog(fixture).open()).toBe(false)
      expect(caseMembership.inviteGuestCaseMembership).not.toHaveBeenCalled()
    })

    it('invites the trimmed email once confirmed, adds the guest and keeps the unsaved edits of the others', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      caseMembership.inviteGuestCaseMembership.mockReturnValue(of([...caseMembers, colleague, guest]))
      const fixture = render(false)
      // An unsaved edit of another row: the colleague is made admin.
      const select: HTMLSelectElement = rowOf(fixture, 'colleague@example.com').querySelector('select')!
      select.value = 'ADMIN'
      select.dispatchEvent(new Event('change'))
      fixture.detectChanges()
      typeAndInvite(fixture, '  jane@acme.com ')

      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(caseMembership.inviteGuestCaseMembership).toHaveBeenCalledWith(CASE_ID, {
        externalId: 'jane@acme.com',
        acknowledgedNamespaceRisk: true,
      })
      expect(rowOf(fixture, 'jane@acme.com').querySelector('.case-members__member-guest')).not.toBeNull()
      // The unsaved role change is still there.
      expect(rowOf(fixture, 'colleague@example.com').querySelector('select')!.value).toBe('ADMIN')
      // The guest is offered the link, and the field is empty again.
      expect(fixture.nativeElement.textContent).toContain('jane@acme.com was added as a guest')
      expect(fixture.nativeElement.querySelector('ds-copy-button')).not.toBeNull()
      expect((fixture.nativeElement.querySelector('.case-members__guest-input') as HTMLInputElement).value).toBe('')
    })

    it('does not send the guest again on Save: only the edits of the others are sent', () => {
      caseMembership.getMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague]))
      caseMembership.inviteGuestCaseMembership.mockReturnValue(of([...caseMembers, colleague, guest]))
      caseMembership.updateMembersCaseMembership.mockReturnValue(of([...caseMembers, colleague, guest]))
      const fixture = render(false)
      typeAndInvite(fixture, 'jane@acme.com')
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
      typeAndInvite(fixture, 'ghost@acme.com')

      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(fixture.nativeElement.querySelector('.case-members__error')?.textContent).toContain(
        'No AgentOS user with this id'
      )
      expect(fixture.nativeElement.textContent).not.toContain('was added as a guest')
    })
  })
})
