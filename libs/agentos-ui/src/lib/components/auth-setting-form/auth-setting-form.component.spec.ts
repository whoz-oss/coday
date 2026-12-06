import { TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { AuthSettingDto, OAuthDiscoverableAuthSetting } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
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
