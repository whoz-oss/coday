import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router, convertToParamMap } from '@angular/router'
import {
  AuthSettingControllerService,
  IntegrationTypeControllerService,
  MemberItemRoleEnum,
} from '@whoz-oss/agentos-api-client'
import { NEVER, Observable, of, throwError } from 'rxjs'
import { IntegrationConfigStateService } from '../../services/integration-config-state.service'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { UserStateService } from '../../services/user-state.service'
import { IntegrationFormComponent } from './integration-form.component'
import { ConfigFilesService } from '../../services/config-files.service'

const authSettings = [
  { name: 'Company Jira', namespaceId: null, userId: null },
  { name: 'Namespace Jira', namespaceId: 'ns-1', userId: null },
  { name: 'Personal namespace Jira', namespaceId: 'ns-1', userId: 'user-1' },
  { name: 'Personal Jira', namespaceId: null, userId: 'user-1' },
  // Same name defined at several layers: offered once, labelled with every layer.
  { name: 'shared', namespaceId: null, userId: null },
  { name: 'shared', namespaceId: 'ns-1', userId: null },
  { name: 'github', namespaceId: null, userId: 'user-1' },
]

// Queries sent to `listAuthSetting(namespaceId, userId)`, by layer.
const PLATFORM = ['none']
const NAMESPACE = ['ns-1']
const USER_ON_NS = ['ns-1', 'me']
const USER_GLOBAL = ['none', 'me']

interface Case {
  scope: string
  /** Raw config of the integration being edited (its own layer decides namespaceId / userId). */
  owner: { namespaceId: string | null; userId: string | null }
  expectedQueries: string[][]
  expectedOptions: string[]
}

const cases: Case[] = [
  {
    scope: 'platform',
    owner: { namespaceId: null, userId: null },
    expectedQueries: [PLATFORM, USER_GLOBAL],
    expectedOptions: ['Company Jira (platform)', 'github (mine)', 'Personal Jira (mine)', 'shared (platform)'],
  },
  {
    scope: 'namespace',
    owner: { namespaceId: 'ns-1', userId: null },
    expectedQueries: [PLATFORM, NAMESPACE, USER_ON_NS, USER_GLOBAL],
    expectedOptions: [
      'Company Jira (platform)',
      'github (mine)',
      'Namespace Jira (namespace)',
      'Personal Jira (mine)',
      'Personal namespace Jira (mine)',
      'shared (namespace, platform)',
    ],
  },
  {
    scope: 'userOnNs',
    owner: { namespaceId: 'ns-1', userId: 'user-1' },
    expectedQueries: [PLATFORM, NAMESPACE, USER_ON_NS, USER_GLOBAL],
    expectedOptions: [
      'Company Jira (platform)',
      'github (mine)',
      'Namespace Jira (namespace)',
      'Personal Jira (mine)',
      'Personal namespace Jira (mine)',
      'shared (namespace, platform)',
    ],
  },
  {
    scope: 'userGlobal',
    owner: { namespaceId: null, userId: 'user-1' },
    expectedQueries: [PLATFORM, USER_GLOBAL],
    expectedOptions: ['Company Jira (platform)', 'github (mine)', 'Personal Jira (mine)', 'shared (platform)'],
  },
]

