import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { AuthSettingDto, MemberItemRoleEnum, OAuthDiscoverableAuthSetting } from '@whoz-oss/agentos-api-client'
import { NEVER, Observable, of } from 'rxjs'
import { AuthSettingConfigStateService } from '../../services/auth-setting-config-state.service'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { AuthSettingFormComponent } from './auth-setting-form.component'

/**
 * Credential payload rules of the form on submit:
 * - edit mode: a value unchanged from the loaded one (masked sentinel included) is left out, so the backend
 *   keeps it; a changed value is sent, and an emptied field is sent as `''`, which clears it on the backend;
 * - create mode: an empty field is left out.
 *
 * The component class is driven directly (ngOnInit / submit) through an `internals()` cast.
 */
describe('AuthSettingFormComponent (credential payload)', () => {
  let state: { getById: jest.Mock; create: jest.Mock; update: jest.Mock; setNamespace: jest.Mock }
  let router: { navigate: jest.Mock }
  let authSettingId: string | null
  let component: AuthSettingFormComponent

  const internals = () =>
    component as unknown as {
      nameControl: { setValue: (v: string) => void }
      authTypeControl: { setValue: (v: string) => void }
      scopesControl: { setValue: (v: string) => void }
      clientSecretControl: { setValue: (v: string) => void }
      submit: () => void
    }

  const existing: OAuthDiscoverableAuthSetting = {
    id: 'as-1',
    namespaceId: 'ns-1',
    name: 'MY_SETTING',
    authType: 'OAuthDiscoverableAuthSetting',
    discoveryUrl: 'https://idp.example.com/.well-known/openid-configuration',
    clientId: 'client-1',
    clientSecret: 'abcd****wxyz',
    scopes: 'openid profile',
  }

  /** Opens the form on the existing setting (edit mode). */
  function editing(): void {
    authSettingId = 'as-1'
    state.getById.mockReturnValue(of(existing as AuthSettingDto))
    component.ngOnInit()
  }

  const updatePayload = () => state.update.mock.calls[0][1]

  beforeEach(() => {
    authSettingId = null
    state = {
      getById: jest.fn(),
      create: jest.fn().mockReturnValue(of({})),
      update: jest.fn().mockReturnValue(of({})),
      setNamespace: jest.fn(),
    }
    router = { navigate: jest.fn() }

    TestBed.configureTestingModule({
      imports: [AuthSettingFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: { namespaceId: 'ns-1' },
              paramMap: { get: (key: string) => (key === 'authSettingId' ? authSettingId : null) },
              queryParamMap: { get: () => null },
            },
          },
        },
        { provide: Router, useValue: router },
        { provide: AuthSettingConfigStateService, useValue: state },
        { provide: NamespaceRoleStateService, useValue: { isAdminOfNamespace$: () => of(true) } },
      ],
    })

    component = TestBed.createComponent(AuthSettingFormComponent).componentInstance
  })

  describe('edit mode', () => {
    it('sends an emptied scopes field as an empty string so the backend clears it', () => {
      // The regression of #1933: the emptied field used to be turned into undefined and left out of the PUT.
      editing()
      internals().scopesControl.setValue('')

      internals().submit()

      expect(state.update).toHaveBeenCalledWith('as-1', expect.anything(), existing)
      expect(updatePayload().scopes).toBe('')
      expect(JSON.parse(JSON.stringify(updatePayload()))).toHaveProperty('scopes', '')
    })

    it('leaves out the fields left untouched, including the masked secret', () => {
      editing()

      internals().submit()

      const payload = updatePayload()
      expect(payload.scopes).toBeUndefined()
      expect(payload.clientId).toBeUndefined()
      expect(payload.clientSecret).toBeUndefined()
      expect(payload.discoveryUrl).toBeUndefined()
    })

    it('sends an emptied secret as an empty string', () => {
      editing()
      internals().clientSecretControl.setValue('')

      internals().submit()

      expect(updatePayload().clientSecret).toBe('')
    })

    it('sends a changed value', () => {
      editing()
      internals().scopesControl.setValue('email')

      internals().submit()

      expect(updatePayload().scopes).toBe('email')
    })

    it('only touches the emptied field, the other credentials stay out of the payload', () => {
      editing()
      internals().scopesControl.setValue('')

      internals().submit()

      expect(updatePayload().clientSecret).toBeUndefined()
      expect(updatePayload().clientId).toBeUndefined()
    })
  })

  describe('create mode', () => {
    it('leaves out an empty field and sends a filled one', () => {
      component.ngOnInit()
      internals().nameControl.setValue('NEW_SETTING')
      internals().authTypeControl.setValue('OAuthDiscoverableAuthSetting')
      internals().clientSecretControl.setValue('s3cret')

      internals().submit()

      expect(state.update).not.toHaveBeenCalled()
      const payload = state.create.mock.calls[0][0]
      expect(payload.scopes).toBeUndefined()
      expect(payload.clientSecret).toBe('s3cret')
    })
  })
})

