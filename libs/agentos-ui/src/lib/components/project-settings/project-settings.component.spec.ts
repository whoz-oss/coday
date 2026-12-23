import { provideHttpClient } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { NamespaceControllerService, ProjectApiService } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { ProjectStateService } from '../../services/project-state.service'
import { ProjectSettingsComponent } from './project-settings.component'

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
  let api: Record<'getById' | 'update', jest.Mock>
  let router: { navigate: jest.Mock }
  let projectState: { refresh: jest.Mock }

  function render(
    projectOver: Record<string, unknown> = {},
    namespaces: unknown = of([{ id: 'ns-1', name: 'Acme', personal: false, favorite: false, role: 'MEMBER' }])
  ): ComponentFixture<ProjectSettingsComponent> {
    api = {
      getById: jest.fn().mockReturnValue(of(project(projectOver))),
      update: jest.fn().mockImplementation((_id: string, body: { name: string }) => of(project({ name: body.name }))),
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
        { provide: NamespaceControllerService, useValue: { listAllNamespace: () => namespaces } },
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

  it('loads the project', () => {
    const fixture = render()

    expect(api.getById).toHaveBeenCalledWith('p-1')
    expect(host(fixture).textContent).toContain('Alpha')
  })

  it('has the details only: no members fieldset and no guest invitation, and points to the project page', () => {
    const fixture = render()

    expect(host(fixture).querySelector('ds-member-row')).toBeNull()
    expect(host(fixture).querySelector('ds-autocomplete-input')).toBeNull()
    expect(host(fixture).querySelector('#project-guest-risk')).toBeNull()
    expect(host(fixture).textContent).not.toContain('Invite a guest')
    expect(host(fixture).textContent).not.toContain('Save members')
    expect(host(fixture).textContent).toContain('Members are managed from the project page (Participants).')
  })

  it('says a project hidden from the caller does not exist, and shows nothing else', () => {
    api = undefined as never
    TestBed.configureTestingModule({
      imports: [ProjectSettingsComponent],
      providers: [
        provideHttpClient(),
        {
          provide: ProjectApiService,
          useValue: { getById: () => throwError(() => ({ status: 404 })) },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: ActivatedRoute, useValue: { snapshot: { params: { projectId: 'p-x' } } } },
        { provide: ProjectStateService, useValue: { refresh: jest.fn() } },
        { provide: NamespaceControllerService, useValue: { listAllNamespace: () => of([]) } },
      ],
    })
    const fixture = TestBed.createComponent(ProjectSettingsComponent)
    fixture.detectChanges()

    expect(host(fixture).textContent).toContain('does not exist, or you cannot see it')
    expect(host(fixture).querySelector('#project-name')).toBeNull()
  })

  describe('read-only for a member who cannot administer', () => {
    it('disables the form and says only an admin can change it', () => {
      const fixture = render({ canAdminister: false })

      expect((host(fixture).querySelector('#project-name') as HTMLInputElement).disabled).toBe(true)
      expect((host(fixture).querySelector('#project-visibility') as HTMLInputElement).disabled).toBe(true)
      expect(host(fixture).textContent).toContain('Only an admin of this project can change it.')
    })

    it('never sends a change', () => {
      const fixture = render({ canAdminister: false })

      component(fixture)['saveDetails']()

      expect(api.update).not.toHaveBeenCalled()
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

    it('shows a project that does not say its visibility as public: the Private toggle is off', () => {
      const fixture = render()
      const toggle = host(fixture).querySelector('#project-visibility') as HTMLInputElement

      expect(toggle.getAttribute('role')).toBe('switch')
      expect(toggle.checked).toBe(false)
      expect(host(fixture).querySelector('select')).toBeNull()
    })

    it('shows a private project as private: the Private toggle is on', () => {
      const fixture = render({ visibility: 'PRIVATE' })
      const toggle = host(fixture).querySelector('#project-visibility') as HTMLInputElement

      expect(toggle.checked).toBe(true)
    })

    it('names the namespace in the visibility hint', () => {
      const fixture = render()

      expect(host(fixture).querySelector('#project-visibility-hint')?.textContent).toContain('Acme')
    })

    it('says "this namespace" when the namespaces cannot be listed', () => {
      const fixture = render(
        {},
        throwError(() => ({ status: 403 }))
      )

      expect(host(fixture).querySelector('#project-visibility-hint')?.textContent).toContain('this namespace')
    })

    it('lets an admin switch to private, warns who will stop seeing it, and sends only that change', () => {
      const fixture = render({ visibility: 'PUBLIC' })
      const toggle = host(fixture).querySelector('#project-visibility') as HTMLInputElement
      expect(toggle.disabled).toBe(false)
      expect(host(fixture).querySelector('#project-visibility-note')).toBeNull()

      toggle.click()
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
      const toggle = host(fixture).querySelector('#project-visibility') as HTMLInputElement

      toggle.click()
      fixture.detectChanges()

      expect(host(fixture).querySelector('#project-visibility-note')).toBeNull()
      component(fixture)['saveDetails']()
      expect(api.update).toHaveBeenCalledWith('p-1', { name: 'Alpha', description: 'first', visibility: 'PUBLIC' })
    })
  })

  it('goes back to the project in the shell', () => {
    const fixture = render()

    component(fixture)['backToProject']()

    expect(router.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-1', project: 'p-1' } })
  })
})
