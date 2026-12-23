import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NEVER, Observable, of } from 'rxjs'
import { AiProviderConfigStateService } from '../../services/ai-provider-config-state.service'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { AiProviderFormComponent } from './ai-provider-form.component'

/**
 * Scope radios of the create form: only the scopes the caller may create are rendered (a `[disabled]` binding on a
 * radio that has a `[formControl]` is ignored by Angular), and the submitted scope is always one of them.
 */
describe('AiProviderFormComponent (scope options)', () => {
  type Persona = { role: MemberItemRoleEnum | null; superAdmin?: boolean }
  const MEMBER: Persona = { role: MemberItemRoleEnum.MEMBER }
  const MAINTAINER: Persona = { role: MemberItemRoleEnum.MAINTAINER }
  const ADMIN: Persona = { role: MemberItemRoleEnum.ADMIN }
  const SUPER_ADMIN: Persona = { role: null, superAdmin: true }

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
    aiProviderId?: string
    roleLookup?: Observable<boolean>
  }) {
    const persona = opts.persona ?? MEMBER
    const namespaceId = opts.namespaceId === undefined ? 'ns-1' : opts.namespaceId
    const query = opts.query ?? {}
    state = {
      create: jest.fn().mockReturnValue(of({})),
      update: jest.fn().mockReturnValue(of({})),
      getById: jest.fn().mockReturnValue(of({ id: 'ai-1', name: 'OpenAI', apiType: 'OpenAI', namespaceId: 'ns-1' })),
      setNamespace: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [AiProviderFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: namespaceId ? { namespaceId } : {},
              paramMap: { get: (key: string) => (key === 'aiProviderId' ? (opts.aiProviderId ?? null) : null) },
              queryParamMap: { get: (key: string) => query[key] ?? null },
            },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: AiProviderConfigStateService, useValue: state },
        {
          provide: NamespaceRoleStateService,
          useValue: {
            isAdminOfNamespace$: () =>
              opts.roleLookup ?? of(persona.superAdmin === true || persona.role === MemberItemRoleEnum.ADMIN),
          },
        },
      ],
    })
    const fixture = TestBed.createComponent(AiProviderFormComponent)
    fixture.detectChanges()
    return { fixture, root: fixture.nativeElement as HTMLElement }
  }

  const radioLabels = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('label:has(input[type="radio"])')).map((l) => l.textContent?.trim())

  function submitNamed(fixture: ComponentFixture<AiProviderFormComponent>) {
    const c = fixture.componentInstance as unknown as {
      nameControl: { setValue: (v: string) => void }
      submit: () => void
    }
    c.nameControl.setValue('OpenAI')
    c.submit()
  }

  describe('on a namespace page', () => {
    it.each(personas)('renders exactly the creatable scopes for %s', (_who, persona, expected) => {
      expect(radioLabels(render({ persona }).root)).toEqual(expected)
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
    it('renders no scope radio and creates at platform level (no namespace)', () => {
      const { fixture, root } = render({ namespaceId: null, persona: SUPER_ADMIN })

      expect(radioLabels(root)).toEqual([])
      submitNamed(fixture)
      expect(state.create).toHaveBeenCalledWith(expect.anything(), 'namespace', null)
    })
  })

  describe('in edit mode', () => {
    it.each(personas)('is unchanged for %s: every scope is listed, locked, the loaded one is kept', (_who, persona) => {
      const { fixture, root } = render({ persona, aiProviderId: 'ai-1' })
      const radios = Array.from(root.querySelectorAll<HTMLInputElement>('input[type="radio"]'))

      expect(radioLabels(root)).toEqual([NAMESPACE, USER_ON_NS, USER_GLOBAL])
      expect(radios.every((r) => r.disabled)).toBe(true)
      expect((fixture.componentInstance as unknown as { scopeControl: { value: string } }).scopeControl.value).toBe(
        'namespace'
      )
    })
  })
})