/**
 * Scope radios of the create form: only the scopes the caller may create are rendered (a `[disabled]` binding on a
 * radio that has a `[formControl]` is ignored by Angular), and the submitted scope is always one of them.
 */
describe('AuthSettingFormComponent (scope options)', () => {
  type Persona = { role: MemberItemRoleEnum | null; superAdmin?: boolean }
  const MEMBER: Persona = { role: MemberItemRoleEnum.MEMBER }
  const MAINTAINER: Persona = { role: MemberItemRoleEnum.MAINTAINER }
  const ADMIN: Persona = { role: MemberItemRoleEnum.ADMIN }
  const SUPER_ADMIN: Persona = { role: null, superAdmin: true }

  const NAMESPACE = 'Namespace configuration'
  const USER_ON_NS = 'Personal — this namespace only'
  const USER_GLOBAL = 'Personal — all namespaces'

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
    authSettingId?: string
    roleLookup?: Observable<boolean>
  }) {
    const persona = opts.persona ?? MEMBER
    const namespaceId = opts.namespaceId === undefined ? 'ns-1' : opts.namespaceId
    const query = opts.query ?? {}
    state = {
      create: jest.fn().mockReturnValue(of({})),
      update: jest.fn().mockReturnValue(of({})),
      getById: jest
        .fn()
        .mockReturnValue(of({ id: 'as-1', name: 'MY_KEY', authType: 'ApiKeyAuthSetting', namespaceId: 'ns-1' })),
      setNamespace: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [AuthSettingFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: namespaceId ? { namespaceId } : {},
              paramMap: { get: (key: string) => (key === 'authSettingId' ? (opts.authSettingId ?? null) : null) },
              queryParamMap: { get: (key: string) => query[key] ?? null },
            },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: AuthSettingConfigStateService, useValue: state },
        {
          provide: NamespaceRoleStateService,
          useValue: {
            isAdminOfNamespace$: () =>
              opts.roleLookup ?? of(persona.superAdmin === true || persona.role === MemberItemRoleEnum.ADMIN),
          },
        },
      ],
    })
    const fixture = TestBed.createComponent(AuthSettingFormComponent)
    fixture.detectChanges()
    return { fixture, root: fixture.nativeElement as HTMLElement }
  }

  const radioLabels = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('label:has(input[type="radio"])')).map((l) => l.textContent?.trim())

  function submitNamed(fixture: ComponentFixture<AuthSettingFormComponent>) {
    const c = fixture.componentInstance as unknown as {
      nameControl: { setValue: (v: string) => void }
      submit: () => void
    }
    c.nameControl.setValue('MY_KEY')
    c.submit()
  }

  describe('on a namespace page', () => {
    it.each(personas)('renders exactly the creatable scopes for %s', (_who, persona, expected) => {
      expect(radioLabels(render({ persona }).root)).toEqual(expected)
    })

    it('does not show the namespace scope while the role lookup is pending', () => {
      const { root } = render({ roleLookup: NEVER })

      expect(radioLabels(root)).toEqual([USER_ON_NS, USER_GLOBAL])
    })

    it.each(personas.filter(([, p]) => p === MEMBER || p === MAINTAINER))(
      'moves %s off a forged ?scope=namespace and never submits it',
      (_who, persona) => {
        const { fixture } = render({ persona, query: { scope: 'namespace' } })
        fixture.detectChanges()

        submitNamed(fixture)

        expect(state.create).toHaveBeenCalledTimes(1)
        expect(state.create.mock.calls[0][1]).toBe('userOnNs')
      }
    )

    it('moves a Member off the default scope when no ?scope= is given', () => {
      const { fixture } = render({ persona: MEMBER })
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
      const { fixture, root } = render({ persona: MEMBER, query: { scope: 'userGlobal' } })
      fixture.detectChanges()

      submitNamed(fixture)

      expect(radioLabels(root)).toContain(USER_GLOBAL)
      expect(state.create.mock.calls[0][1]).toBe('userGlobal')
    })
  })

  describe('in platform mode (/admin)', () => {
    it('renders no scope radio and submits the platform scope', () => {
      const { fixture, root } = render({ namespaceId: null, persona: SUPER_ADMIN })

      expect(radioLabels(root)).toEqual([])
      submitNamed(fixture)
      expect(state.create).toHaveBeenCalledWith(expect.anything(), 'platform', null)
    })
  })

  describe('in edit mode', () => {
    it.each(personas)('is unchanged for %s: every scope is listed, locked, the loaded one is kept', (_who, persona) => {
      const { fixture, root } = render({ persona, authSettingId: 'as-1', namespaceId: 'ns-1' })
      // The loaded resource is namespace-shared (no userId).
      const radios = Array.from(root.querySelectorAll<HTMLInputElement>('input[type="radio"]'))

      expect(radioLabels(root)).toEqual([NAMESPACE, USER_ON_NS, USER_GLOBAL])
      expect(radios.every((r) => r.disabled)).toBe(true)
      expect((fixture.componentInstance as unknown as { scopeControl: { value: string } }).scopeControl.value).toBe(
        'namespace'
      )
    })
  })
})