function setup(
  { scope, owner }: Pick<Case, 'scope' | 'owner'>,
  mode: 'create' | 'edit',
  savedAuthSettingName: string | null = null,
  failingQuery?: string[]
) {
  // Keep the real AuthSettingConfigStateService: this checks the full frontend path
  // from the rendered form through the facade to the HTTP client's query arguments.
  const listAuthSetting = jest.fn((namespaceId?: string, userId?: string) => {
    if (failingQuery && failingQuery[0] === namespaceId && failingQuery[1] === userId) {
      return throwError(() => new Error('boom'))
    }
    return of(
      authSettings.filter(
        (candidate) =>
          candidate.namespaceId === (namespaceId === 'none' ? null : namespaceId) &&
          candidate.userId === (userId === 'me' ? 'user-1' : null)
      )
    )
  })
  TestBed.configureTestingModule({
    imports: [IntegrationFormComponent],
    providers: [
      {
        provide: ActivatedRoute,
        useValue: {
          snapshot: {
            params: scope === 'platform' ? {} : { namespaceId: 'ns-1' },
            paramMap: convertToParamMap(mode === 'edit' ? { integrationId: 'integration-1' } : {}),
            queryParamMap: convertToParamMap({ scope }),
          },
        },
      },
      { provide: Router, useValue: { navigate: jest.fn() } },
      {
        provide: IntegrationConfigStateService,
        useValue: {
          setNamespace: jest.fn(),
          getById: jest.fn().mockReturnValue(
            of({
              id: 'integration-1',
              name: 'Jira',
              integrationType: 'MCP_HTTP',
              authSettingName: savedAuthSettingName,
              ...owner,
            })
          ),
        },
      },
      { provide: IntegrationTypeControllerService, useValue: { listTypesIntegrationType: () => of([]) } },
      { provide: AuthSettingControllerService, useValue: { listAuthSetting } },
      { provide: UserStateService, useValue: { currentUser: () => ({ id: 'user-1' }) } },
      { provide: NamespaceRoleStateService, useValue: { isAdminOfNamespace$: () => of(true) } },
      { provide: ConfigFilesService, useValue: { list: () => of([]) } },
    ],
  })
  const fixture = TestBed.createComponent(IntegrationFormComponent)
  fixture.detectChanges()
  const select: HTMLSelectElement = fixture.nativeElement.querySelector('#integration-auth-setting')
  const optionTexts = () => Array.from(select.options, (option) => option.textContent?.trim())
  return { fixture, select, listAuthSetting, optionTexts }
}

describe.each(cases)('IntegrationFormComponent $scope authentication', (testCase) => {
  it.each(['create', 'edit'] as const)(
    'offers every auth setting name that can resolve for this scope in %s mode',
    (mode) => {
      const { listAuthSetting, optionTexts } = setup(testCase, mode)

      expect(optionTexts()).toEqual(['None', ...testCase.expectedOptions])
      expect(listAuthSetting).toHaveBeenCalledTimes(testCase.expectedQueries.length)
      for (const query of testCase.expectedQueries) {
        expect(listAuthSetting).toHaveBeenCalledWith(...query)
      }
    }
  )

  it('keeps the saved name selected in edit mode, the option value being the bare name', () => {
    const { select } = setup(testCase, 'edit', 'github')

    expect(select.value).toBe('github')
  })

  it('still shows a saved name that no visible layer defines, so saving does not drop it', () => {
    const { fixture, select, optionTexts } = setup(testCase, 'edit', 'ghost')
    fixture.detectChanges()

    expect(optionTexts()).toContain('ghost (not found)')
    expect(select.value).toBe('ghost')
  })

  it('does not blank the other layers when one layer fails to load', () => {
    const { optionTexts } = setup(testCase, 'create', null, USER_GLOBAL)

    expect(optionTexts()).toContain('Company Jira (platform)')
    expect(optionTexts()).not.toContain('github (mine)')
  })
})

describe('IntegrationFormComponent name', () => {
  type NameControl = { setValue: (v: string) => void; invalid: boolean; hasError: (e: string) => boolean }
  const nameControlOf = (component: unknown) => (component as { nameControl: NameControl }).nameControl

  it.each(['github', 'Atlassian Jira', 'OPENAI-BIG', 'Jira'])('refuses %s in create mode', (name) => {
    const { fixture } = setup(cases[1]!, 'create')
    const control = nameControlOf(fixture.componentInstance)

    control.setValue(name)

    expect(control.invalid).toBe(true)
    expect(control.hasError('screamingCaseName')).toBe(true)
  })

  it.each(['GITHUB', 'ATLASSIAN_JIRA'])('accepts %s in create mode', (name) => {
    const { fixture } = setup(cases[1]!, 'create')
    const control = nameControlOf(fixture.componentInstance)

    control.setValue(name)

    expect(control.invalid).toBe(false)
  })

  it('keeps a loaded legacy name valid in edit mode, but not another invalid one', () => {
    const { fixture } = setup(cases[1]!, 'edit')
    const control = nameControlOf(fixture.componentInstance)

    // The fixture integration is stored as `Jira`.
    expect(control.invalid).toBe(false)

    control.setValue('Jira2')
    expect(control.hasError('screamingCaseName')).toBe(true)
  })

  it('shows the rule as a hint, and the error once the field is dirty', () => {
    const { fixture } = setup(cases[1]!, 'create')
    const root = fixture.nativeElement as HTMLElement
    expect(root.textContent).toContain('SCREAMING_UPPER_CASE: uppercase letters and digits')
    expect(root.textContent).not.toContain('The name must be SCREAMING_UPPER_CASE')

    const input = root.querySelector<HTMLInputElement>('input#integration-name')!
    input.value = 'my jira'
    input.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    expect(root.textContent).toContain('The name must be SCREAMING_UPPER_CASE')
  })
})

