import { provideHttpClient } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { ProjectApiService } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { NamespaceMemberStateService } from '../../services/namespace-member-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { GUEST_RISK_TEXT, ProjectSettingsComponent } from './project-settings.component'

describe('ProjectSettingsComponent', () => {
  const project = (over: Record<string, unknown> = {}) => ({
    id: 'p-1',
    namespaceId: 'ns-1',
    name: 'Alpha',
    description: 'first',
    guest: false,
    canContribute: true,
    canAdminister: true,
    ...over,
  })
  const member = (id: string, role: string, over: Record<string, unknown> = {}) => ({
    id,
    role,
    email: `${id}@x.io`,
    externalId: `${id}@x.io`,
    ...over,
  })

  let api: Record<
    'getById' | 'getMembers' | 'update' | 'updateMembers' | 'inviteGuest' | 'searchGuestCandidates',
    jest.Mock
  >
  let router: { navigate: jest.Mock }
  let projectState: { refresh: jest.Mock }

  function render(projectOver: Record<string, unknown> = {}): ComponentFixture<ProjectSettingsComponent> {
    api = {
      getById: jest.fn().mockReturnValue(of(project(projectOver))),
      getMembers: jest.fn().mockReturnValue(of([member('a', 'ADMIN'), member('b', 'MEMBER')])),
      update: jest.fn().mockImplementation((_id: string, body: { name: string }) => of(project({ name: body.name }))),
      updateMembers: jest.fn().mockReturnValue(of([member('a', 'ADMIN')])),
      inviteGuest: jest.fn().mockReturnValue(of([member('a', 'ADMIN'), member('g', 'MEMBER', { guest: true })])),
      searchGuestCandidates: jest.fn().mockReturnValue(of([])),
    }
    router = { navigate: jest.fn() }
    projectState = { refresh: jest.fn() }
    TestBed.configureTestingModule({
      imports: [ProjectSettingsComponent],
      providers: [
        provideHttpClient(),
        { provide: ProjectApiService, useValue: api },
        { provide: Router, useValue: router },
        { provide: ActivatedRoute, useValue: { snapshot: { params: { projectId: 'p-1' } } } },
        { provide: ProjectStateService, useValue: projectState },
        { provide: NamespaceMemberStateService, useValue: { listMembers: jest.fn().mockReturnValue(of([])) } },
      ],
    })
    const fixture = TestBed.createComponent(ProjectSettingsComponent)
    fixture.detectChanges()
    return fixture
  }

  const host = (fixture: ComponentFixture<ProjectSettingsComponent>) => fixture.nativeElement as HTMLElement
  const component = (fixture: ComponentFixture<ProjectSettingsComponent>) =>
    fixture.componentInstance as unknown as Record<string, any>

  afterEach(() => TestBed.resetTestingModule())

  it('loads the project and its members', () => {
    const fixture = render()

    expect(api.getById).toHaveBeenCalledWith('p-1')
    expect(api.getMembers).toHaveBeenCalledWith('p-1')
    expect(
      component(fixture)
        ['roster']()
        .map((entry: { userId: string }) => entry.userId)
    ).toEqual(['a', 'b'])
    expect(host(fixture).textContent).toContain('Alpha')
  })

  it('says a project hidden from the caller does not exist, and shows nothing else', () => {
    api = undefined as never
    TestBed.configureTestingModule({
      imports: [ProjectSettingsComponent],
      providers: [
        provideHttpClient(),
        {
          provide: ProjectApiService,
          useValue: { getById: () => throwError(() => ({ status: 404 })), getMembers: jest.fn() },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: ActivatedRoute, useValue: { snapshot: { params: { projectId: 'p-x' } } } },
        { provide: ProjectStateService, useValue: { refresh: jest.fn() } },
        { provide: NamespaceMemberStateService, useValue: { listMembers: jest.fn() } },
      ],
    })
    const fixture = TestBed.createComponent(ProjectSettingsComponent)
    fixture.detectChanges()

    expect(host(fixture).textContent).toContain('does not exist, or you cannot see it')
    expect(host(fixture).querySelector('#project-name')).toBeNull()
  })

  describe('read-only for a member who cannot administer', () => {
    it('disables the form, shows no member editor and no guest invitation', () => {
      const fixture = render({ canAdminister: false })

      expect((host(fixture).querySelector('#project-name') as HTMLInputElement).disabled).toBe(true)
      expect((host(fixture).querySelector('#project-visibility') as HTMLSelectElement).disabled).toBe(true)
      expect(host(fixture).querySelector('ds-member-row')).toBeNull()
      expect(host(fixture).querySelector('ds-autocomplete-input')).toBeNull()
      expect(host(fixture).textContent).not.toContain('Invite a guest')
      expect(host(fixture).textContent).toContain('Only an admin of this project can change it')
    })

    it('still lists the members, with their role', () => {
      const fixture = render({ canAdminister: false })

      expect(host(fixture).textContent).toContain('a@x.io')
      expect(host(fixture).textContent).toContain('Admin')
    })

    it('never sends a change', () => {
      const fixture = render({ canAdminister: false })

      component(fixture)['saveDetails']()
      component(fixture)['saveMembers']()
      component(fixture)['inviteGuest']()

      expect(api.update).not.toHaveBeenCalled()
      expect(api.updateMembers).not.toHaveBeenCalled()
      expect(api.inviteGuest).not.toHaveBeenCalled()
    })
  })

  describe('details', () => {
    it('saves a new name and refreshes the project lists', () => {
      const fixture = render()
      component(fixture)['name'].set('Beta')

      component(fixture)['saveDetails']()

      expect(api.update).toHaveBeenCalledWith('p-1', { name: 'Beta', description: 'first' })
      expect(projectState.refresh).toHaveBeenCalled()
    })

    it('refuses a blank name before any request', () => {
      const fixture = render()
      component(fixture)['name'].set('   ')

      component(fixture)['saveDetails']()

      expect(api.update).not.toHaveBeenCalled()
      expect(component(fixture)['detailsError']()).toBe('Enter a name for the project.')
    })

    it('says a name already used in the namespace', () => {
      const fixture = render()
      api.update.mockReturnValue(throwError(() => ({ status: 409 })))
      component(fixture)['name'].set('Taken')

      component(fixture)['saveDetails']()

      expect(component(fixture)['detailsError']()).toBe('This project name is not available in this namespace.')
    })

    it('shows a project that does not say its visibility as public', () => {
      const fixture = render()
      const select = host(fixture).querySelector('#project-visibility') as HTMLSelectElement

      expect(select.value).toBe('PUBLIC')
    })

    it('shows a private project as private', () => {
      const fixture = render({ visibility: 'PRIVATE' })
      const select = host(fixture).querySelector('#project-visibility') as HTMLSelectElement

      expect(select.value).toBe('PRIVATE')
    })

    it('lets an admin switch to private, warns who will stop seeing it, and sends only that change', () => {
      const fixture = render({ visibility: 'PUBLIC' })
      const select = host(fixture).querySelector('#project-visibility') as HTMLSelectElement
      expect(select.disabled).toBe(false)
      expect(host(fixture).querySelector('#project-visibility-note')).toBeNull()

      select.value = 'PRIVATE'
      select.dispatchEvent(new Event('change'))
      fixture.detectChanges()

      expect(host(fixture).querySelector('#project-visibility-note')?.textContent).toContain(
        'Namespace members who are not in this project will no longer see it.'
      )
      component(fixture)['saveDetails']()
      expect(api.update).toHaveBeenCalledWith('p-1', { name: 'Alpha', description: 'first', visibility: 'PRIVATE' })
    })

    it('does not send the visibility when it was not touched', () => {
      const fixture = render({ visibility: 'PRIVATE' })
      component(fixture)['name'].set('Beta')

      component(fixture)['saveDetails']()

      expect(api.update).toHaveBeenCalledWith('p-1', { name: 'Beta', description: 'first' })
    })

    it('shows no warning when a private project is switched back to public', () => {
      const fixture = render({ visibility: 'PRIVATE' })
      const select = host(fixture).querySelector('#project-visibility') as HTMLSelectElement

      select.value = 'PUBLIC'
      select.dispatchEvent(new Event('change'))
      fixture.detectChanges()

      expect(host(fixture).querySelector('#project-visibility-note')).toBeNull()
      component(fixture)['saveDetails']()
      expect(api.update).toHaveBeenCalledWith('p-1', { name: 'Alpha', description: 'first', visibility: 'PUBLIC' })
    })
  })

  describe('members', () => {
    it('sends the delta only: a removed member carries no role', () => {
      const fixture = render()
      component(fixture)['removeMember']('b')

      component(fixture)['saveMembers']()

      expect(api.updateMembers).toHaveBeenCalledWith('p-1', [{ userId: 'b' }])
    })

    it('refuses to leave the project with no admin', () => {
      const fixture = render()
      component(fixture)['setMemberRole']('a', 'MEMBER')

      component(fixture)['saveMembers']()

      expect(api.updateMembers).not.toHaveBeenCalled()
      expect(component(fixture)['membersError']()).toContain('At least one ADMIN')
    })

    it('adds a picked member of the namespace as a MEMBER', () => {
      const fixture = render()

      component(fixture)['onMemberSelected']({ id: 'n', name: 'New', description: 'n@x.io' })
      component(fixture)['saveMembers']()

      expect(api.updateMembers).toHaveBeenCalledWith('p-1', [{ userId: 'n', role: 'MEMBER' }])
    })

    it('never makes a guest an admin', () => {
      const fixture = render()
      api.getMembers.mockReturnValue(of([member('a', 'ADMIN'), member('g', 'MEMBER', { guest: true })]))
      component(fixture)['loadMembers']()

      component(fixture)['setMemberRole']('g', 'ADMIN')

      const guest = component(fixture)
        ['roster']()
        .find((entry: { userId: string }) => entry.userId === 'g')
      expect(guest.role).toBe('MEMBER')
      expect(
        component(fixture)
          ['optionsFor'](guest)
          .map((option: { value: string }) => option.value)
      ).toEqual(['MEMBER'])
    })

    it('shows the server reason when a user outside the namespace is refused (422)', () => {
      const fixture = render()
      api.updateMembers.mockReturnValue(
        throwError(() => ({ status: 422, error: { message: 'x can only be invited as a guest' } }))
      )
      component(fixture)['onMemberSelected']({ id: 'n', name: 'New' })

      component(fixture)['saveMembers']()

      expect(component(fixture)['membersError']()).toBe('x can only be invited as a guest')
    })
  })

  describe('guests', () => {
    it('says what a guest will read, before the invitation', () => {
      const fixture = render()

      expect(host(fixture).textContent).toContain(GUEST_RISK_TEXT)
    })

    it('cannot invite without picking someone and ticking the acknowledgement', () => {
      const fixture = render()
      expect(component(fixture)['canInvite']()).toBe(false)

      component(fixture)['onGuestPicked']({ id: 'g@x.io', name: 'G' })
      expect(component(fixture)['canInvite']()).toBe(false)

      component(fixture)['guestAcknowledged'].set(true)
      expect(component(fixture)['canInvite']()).toBe(true)
    })

    it('does not send an invitation that was not acknowledged', () => {
      const fixture = render()
      component(fixture)['onGuestPicked']({ id: 'g@x.io', name: 'G' })

      component(fixture)['inviteGuest']()

      expect(api.inviteGuest).not.toHaveBeenCalled()
    })

    it('invites by external id with the acknowledgement, then lists the guest and gives the link', () => {
      const fixture = render()
      component(fixture)['onGuestPicked']({ id: 'g@x.io', name: 'Guest G' })
      component(fixture)['guestAcknowledged'].set(true)

      component(fixture)['inviteGuest']()
      fixture.detectChanges()

      expect(api.inviteGuest).toHaveBeenCalledWith('p-1', { externalId: 'g@x.io', acknowledgedRisk: true })
      expect(
        component(fixture)
          ['guests']()
          .map((entry: { userId: string }) => entry.userId)
      ).toEqual(['g'])
      expect(component(fixture)['guestAcknowledged']()).toBe(false)
      expect(host(fixture).textContent).toContain('Guest G was added as a guest')
      expect(host(fixture).textContent).toContain('project=p-1')
    })

    it('shows the server answer when the invitation fails', () => {
      const fixture = render()
      api.inviteGuest.mockReturnValue(throwError(() => ({ status: 422, error: { message: 'Unknown user' } })))
      component(fixture)['onGuestPicked']({ id: 'nobody', name: 'N' })
      component(fixture)['guestAcknowledged'].set(true)

      component(fixture)['inviteGuest']()

      expect(component(fixture)['guestError']()).toBe('Unknown user')
    })

    it('searches candidates of this project on the server', () => {
      const fixture = render()

      component(fixture)['guestDataSource'].search('jo').subscribe()

      expect(api.searchGuestCandidates).toHaveBeenCalledWith('p-1', 'jo')
    })
  })

  it('goes back to the project in the shell', () => {
    const fixture = render()

    component(fixture)['backToProject']()

    expect(router.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-1', project: 'p-1' } })
  })
})
