import { TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { ProjectApiService, type MemberItem } from '@whoz-oss/agentos-api-client'
import { AutocompleteInputComponent, AutocompleteItem, ConfirmDialogComponent } from '@whoz-oss/design-system'
import { firstValueFrom, of, throwError } from 'rxjs'
import { NamespaceMemberStateService } from '../../services/namespace-member-state.service'
import { UserStateService } from '../../services/user-state.service'
import { ProjectMembersPanelComponent } from './project-members-panel.component'

describe('ProjectMembersPanelComponent', () => {
  const member = (id: string, over: Partial<MemberItem> = {}): MemberItem =>
    ({
      id,
      email: `${id}@acme.test`,
      externalId: id,
      firstname: id,
      role: 'MEMBER',
      guest: false,
      ...over,
    }) as MemberItem

  let api: Record<'updateMembers' | 'inviteGuest' | 'searchGuestCandidates', jest.Mock>
  let namespaceMembers: { listMembers: jest.Mock }

  function render(inputs: Record<string, unknown> = {}) {
    api = {
      updateMembers: jest.fn().mockReturnValue(of([])),
      inviteGuest: jest.fn().mockReturnValue(of([])),
      searchGuestCandidates: jest.fn().mockReturnValue(of([])),
    }
    namespaceMembers = {
      listMembers: jest.fn().mockReturnValue(of([member('n-1', { firstname: 'Nora' }), member('a'), member('b')])),
    }
    TestBed.configureTestingModule({
      imports: [ProjectMembersPanelComponent],
      providers: [
        { provide: ProjectApiService, useValue: api },
        { provide: NamespaceMemberStateService, useValue: namespaceMembers },
        { provide: UserStateService, useValue: { currentUser: () => ({ id: 'me' }) } },
      ],
    })
    const fixture = TestBed.createComponent(ProjectMembersPanelComponent)
    fixture.componentRef.setInput('projectId', 'p-1')
    fixture.componentRef.setInput('namespaceId', 'ns-1')
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
    fixture.detectChanges()
    return fixture
  }

  type Fixture = ReturnType<typeof render>
  const host = (fixture: Fixture) => fixture.nativeElement as HTMLElement
  const rows = (fixture: Fixture) => Array.from(host(fixture).querySelectorAll<HTMLElement>('.project-members__row'))
  const rowOf = (fixture: Fixture, text: string) => rows(fixture).find((row) => row.textContent?.includes(text))!
  const sections = (fixture: Fixture) => host(fixture).querySelectorAll('ds-panel-section')
  const dialog = (fixture: Fixture): ConfirmDialogComponent =>
    fixture.debugElement.query((el) => el.componentInstance instanceof ConfirmDialogComponent).componentInstance
  const saveButton = (fixture: Fixture) =>
    host(fixture).querySelector<HTMLButtonElement>('[data-track="ProjectMembers-save"]')!
  const changeRole = (fixture: Fixture, row: HTMLElement, role: string) => {
    const select = row.querySelector('select')!
    select.value = role
    select.dispatchEvent(new Event('change'))
    fixture.detectChanges()
  }
  /** Picks [item] in the guest autocomplete (the second one of the panel): the confirmation opens. */
  const pickGuest = (fixture: Fixture, item: AutocompleteItem) => {
    const autocompletes = fixture.debugElement.queryAll(By.css('ds-autocomplete-input'))
    ;(autocompletes[1].componentInstance as AutocompleteInputComponent).itemSelected.emit(item)
    fixture.detectChanges()
  }
  const janeItem: AutocompleteItem = { id: 'jane@acme.com', name: 'Jane Doe', description: 'jane@acme.com' }

  afterEach(() => TestBed.resetTestingModule())

  describe('read-only (canManage false)', () => {
    it('lists the members with their role, and the guests apart with a guest tag', () => {
      const fixture = render({
        members: [member('a', { role: 'ADMIN' }), member('b'), member('g', { guest: true })],
      })

      expect(sections(fixture)[0].querySelectorAll('.project-members__row')).toHaveLength(2)
      expect(sections(fixture)[0].textContent).toContain('admin')
      expect(sections(fixture)[1].querySelectorAll('.project-members__row')).toHaveLength(1)
      expect(sections(fixture)[1].textContent).toContain('guest')
    })

    it('says so when there is nobody yet', () => {
      const fixture = render({ members: [] })

      expect(rows(fixture)).toHaveLength(0)
      expect(host(fixture).textContent).toContain('No members yet.')
      expect(host(fixture).textContent).toContain('No guests.')
    })

    it('offers no select, no remove, no autocomplete and no Save, and loads no candidate', () => {
      const fixture = render({ members: [member('a', { role: 'ADMIN' }), member('g', { guest: true })] })

      expect(host(fixture).querySelector('select')).toBeNull()
      expect(host(fixture).querySelector('button[title^="Remove"]')).toBeNull()
      expect(host(fixture).querySelector('ds-autocomplete-input')).toBeNull()
      expect(saveButton(fixture)).toBeNull()
      expect(namespaceMembers.listMembers).not.toHaveBeenCalled()
    })

    it('does not repeat the email when it is the label', () => {
      const fixture = render({ members: [{ id: 'x', email: 'x@acme.test', externalId: 'x', role: 'MEMBER' }] })

      expect(host(fixture).querySelectorAll('.project-members__email')).toHaveLength(0)
    })

    it('never sends a change', () => {
      const fixture = render({ members: [member('a', { role: 'ADMIN' })] })

      fixture.componentInstance['removeMember']('a')
      fixture.componentInstance['submit']()

      expect(api.updateMembers).not.toHaveBeenCalled()
    })
  })

  describe('an administrator', () => {
    const roster = [member('a', { role: 'ADMIN' }), member('b'), member('me', { role: 'ADMIN' })]

    it('has the Participants frame, a role select and a remove button per member, and the candidates of the namespace', () => {
      const fixture = render({ members: roster, canManage: true })

      expect(host(fixture).querySelector('ds-side-panel')?.textContent).toContain('Participants')
      expect(rowOf(fixture, 'b@acme.test').querySelector('select')).not.toBeNull()
      expect(rowOf(fixture, 'b@acme.test').querySelector('button[title^="Remove"]')).not.toBeNull()
      expect(namespaceMembers.listMembers).toHaveBeenCalledWith('ns-1')
      expect(host(fixture).querySelectorAll('ds-autocomplete-input')).toHaveLength(2)
    })

    it('gives the row of the current user a badge: no select, no remove', () => {
      const fixture = render({ members: roster, canManage: true })
      const row = rowOf(fixture, 'me@acme.test')

      expect(row.querySelector('select')).toBeNull()
      expect(row.querySelector('button[title^="Remove"]')).toBeNull()
      expect(row.textContent).toContain('(you)')
      expect(row.querySelector('.project-members__role')?.textContent).toContain('admin')
    })

    it('suggests the members of the namespace who are not on the project yet', async () => {
      const fixture = render({ members: roster, canManage: true })

      const items = await firstValueFrom(fixture.componentInstance['memberDataSource'].search(''))

      expect(items.map((item) => item.id)).toEqual(['n-1'])
    })

    it('sends the delta only on Save, emits saved then closeRequested and re-applies the answer', () => {
      const fixture = render({ members: roster, canManage: true })
      api.updateMembers.mockReturnValue(
        of([member('a', { role: 'ADMIN' }), member('me', { role: 'ADMIN' }), member('n-1')])
      )
      const emitted: string[] = []
      fixture.componentInstance.saved.subscribe(() => emitted.push('saved'))
      fixture.componentInstance.closeRequested.subscribe(() => emitted.push('closed'))
      // b is removed, n-1 is added, a is made a plain member.
      rowOf(fixture, 'b@acme.test').querySelector<HTMLButtonElement>('button[title^="Remove"]')!.click()
      fixture.componentInstance['onMemberSelected']({ id: 'n-1', name: 'Nora', description: 'n-1@acme.test' })
      fixture.detectChanges()
      changeRole(fixture, rowOf(fixture, 'a@acme.test'), 'MEMBER')

      saveButton(fixture).click()
      fixture.detectChanges()

      expect(api.updateMembers).toHaveBeenCalledWith('p-1', [
        { userId: 'a', role: 'MEMBER' },
        { userId: 'n-1', role: 'MEMBER' },
        { userId: 'b' },
      ])
      expect(emitted).toEqual(['saved', 'closed'])
    })

    it('only closes when nothing changed', () => {
      const fixture = render({ members: roster, canManage: true })
      let closed = 0
      fixture.componentInstance.closeRequested.subscribe(() => closed++)

      saveButton(fixture).click()

      expect(closed).toBe(1)
      expect(api.updateMembers).not.toHaveBeenCalled()
    })

    it('blocks Save without an ADMIN, and says so', () => {
      const fixture = render({ members: [member('a', { role: 'ADMIN' }), member('b')], canManage: true })

      changeRole(fixture, rowOf(fixture, 'a@acme.test'), 'MEMBER')

      expect(saveButton(fixture).disabled).toBe(true)
      expect(host(fixture).textContent).toContain('At least one ADMIN must remain on the project.')
      fixture.componentInstance['submit']()
      expect(api.updateMembers).not.toHaveBeenCalled()
      expect(fixture.componentInstance['errorMessage']()).toContain('At least one ADMIN')
    })

    it('shows the sentence of rosterErrorMessage when the server refuses', () => {
      const fixture = render({ members: roster, canManage: true })
      api.updateMembers.mockReturnValue(throwError(() => ({ status: 403 })))
      fixture.componentInstance['removeMember']('b')

      fixture.componentInstance['submit']()
      fixture.detectChanges()

      expect(host(fixture).querySelector('.project-members__error')?.textContent).toContain(
        'You cannot change the members of this project.'
      )
    })

    it('closes on Cancel without sending anything', () => {
      const fixture = render({ members: roster, canManage: true })
      let closed = 0
      fixture.componentInstance.closeRequested.subscribe(() => closed++)
      fixture.componentInstance['removeMember']('b')

      host(fixture).querySelectorAll<HTMLButtonElement>('.project-members__actions button')[1].click()

      expect(closed).toBe(1)
      expect(api.updateMembers).not.toHaveBeenCalled()
    })

    it('does not overwrite unsaved edits when the host hands the roster over again', () => {
      const fixture = render({ members: roster, canManage: true })
      fixture.componentInstance['removeMember']('b')

      fixture.componentRef.setInput('members', [...roster, member('late')])
      fixture.detectChanges()

      expect(host(fixture).textContent).not.toContain('b@acme.test')
      expect(host(fixture).textContent).not.toContain('late@acme.test')
    })

    it('follows the roster of the host while it has no edit', () => {
      const fixture = render({ members: roster, canManage: true })

      fixture.componentRef.setInput('members', [...roster, member('late')])
      fixture.detectChanges()

      expect(host(fixture).textContent).toContain('late@acme.test')
    })
  })

  describe('guests', () => {
    const guest = member('guest-1', {
      email: 'jane@acme.com',
      externalId: 'jane@acme.com',
      firstname: undefined,
      guest: true,
    })
    const base = [member('me', { role: 'ADMIN' }), member('b')]

    it('lists a guest in the Guests list only, removable, with no role select, and says what guests read', () => {
      const fixture = render({ members: [...base, guest], canManage: true })
      const row = rowOf(fixture, 'jane@acme.com')

      expect(sections(fixture)[1].contains(row)).toBe(true)
      expect(sections(fixture)[0].textContent).not.toContain('jane@acme.com')
      expect(row.querySelector('select')).toBeNull()
      expect(row.querySelector('button[title^="Remove"]')).not.toBeNull()
      expect(host(fixture).textContent).toContain('Guests can read every case and every file of this project')
    })

    it('never offers the Admin role to a guest: the setter keeps it a member', () => {
      const fixture = render({ members: [...base, guest], canManage: true })

      fixture.componentInstance['setMemberRole']('guest-1', { target: { value: 'ADMIN' } } as unknown as Event)

      const entry = fixture.componentInstance['roster']().find((candidate) => candidate.userId === 'guest-1')
      expect(entry?.role).toBe('MEMBER')
    })

    it('searches the guest candidates of the project on the server', () => {
      const fixture = render({ members: base, canManage: true })

      fixture.componentInstance['guestDataSource'].search('ja').subscribe()

      expect(api.searchGuestCandidates).toHaveBeenCalledWith('p-1', 'ja')
    })

    it('asks for confirmation first, stating the risk', () => {
      const fixture = render({ members: base, canManage: true })

      pickGuest(fixture, janeItem)

      const confirmation = dialog(fixture)
      expect(confirmation.open()).toBe(true)
      expect(confirmation.title()).toBe('Share outside the namespace?')
      expect(confirmation.confirmLabel()).toBe('Invite as guest')
      expect(confirmation.message()).toContain('Guests can read every case and every file of this project')
      expect(api.inviteGuest).not.toHaveBeenCalled()
    })

    it('invites nothing when the confirmation is cancelled', () => {
      const fixture = render({ members: base, canManage: true })
      pickGuest(fixture, janeItem)

      dialog(fixture).cancelled.emit()
      fixture.detectChanges()

      expect(dialog(fixture).open()).toBe(false)
      expect(api.inviteGuest).not.toHaveBeenCalled()
    })

    it('invites with the acknowledgement once confirmed, lists the guest, keeps unsaved edits and gives the link', () => {
      const fixture = render({ members: base, canManage: true })
      api.inviteGuest.mockReturnValue(of([...base, guest]))
      const saved: string[] = []
      fixture.componentInstance.saved.subscribe(() => saved.push('saved'))
      changeRole(fixture, rowOf(fixture, 'b@acme.test'), 'ADMIN')
      pickGuest(fixture, janeItem)

      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(api.inviteGuest).toHaveBeenCalledWith('p-1', { externalId: 'jane@acme.com', acknowledgedRisk: true })
      expect(sections(fixture)[1].contains(rowOf(fixture, 'jane@acme.com'))).toBe(true)
      // The unsaved role change is still there.
      expect(rowOf(fixture, 'b@acme.test').querySelector('select')!.value).toBe('ADMIN')
      expect(host(fixture).textContent).toContain('Jane Doe was added as a guest')
      expect(host(fixture).querySelector('ds-copy-button')).not.toBeNull()
      expect(fixture.componentInstance['projectLink']()).toContain('/agentos/home?ns=ns-1&project=p-1')
      expect(saved).toEqual(['saved'])
    })

    it('does not send the guest again on Save: only the edits of the others are sent', () => {
      const fixture = render({ members: base, canManage: true })
      api.inviteGuest.mockReturnValue(of([...base, guest]))
      api.updateMembers.mockReturnValue(of([...base, guest]))
      pickGuest(fixture, janeItem)
      dialog(fixture).confirmed.emit()
      fixture.detectChanges()
      changeRole(fixture, rowOf(fixture, 'b@acme.test'), 'ADMIN')

      saveButton(fixture).click()

      expect(api.updateMembers).toHaveBeenCalledWith('p-1', [{ userId: 'b', role: 'ADMIN' }])
    })

    it('does not suggest again a guest just added', async () => {
      const fixture = render({ members: base, canManage: true })
      api.inviteGuest.mockReturnValue(of([...base, guest]))
      api.searchGuestCandidates.mockReturnValue(
        of([{ id: 'u-9', externalId: 'jane@acme.com', email: 'jane@acme.com' }])
      )
      pickGuest(fixture, janeItem)
      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(await firstValueFrom(fixture.componentInstance['guestDataSource'].search('jane'))).toEqual([])
    })

    it('shows the message of the server when the invitation is refused', () => {
      const fixture = render({ members: base, canManage: true })
      api.inviteGuest.mockReturnValue(throwError(() => ({ status: 422, error: { message: 'Unknown user' } })))
      pickGuest(fixture, janeItem)

      dialog(fixture).confirmed.emit()
      fixture.detectChanges()

      expect(host(fixture).querySelector('.project-members__error')?.textContent).toContain('Unknown user')
      expect(host(fixture).textContent).not.toContain('was added as a guest')
    })
  })
})