describe('IntegrationFormComponent authentication hint', () => {
  it('explains that the name is resolved at run time, the most specific layer winning', () => {
    const { fixture } = setup(cases[1]!, 'create')

    expect(fixture.nativeElement.textContent).toContain('resolved at run time')
    expect(fixture.nativeElement.textContent).toContain('user on this namespace > namespace > user > platform')
  })
})

/**
 * Scope radios of the create form: only the scopes the caller may create are rendered (a `[disabled]` binding on a
 * radio that has a `[formControl]` is ignored by Angular), and the submitted scope is always one of them.
 */
describe('IntegrationFormComponent (scope options)', () => {
  type Persona = { role: MemberItemRoleEnum | null; superAdmin?: boolean }
  const MEMBER: Persona = { role: MemberItemRoleEnum.MEMBER }
  const MAINTAINER: Persona = { role: MemberItemRoleEnum.MAINTAINER }
  const ADMIN: Persona = { role: MemberItemRoleEnum.ADMIN }
  const SUPER_ADMIN: Persona = { role: null, superAdmin: true }

  const PLATFORM = 'Configuration plateforme'
  const NAMESPACE = 'Configuration du namespace'
  const USER_ON_NS = 'Pour moi sur ce namespace'
  const USER_GLOBAL = 'Pour moi globalement'

  const personas: Array<[string, Persona, string[]]> = [
    ['a Member', MEMBER, [USER_ON_NS, USER_GLOBAL]],
    ['a Maintainer', MAINTAINER, [USER_ON_NS, USER_GLOBAL]],
    ['an Admin', ADMIN, [NAMESPACE, USER_ON_NS, USER_GLOBAL]],
    ['a Super Admin', SUPER_ADMIN, [NAMESPACE, USER_ON_NS, USER_GLOBAL]],
  ]

  let state: { create: jest.Mock; update: jest.Mock; getById: jest.Mock; setNamespace: jest.Mock }

  function render(opts: {
    persona?: Persona
    namespaceId?: string | null
    query?: Record<string, string>
    integrationId?: string
    roleLookup?: Observable<boolean>
  }) {
    const persona = opts.persona ?? MEMBER
    const namespaceId = opts.namespaceId === undefined ? 'ns-1' : opts.namespaceId
    state = {
      create: jest.fn().mockReturnValue(of({})),
      update: jest.fn().mockReturnValue(of({})),
      getById: jest
        .fn()
        .mockReturnValue(of({ id: 'integration-1', name: 'JIRA', integrationType: 'MCP_HTTP', namespaceId: 'ns-1' })),
      setNamespace: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [IntegrationFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: namespaceId ? { namespaceId } : {},
              paramMap: convertToParamMap(opts.integrationId ? { integrationId: opts.integrationId } : {}),
              queryParamMap: convertToParamMap(opts.query ?? {}),
            },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: IntegrationConfigStateService, useValue: state },
        { provide: IntegrationTypeControllerService, useValue: { listTypesIntegrationType: () => of([]) } },
        { provide: AuthSettingControllerService, useValue: { listAuthSetting: () => of([]) } },
        { provide: UserStateService, useValue: { currentUser: () => ({ id: 'user-1' }) } },
        {
          provide: NamespaceRoleStateService,
          useValue: {
            isAdminOfNamespace$: () =>
              opts.roleLookup ?? of(persona.superAdmin === true || persona.role === MemberItemRoleEnum.ADMIN),
          },
        },
        { provide: ConfigFilesService, useValue: { list: () => of([]) } },
      ],
    })
    const fixture = TestBed.createComponent(IntegrationFormComponent)
    fixture.detectChanges()
    return { fixture, root: fixture.nativeElement as HTMLElement }
  }

  const radioLabels = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('label:has(input[type="radio"])')).map((l) => l.textContent?.trim())

  function submitNamed(fixture: ComponentFixture<IntegrationFormComponent>) {
    const c = fixture.componentInstance as unknown as {
      nameControl: { setValue: (v: string) => void }
      typeControl: { setValue: (v: string) => void }
      submit: () => void
    }
    c.nameControl.setValue('JIRA')
    c.typeControl.setValue('MCP_HTTP')
    c.submit()
  }

  describe('on a namespace page', () => {
    it.each(personas)('renders exactly the creatable scopes for %s, never platform', (_who, persona, expected) => {
      const labels = radioLabels(render({ persona }).root)

      expect(labels).toEqual(expected)
      expect(labels).not.toContain(PLATFORM)
    })

    it('does not show the namespace scope while the role lookup is pending', () => {
      expect(radioLabels(render({ roleLookup: NEVER }).root)).toEqual([USER_ON_NS, USER_GLOBAL])
    })

    it.each(personas.filter(([, p]) => p === MEMBER || p === MAINTAINER))(
      'moves %s off a forged ?scope=namespace or ?scope=platform and never submits it',
      (_who, persona) => {
        for (const scope of ['namespace', 'platform']) {
          TestBed.resetTestingModule()
          const { fixture } = render({ persona, query: { scope } })
          fixture.detectChanges()

          submitNamed(fixture)

          expect(state.create).toHaveBeenCalledTimes(1)
          expect(state.create.mock.calls[0][1]).toBe('userOnNs')
        }
      }
    )

    it.each([ADMIN, SUPER_ADMIN])('moves an admin off a forged ?scope=platform, which is not offered', (persona) => {
      const { fixture } = render({ persona, query: { scope: 'platform' } })
      fixture.detectChanges()

      submitNamed(fixture)

      expect(state.create.mock.calls[0][1]).toBe('userOnNs')
    })

    it('keeps an Admin on ?scope=namespace', () => {
      const { fixture } = render({ persona: ADMIN, query: { scope: 'namespace' } })
      fixture.detectChanges()

      submitNamed(fixture)

      expect(state.create.mock.calls[0][1]).toBe('namespace')
    })

    it('keeps a personal ?scope=userGlobal for a Member', () => {
      const { fixture } = render({ persona: MEMBER, query: { scope: 'userGlobal' } })
      fixture.detectChanges()

      submitNamed(fixture)

      expect(state.create.mock.calls[0][1]).toBe('userGlobal')
    })
  })

  describe('in platform mode (/admin)', () => {
    it('renders the platform scope only, locked, and submits it', () => {
      const { fixture, root } = render({ namespaceId: null, persona: SUPER_ADMIN })
      const radios = Array.from(root.querySelectorAll<HTMLInputElement>('input[type="radio"]'))

      expect(radioLabels(root)).toEqual([PLATFORM])
      expect(radios.every((r) => r.disabled)).toBe(true)
      submitNamed(fixture)
      expect(state.create).toHaveBeenCalledWith(expect.anything(), 'platform', null)
    })
  })

  describe('in edit mode', () => {
    it.each(personas)('is unchanged for %s: every scope is listed, locked, the loaded one is kept', (_who, persona) => {
      const { fixture, root } = render({ persona, integrationId: 'integration-1' })
      const radios = Array.from(root.querySelectorAll<HTMLInputElement>('input[type="radio"]'))

      expect(radioLabels(root)).toEqual([PLATFORM, NAMESPACE, USER_ON_NS, USER_GLOBAL])
      expect(radios.every((r) => r.disabled)).toBe(true)
      expect((fixture.componentInstance as unknown as { scopeControl: { value: string } }).scopeControl.value).toBe(
        'namespace'
      )
    })
  })
})
