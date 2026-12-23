import { TestBed } from '@angular/core/testing'
import { ActivatedRouteSnapshot, Router, RouterStateSnapshot, UrlTree } from '@angular/router'
import { User, UserControllerService } from '@whoz-oss/agentos-api-client'
import { NEVER, Observable, of, ReplaySubject, throwError } from 'rxjs'
import { ROLE_LOOKUP_TIMEOUT_MS } from '../services/namespace-role-state.service'
import { UserStateService } from '../services/user-state.service'
import { agentosReadyGuard } from './agentos-ready.guard'
import { PLATFORM_ROW_INSPECT, platformAdminGuard } from './platform-admin.guard'

jest.mock('./agentos-ready.guard', () => ({ agentosReadyGuard: jest.fn(async () => true) }))
const readyGuard = agentosReadyGuard as unknown as jest.Mock

describe('platformAdminGuard', () => {
  const user = (isAdmin: boolean): User => ({ id: 'u', externalId: 'u', email: 'u@example.com', isAdmin })
  let getMe: jest.Mock

  const child = (data: Record<string, unknown> = {}) => ({ data }) as unknown as ActivatedRouteSnapshot
  const run = (data: Record<string, unknown> = {}) =>
    TestBed.runInInjectionContext(() => platformAdminGuard(child(data), {} as RouterStateSnapshot)) as Promise<
      boolean | UrlTree
    >
  const setup = (me$: Observable<User>) => {
    getMe = jest.fn(() => me$)
    TestBed.configureTestingModule({ providers: [{ provide: UserControllerService, useValue: { getMeUser: getMe } }] })
  }
  const target = (result: boolean | UrlTree) => TestBed.inject(Router).serializeUrl(result as UrlTree)

  afterEach(() => {
    readyGuard.mockClear()
    jest.useRealTimers()
    TestBed.resetTestingModule()
  })

  it('lets a super-admin already loaded through, without a request', async () => {
    setup(of(user(false)))
    TestBed.inject(UserStateService).currentUser.set(user(true))

    await expect(run()).resolves.toBe(true)
    expect(getMe).not.toHaveBeenCalled()
  })

  it('does not bounce a super-admin on a cold load: it waits for the user', async () => {
    const me$ = new ReplaySubject<User>(1)
    setup(me$)

    const result = run()
    setTimeout(() => me$.next(user(true)))

    await expect(result).resolves.toBe(true)
  })

  it('sends a user who is not a super-admin to the cases home', async () => {
    setup(of(user(false)))

    expect(target(await run())).toBe('/home')
  })

  it('fails closed when the user cannot be loaded', async () => {
    setup(throwError(() => new Error('boom')))

    expect(target(await run())).toBe('/home')
  })

  it('fails closed when the user never arrives, after the timeout', async () => {
    jest.useFakeTimers()
    setup(NEVER)

    const result = run()
    await jest.advanceTimersByTimeAsync(ROLE_LOOKUP_TIMEOUT_MS)

    expect(target(await result)).toBe('/home')
  })

  it('waits for AgentOS to be ready before it reads the user', async () => {
    const order: string[] = []
    readyGuard.mockImplementationOnce(async () => {
      order.push('ready')
      return true
    })
    setup(
      new Observable<User>((subscriber) => {
        order.push('user')
        subscriber.next(user(true))
      })
    )

    await run()

    expect(order).toEqual(['ready', 'user'])
  })

  describe('a child route flagged as a platform row Inspect page', () => {
    const flagged = { [PLATFORM_ROW_INSPECT]: true }

    it('is open to a user who is not a super-admin', async () => {
      setup(of(user(false)))
      TestBed.inject(UserStateService).currentUser.set(user(false))

      await expect(run(flagged)).resolves.toBe(true)
    })

    it('stays closed to that user on a child route without the flag', async () => {
      setup(of(user(false)))
      TestBed.inject(UserStateService).currentUser.set(user(false))

      expect(target(await run({}))).toBe('/home')
      expect(target(await run({ [PLATFORM_ROW_INSPECT]: false }))).toBe('/home')
    })

    it('is open to a super-admin, like every other child', async () => {
      setup(of(user(true)))
      TestBed.inject(UserStateService).currentUser.set(user(true))

      await expect(run(flagged)).resolves.toBe(true)
      await expect(run({})).resolves.toBe(true)
    })

    it('does not wait for the user: nothing on that page depends on it', async () => {
      setup(NEVER)

      await expect(run(flagged)).resolves.toBe(true)
      expect(getMe).not.toHaveBeenCalled()
    })
  })
})
