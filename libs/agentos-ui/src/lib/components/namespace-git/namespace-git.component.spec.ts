import { HttpErrorResponse, provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, convertToParamMap } from '@angular/router'
import {
  AuthSettingDto,
  Configuration,
  NamespaceGit,
  NamespaceGitCheckoutStatusEnum,
} from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { AuthSettingConfigStateService } from '../../services/auth-setting-config-state.service'
import { NamespaceGitComponent } from './namespace-git.component'

describe('NamespaceGitComponent loading and safe updates', () => {
  const url = '/agentos-api/api/namespaces/ns-1/git'
  const configured: NamespaceGit = {
    associated: true,
    repositoryUrl: 'https://forge.example/org/repo.git',
    mainBranch: 'trunk',
    serviceAuthSettingName: 'GITHUB_TOKEN',
    autoWorktreeForRootCases: true,
    setupCommand: 'pnpm install --ignore-scripts',
    checkoutStatus: NamespaceGitCheckoutStatusEnum.READY,
  }
  let http: HttpTestingController
  let fixture: ComponentFixture<NamespaceGitComponent>
  let authSettings: {
    loadNamespaceSettings: jest.Mock
    loadUserSettings: jest.Mock
    loadPlatformSettings: jest.Mock
  }

  const token = (id: string, name: string): AuthSettingDto =>
    ({ id, name, authType: 'BearerTokenAuthSetting' }) as AuthSettingDto

  beforeEach(() => {
    authSettings = {
      loadNamespaceSettings: jest.fn().mockReturnValue(of([token('ns-token', 'GITHUB_TOKEN')])),
      loadUserSettings: jest.fn().mockReturnValue(of([])),
      loadPlatformSettings: jest.fn().mockReturnValue(of([token('platform-token', 'GITHUB_TOKEN')])),
    }
    TestBed.configureTestingModule({
      imports: [NamespaceGitComponent],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Configuration, useValue: new Configuration({ basePath: '/agentos-api' }) },
        { provide: ActivatedRoute, useValue: { snapshot: { paramMap: convertToParamMap({ namespaceId: 'ns-1' }) } } },
        { provide: AuthSettingConfigStateService, useValue: authSettings },
      ],
    })
    http = TestBed.inject(HttpTestingController)
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
  })

  afterEach(() => {
    http.verify()
    fixture?.destroy()
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  function create(): NamespaceGitComponent {
    fixture = TestBed.createComponent(NamespaceGitComponent)
    fixture.detectChanges()
    return fixture.componentInstance
  }

  function enterMinimumFields(component: NamespaceGitComponent): void {
    component.repositoryUrl.set('https://forge.example/org/new.git')
    component.serviceAuthSettingName.set('GITHUB_TOKEN')
    fixture.detectChanges()
  }

  it('cannot save before the initial association response even if fields are populated', () => {
    const component = create()
    enterMinimumFields(component)
    expect(component.canSave()).toBe(false)
    component.save()
    http.expectNone((request) => request.method === 'PUT')
    http.expectOne(url).flush({ associated: false, autoWorktreeForRootCases: false })
  })

  it.each([403, 500])('blocks saves after GET %s, then retries and preserves loaded automation/setup', (status) => {
    const component = create()
    http.expectOne(url).flush({ message: 'Could not read repository settings' }, { status, statusText: 'Load error' })
    enterMinimumFields(component)

    expect(component.canSave()).toBe(false)
    expect(fixture.nativeElement.querySelector('#git-save').disabled).toBe(true)
    expect(fixture.nativeElement.querySelector('fieldset').disabled).toBe(true)
    expect(fixture.nativeElement.textContent).toContain('Could not read repository settings')
    component.save()
    http.expectNone((request) => request.method === 'PUT')

    fixture.nativeElement.querySelector('#git-retry').click()
    expect(component.isLoading()).toBe(true)
    expect(component.canSave()).toBe(false)
    http.expectOne(url).flush(configured)
    fixture.detectChanges()
    expect(component.autoWorktree()).toBe(true)
    expect(component.setupCommand()).toBe(configured.setupCommand)
    expect(fixture.nativeElement.querySelector('#git-retry')).toBeNull()
    component.repositoryUrl.set('https://forge.example/org/corrected.git')
    component.save()
    const save = http.expectOne(url)
    expect(save.request.method).toBe('PUT')
    expect(save.request.body).toEqual({
      repositoryUrl: 'https://forge.example/org/corrected.git',
      mainBranch: 'trunk',
      serviceAuthSettingName: 'GITHUB_TOKEN',
      autoWorktreeForRootCases: true,
      setupCommand: 'pnpm install --ignore-scripts',
    })
    save.flush({ ...configured, repositoryUrl: save.request.body.repositoryUrl })
  })

  it('keeps an incomplete existing association distinct from a new configuration', () => {
    const component = create()
    http.expectOne(url).flush({
      associated: true,
      checkoutStatus: 'FAILED',
      checkoutFailureReason: 'The stored repository configuration needs repair',
      autoWorktreeForRootCases: false,
    })
    enterMinimumFields(component)

    expect(component.isAssociated()).toBe(true)
    expect(component.associationLoaded()).toBe(false)
    expect(component.canSave()).toBe(false)
    expect(fixture.nativeElement.textContent).toContain('The stored repository configuration needs repair')
    expect(fixture.nativeElement.querySelector('#git-save').textContent.trim()).toBe('Update')
    expect(fixture.nativeElement.querySelector('#git-remove').disabled).toBe(true)
    component.save()
    http.expectNone((request) => request.method === 'PUT')
    expect(fixture.nativeElement.querySelector('#git-retry')).not.toBeNull()
  })

  it('does not replace previously loaded setup or automation when a reload returns incomplete data', () => {
    const component = create()
    http.expectOne(url).flush(configured)
    component.retryLoad()
    http.expectOne(url).flush({ associated: true, autoWorktreeForRootCases: false, checkoutStatus: 'FAILED' })
    fixture.detectChanges()

    expect(component.autoWorktree()).toBe(true)
    expect(component.setupCommand()).toBe(configured.setupCommand)
    expect(component.repositoryUrl()).toBe(configured.repositoryUrl)
    expect(component.canSave()).toBe(false)
  })

  it('allows a new association only after an explicit successful not-associated response', () => {
    const component = create()
    http.expectOne(url).flush({ associated: false, autoWorktreeForRootCases: false })
    enterMinimumFields(component)
    expect(component.canSave()).toBe(true)
    component.save()
    const save = http.expectOne(url)
    expect(save.request.body.autoWorktreeForRootCases).toBe(false)
    expect(save.request.body.setupCommand).toBeUndefined()
    save.flush({ ...configured, autoWorktreeForRootCases: false })
  })

  it('exposes an auth-settings load failure as retryable instead of enabling an incomplete form', () => {
    authSettings.loadNamespaceSettings.mockReturnValue(
      throwError(() => new HttpErrorResponse({ status: 500, error: { message: 'Auth settings unavailable' } }))
    )
    const component = create()
    expect(http.expectOne(url).cancelled).toBe(true)
    enterMinimumFields(component)
    expect(component.isLoading()).toBe(false)
    expect(component.canSave()).toBe(false)
    expect(fixture.nativeElement.textContent).toContain('Auth settings unavailable')
    expect(fixture.nativeElement.querySelector('#git-retry')).not.toBeNull()
  })

  it('lists each name once, labelled with the layers defining it, and drops kinds that cannot authenticate HTTPS', () => {
    authSettings.loadUserSettings.mockImplementation((scope: string) =>
      of(scope === 'global' ? [token('mine-token', 'MY_TOKEN')] : [])
    )
    authSettings.loadNamespaceSettings.mockReturnValue(
      of([
        token('ns-token', 'GITHUB_TOKEN'),
        { id: 'oauth', name: 'OAUTH_APP', authType: 'OAuthRegisteredAuthSetting' } as AuthSettingDto,
      ])
    )
    const component = create()
    http.expectOne(url).flush({ associated: false, autoWorktreeForRootCases: false })

    expect(component.authSettingOptions().map((option) => option.label)).toEqual([
      'GITHUB_TOKEN (namespace, platform)',
      'MY_TOKEN (mine)',
    ])
  })

  it('survives a failing personal or platform layer', () => {
    authSettings.loadUserSettings.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))
    authSettings.loadPlatformSettings.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))
    const component = create()
    http.expectOne(url).flush({ associated: false, autoWorktreeForRootCases: false })

    expect(component.isLoading()).toBe(false)
    expect(component.authSettingOptions().map((option) => option.label)).toEqual(['GITHUB_TOKEN (namespace)'])
  })

  it('preselects the name of a legacy association saved by id, and saves it by name without the id', () => {
    const component = create()
    http.expectOne(url).flush({ ...configured, serviceAuthSettingName: undefined, serviceAuthSettingId: 'ns-token' })
    fixture.detectChanges()

    expect(component.serviceAuthSettingName()).toBe('GITHUB_TOKEN')
    expect(component.legacyReferenceUnresolved()).toBe(false)
    component.save()
    const save = http.expectOne(url)
    expect(save.request.method).toBe('PUT')
    expect(save.request.body.serviceAuthSettingName).toBe('GITHUB_TOKEN')
    expect(save.request.body.serviceAuthSettingId).toBeUndefined()
    save.flush(configured)
  })

  it('asks for a new choice when a legacy id is not defined by any visible layer', () => {
    const component = create()
    http.expectOne(url).flush({ ...configured, serviceAuthSettingName: undefined, serviceAuthSettingId: 'unknown-id' })
    fixture.detectChanges()

    expect(component.serviceAuthSettingName()).toBe('')
    expect(component.legacyReferenceUnresolved()).toBe(true)
    expect(component.canSave()).toBe(false)
    expect(fixture.nativeElement.textContent).toContain('not visible here')
  })

  it('keeps a saved name that no visible layer defines selectable, marked not found', () => {
    authSettings.loadNamespaceSettings.mockReturnValue(of([]))
    authSettings.loadPlatformSettings.mockReturnValue(of([]))
    const component = create()
    http.expectOne(url).flush(configured)

    expect(component.authSettingOptions().map((option) => option.label)).toEqual(['GITHUB_TOKEN (not found)'])
  })

  it('warns when the selected name is defined only in personal layers', () => {
    authSettings.loadNamespaceSettings.mockReturnValue(of([]))
    authSettings.loadPlatformSettings.mockReturnValue(of([]))
    authSettings.loadUserSettings.mockReturnValue(of([token('mine-token', 'GITHUB_TOKEN')]))
    const component = create()
    http.expectOne(url).flush(configured)
    fixture.detectChanges()

    expect(component.selectedNameIsPersonalOnly()).toBe(true)
    expect(fixture.nativeElement.textContent).toContain('Defined only in your personal settings')
  })

  it('does not warn when the name is also defined in a shared layer', () => {
    const component = create()
    http.expectOne(url).flush(configured)

    expect(component.selectedNameIsPersonalOnly()).toBe(false)
  })

  describe('Git root and worktrees folder', () => {
    const located: NamespaceGit = {
      ...configured,
      gitRootPath: '{{NAMESPACE_CONFIG_PATH}}/..',
      resolvedGitRootPath: '/srv/repos/project',
      worktreesPath: '/srv/worktrees',
      resolvedWorktreesPath: '/srv/worktrees',
    }

    it('loads both paths from GET, shows what they resolve to and sends them in PUT', async () => {
      const component = create()
      http.expectOne(url).flush(located)
      fixture.detectChanges()
      // NgModel writes the control value in a resolved promise.
      await fixture.whenStable()

      expect(component.gitRootPath()).toBe('{{NAMESPACE_CONFIG_PATH}}/..')
      expect(component.worktreesPath()).toBe('/srv/worktrees')
      expect(fixture.nativeElement.querySelector('#git-root-path').value).toBe('{{NAMESPACE_CONFIG_PATH}}/..')
      expect(fixture.nativeElement.querySelector('#git-root-resolved').textContent).toContain('/srv/repos/project')
      expect(fixture.nativeElement.querySelector('#git-worktrees-resolved').textContent).toContain('Resolves to')

      component.gitRootPath.set('  /srv/other  ')
      component.worktreesPath.set(' /srv/other-wt ')
      component.save()
      const save = http.expectOne(url)
      expect(save.request.method).toBe('PUT')
      expect(save.request.body.gitRootPath).toBe('/srv/other')
      expect(save.request.body.worktreesPath).toBe('/srv/other-wt')
      save.flush(located)
    })

    it('keeps the resolved paths visible while a field is edited, labelled as the saved state', () => {
      const component = create()
      http.expectOne(url).flush(located)
      fixture.detectChanges()
      const rootText = () => fixture.nativeElement.querySelector('#git-root-resolved').textContent.replace(/\s+/g, ' ')
      const worktreesText = () =>
        fixture.nativeElement.querySelector('#git-worktrees-resolved').textContent.replace(/\s+/g, ' ')

      expect(rootText()).toContain('Resolves to: /srv/repos/project')
      expect(rootText()).not.toContain('(saved)')

      component.gitRootPath.set('/somewhere/else')
      fixture.detectChanges()
      expect(rootText()).toContain('Currently resolves to: /srv/repos/project (saved)')
      // The default worktrees folder derives from the root, but a saved expression is shown as such.
      expect(worktreesText()).toContain('Currently resolves to: /srv/worktrees (saved)')

      component.gitRootPath.set(located.gitRootPath as string)
      component.worktreesPath.set('/srv/new-worktrees')
      fixture.detectChanges()
      expect(rootText()).toContain('Resolves to: /srv/repos/project')
      expect(rootText()).not.toContain('(saved)')
      expect(worktreesText()).toContain('Currently resolves to: /srv/worktrees (saved)')
    })

    it('labels the default worktrees folder as saved once the field is edited', () => {
      const component = create()
      http.expectOne(url).flush({
        ...located,
        worktreesPath: undefined,
        resolvedWorktreesPath: '/srv/repos/project-worktrees',
      })
      component.worktreesPath.set('/srv/custom')
      fixture.detectChanges()

      const text = fixture.nativeElement.querySelector('#git-worktrees-resolved').textContent.replace(/\s+/g, ' ')
      expect(text).toContain('Currently using the default: /srv/repos/project-worktrees (saved)')
    })

    it('refreshes the resolved paths from the PUT response after a save', () => {
      const component = create()
      http.expectOne(url).flush(located)
      component.gitRootPath.set('/srv/other')
      component.save()
      http.expectOne(url).flush({ ...located, gitRootPath: '/srv/other', resolvedGitRootPath: '/srv/other' })
      fixture.detectChanges()

      const text = fixture.nativeElement.querySelector('#git-root-resolved').textContent.replace(/\s+/g, ' ')
      expect(text).toContain('Resolves to: /srv/other')
      expect(text).not.toContain('(saved)')
    })

    it('shows the resolved worktrees folder as the default in use when the field is empty', () => {
      const component = create()
      http.expectOne(url).flush({
        ...located,
        worktreesPath: undefined,
        resolvedWorktreesPath: '/srv/repos/project-worktrees',
      })
      fixture.detectChanges()

      expect(component.worktreesPath()).toBe('')
      const text = fixture.nativeElement.querySelector('#git-worktrees-resolved').textContent
      expect(text).toContain('Default in use')
      expect(text).toContain('/srv/repos/project-worktrees')
    })

    it('omits empty values from PUT and shows no resolved path', () => {
      const component = create()
      http.expectOne(url).flush({ associated: false, autoWorktreeForRootCases: false })
      component.gitRootPath.set('   ')
      component.worktreesPath.set('')
      enterMinimumFields(component)

      expect(fixture.nativeElement.querySelector('#git-root-resolved')).toBeNull()
      expect(fixture.nativeElement.querySelector('#git-worktrees-resolved')).toBeNull()
      component.save()
      const save = http.expectOne(url)
      expect(save.request.body.gitRootPath).toBeUndefined()
      expect(save.request.body.worktreesPath).toBeUndefined()
      save.flush(configured)
    })

    it('warns that no conversation gets a worktree when automation is on without a Git root', () => {
      const component = create()
      http.expectOne(url).flush({ ...configured, autoWorktreeForRootCases: true })
      fixture.detectChanges()

      expect(component.worktreeWithoutGitRoot()).toBe(true)
      expect(fixture.nativeElement.querySelector('#git-root-warning').textContent).toContain(
        'No conversation will get a worktree'
      )

      component.gitRootPath.set('/srv/repos/project')
      fixture.detectChanges()
      expect(fixture.nativeElement.querySelector('#git-root-warning')).toBeNull()
    })

    it('does not warn when automation is off', () => {
      const component = create()
      http.expectOne(url).flush({ ...configured, autoWorktreeForRootCases: false })
      fixture.detectChanges()

      expect(component.worktreeWithoutGitRoot()).toBe(false)
      expect(fixture.nativeElement.querySelector('#git-root-warning')).toBeNull()
    })

    it('shows the server validation message of a rejected path', () => {
      const component = create()
      http.expectOne(url).flush(located)
      component.gitRootPath.set('relative/path')
      component.save()
      http
        .expectOne(url)
        .flush({ message: 'The Git root must be an absolute path' }, { status: 400, statusText: 'Bad Request' })
      fixture.detectChanges()

      expect(component.errorMessage()).toBe('The Git root must be an absolute path')
      expect(fixture.nativeElement.textContent).toContain('The Git root must be an absolute path')
      expect(component.isSaving()).toBe(false)
    })
  })
})
