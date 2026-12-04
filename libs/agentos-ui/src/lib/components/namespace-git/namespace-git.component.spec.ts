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
})
