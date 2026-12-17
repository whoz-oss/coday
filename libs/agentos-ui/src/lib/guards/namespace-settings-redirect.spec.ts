import { TestBed } from '@angular/core/testing'
import { PartialMatchRouteSnapshot } from '@angular/router'
import { MemberItemRoleEnum, NamespaceMembershipControllerService } from '@whoz-oss/agentos-api-client'
import { NEVER, Observable, of, throwError } from 'rxjs'
import { NamespaceRoleStateService, ROLE_LOOKUP_TIMEOUT_MS } from '../services/namespace-role-state.service'
import { UserStateService } from '../services/user-state.service'
import { namespaceSettingsRedirect } from './namespace-settings-redirect'

describe('namespaceSettingsRedirect', () => {
  const route = { params: { namespaceId: 'ns-1' } } as unknown as PartialMatchRouteSnapshot
  const redirect = () => TestBed.runInInjectionContext(() => namespaceSettingsRedirect(route))

  const stubLookup = (role$: Observable<MemberItemRoleEnum | null>) =>
    TestBed.configureTestingModule({
      providers: [{ provide: NamespaceRoleStateService, useValue: { role$: () => role$ } }],
    })

  afterEach(() => {
    jest.useRealTimers()
    TestBed.resetTestingModule()
  })

  it('sends an Admin to edit, the landing page of its role', async () => {
    stubLookup(of(MemberItemRoleEnum.ADMIN))

    await expect(redirect()).resolves.toBe('edit')
  })

  it('sends a super-admin to edit without asking the roster', async () => {
    const membership = { getMembersNamespaceMembership: jest.fn() }
    TestBed.configureTestingModule({
      providers: [{ provide: NamespaceMembershipControllerService, useValue: membership }],
    })
    TestBed.inject(UserStateService).currentUser.set({
      id: 'u',
      externalId: 'u',
      email: 'u@example.com',
      isAdmin: true,
    })

    await expect(redirect()).resolves.toBe('edit')
    expect(membership.getMembersNamespaceMembership).not.toHaveBeenCalled()
  })

  it('falls back to agent-configs when the role lookup never answers', async () => {
    jest.useFakeTimers()
    stubLookup(NEVER)

    const result = redirect()
    await jest.advanceTimersByTimeAsync(ROLE_LOOKUP_TIMEOUT_MS)

    await expect(result).resolves.toBe('agent-configs')
  })

  it('falls back to agent-configs when the role lookup fails', async () => {
    stubLookup(throwError(() => new Error('boom')))

    await expect(redirect()).resolves.toBe('agent-configs')
  })
})
