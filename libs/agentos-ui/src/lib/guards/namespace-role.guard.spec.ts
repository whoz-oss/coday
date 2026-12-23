import { TestBed } from '@angular/core/testing'
import { ActivatedRouteSnapshot, Data, Router, RouterStateSnapshot, UrlSegment, UrlTree } from '@angular/router'
import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NEVER, Observable, of, throwError } from 'rxjs'
import { NamespaceMembershipControllerService, UserControllerService } from '@whoz-oss/agentos-api-client'
import { ROUTE_MINIMUM_ROLE } from '../components/namespace-settings-layout/namespace-settings-access'
import {
  NamespaceRole,
  NamespaceRoleStateService,
  ROLE_LOOKUP_TIMEOUT_MS,
} from '../services/namespace-role-state.service'
import { agentosReadyGuard } from './agentos-ready.guard'
import { namespaceRoleGuard } from './namespace-role.guard'

jest.mock('./agentos-ready.guard', () => ({ agentosReadyGuard: jest.fn(async () => true) }))
const readyGuard = agentosReadyGuard as unknown as jest.Mock

describe('namespaceRoleGuard', () => {
  const child = (path: string | null, data: Data = {}) =>
    ({
      url: path === null ? [] : [new UrlSegment(path, {})],
      data,
      parent: { paramMap: { get: () => 'ns-1' } },
    }) as unknown as ActivatedRouteSnapshot
  const run = (path: string | null, data: Data = {}) =>
    TestBed.runInInjectionContext(() => namespaceRoleGuard(child(path, data), {} as RouterStateSnapshot)) as Promise<
      boolean | UrlTree
    >
  const target = (result: boolean | UrlTree) => TestBed.inject(Router).serializeUrl(result as UrlTree)

  const stubLookup = (role$: Observable<NamespaceRole>) =>
    TestBed.configureTestingModule({
      providers: [{ provide: NamespaceRoleStateService, useValue: { role$: () => role$ } }],
    })

  afterEach(() => {
    jest.useRealTimers()
    readyGuard.mockClear()
    TestBed.resetTestingModule()
  })

  it('lets an Admin open /members', async () => {
    stubLookup(of(MemberItemRoleEnum.ADMIN))

    await expect(run('members')).resolves.toBe(true)
  })

  it('sends a Member typing /members to agent-configs', async () => {
    stubLookup(of(MemberItemRoleEnum.MEMBER))

    expect(target(await run('members'))).toBe('/ns-1/agent-configs')
  })

  describe('a route that raises the minimum role of its section', () => {
    const maintainerOnly = { [ROUTE_MINIMUM_ROLE]: MemberItemRoleEnum.MAINTAINER }

    it('sends a Member typing a form to agent-configs', async () => {
      stubLookup(of(MemberItemRoleEnum.MEMBER))

      expect(target(await run('skills', maintainerOnly))).toBe('/ns-1/agent-configs')
    })

    it('lets a Maintainer open it', async () => {
      stubLookup(of(MemberItemRoleEnum.MAINTAINER))

      await expect(run('skills', maintainerOnly)).resolves.toBe(true)
    })
  })

  it('treats a role the client does not know as a Member: no redirect loop', async () => {
    stubLookup(of('OWNER' as unknown as NamespaceRole))

    await expect(run('agent-configs')).resolves.toBe(true)
    expect(target(await run('members'))).toBe('/ns-1/agent-configs')
  })

  it('fails closed on a segment that is not in the table, even for an Admin', async () => {
    stubLookup(of(MemberItemRoleEnum.ADMIN))

    expect(target(await run('nope'))).toBe('/ns-1/edit')
  })

  it('treats a lookup that fails as a Member', async () => {
    stubLookup(throwError(() => new Error('boom')))

    await expect(run('agent-configs')).resolves.toBe(true)
    expect(target(await run('members'))).toBe('/ns-1/agent-configs')
  })

  it('treats a lookup that never answers as a Member, after the timeout', async () => {
    jest.useFakeTimers()
    stubLookup(NEVER)

    const result = run('members')
    await jest.advanceTimersByTimeAsync(ROLE_LOOKUP_TIMEOUT_MS)

    expect(target(await result)).toBe('/ns-1/agent-configs')
  })

  it('waits for AgentOS to be ready before it asks for the role', async () => {
    const order: string[] = []
    readyGuard.mockImplementationOnce(async () => {
      order.push('ready')
      return true
    })
    stubLookup(
      new Observable<NamespaceRole>((subscriber) => {
        order.push('role')
        subscriber.next(MemberItemRoleEnum.ADMIN)
      })
    )

    await run('edit')

    expect(order).toEqual(['ready', 'role'])
  })

  it('does not reject when the role is known synchronously', async () => {
    stubLookup(of(null))

    await expect(run('skills')).resolves.toBe(true)
  })

  it('resolves the real role when the user is only loaded by the lookup (startup /me failed)', async () => {
    const me = { id: 'me', externalId: 'me', email: 'me@example.com', isAdmin: false }
    TestBed.configureTestingModule({
      providers: [
        { provide: UserControllerService, useValue: { getMeUser: () => of(me) } },
        {
          provide: NamespaceMembershipControllerService,
          useValue: { getMembersNamespaceMembership: () => of([{ ...me, role: MemberItemRoleEnum.ADMIN }]) },
        },
      ],
    })

    await expect(run('members')).resolves.toBe(true)
  })
})
