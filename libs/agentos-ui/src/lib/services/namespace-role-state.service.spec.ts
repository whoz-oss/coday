import { TestBed } from '@angular/core/testing'
import { MemberItemRoleEnum, NamespaceMembershipControllerService, User } from '@whoz-oss/agentos-api-client'
import { firstValueFrom, Observable, of, throwError } from 'rxjs'
import { awaitNamespaceRole, NamespaceRoleStateService, ROLE_LOOKUP_TIMEOUT_MS } from './namespace-role-state.service'
import { UserStateService } from './user-state.service'

describe('NamespaceRoleStateService', () => {
  const NS_ID = '11111111-1111-1111-1111-111111111111'
  const USER_ID = 'me-id'

  function makeUser(isAdmin: boolean): User {
    return {
      id: USER_ID,
      externalId: 'me',
      email: 'me@example.com',
      isAdmin,
    }
  }

  type MembersLookup = ReturnType<NamespaceMembershipControllerService['getMembersNamespaceMembership']>
  const asLookup = (lookup: Observable<unknown>) => lookup as MembersLookup

  const roster = (role: MemberItemRoleEnum) => ({ id: USER_ID, externalId: 'me', email: 'me@example.com', role })

  let membership: jest.Mocked<NamespaceMembershipControllerService>
  let userState: UserStateService
  let service: NamespaceRoleStateService

  beforeEach(() => {
    membership = {
      getMembersNamespaceMembership: jest.fn(),
    } as unknown as jest.Mocked<NamespaceMembershipControllerService>

    TestBed.configureTestingModule({
      providers: [
        UserStateService,
        NamespaceRoleStateService,
        { provide: NamespaceMembershipControllerService, useValue: membership },
      ],
    })
    userState = TestBed.inject(UserStateService)
    service = TestBed.inject(NamespaceRoleStateService)
  })

  it('emits nothing while the user is unknown, then answers once the user is loaded', () => {
    const seen: boolean[] = []
    service.isAdminOfNamespace$(NS_ID).subscribe((value) => seen.push(value))
    TestBed.tick()

    expect(seen).toEqual([])
    expect(membership.getMembersNamespaceMembership).not.toHaveBeenCalled()

    userState.currentUser.set(makeUser(true))
    TestBed.tick()

    expect(seen).toEqual([true])
  })

  it('short-circuits to true for a super-admin without hitting the network', async () => {
    userState.currentUser.set(makeUser(true))
    expect(await firstValueFrom(service.isAdminOfNamespace$(NS_ID))).toBe(true)
    expect(await firstValueFrom(service.canMaintainNamespace$(NS_ID))).toBe(true)
    expect(membership.getMembersNamespaceMembership).not.toHaveBeenCalled()
  })

  it('returns true when the user appears as ADMIN in getMembersNamespaceMembership', async () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.ADMIN)])))
    expect(await firstValueFrom(service.isAdminOfNamespace$(NS_ID))).toBe(true)
    expect(await firstValueFrom(service.canMaintainNamespace$(NS_ID))).toBe(true)
    expect(membership.getMembersNamespaceMembership).toHaveBeenCalledWith(NS_ID)
  })

  it('returns false when the user appears as MEMBER (not ADMIN) in getMembersNamespaceMembership', async () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.MEMBER)])))
    expect(await firstValueFrom(service.isAdminOfNamespace$(NS_ID))).toBe(false)
    expect(await firstValueFrom(service.canMaintainNamespace$(NS_ID))).toBe(false)
  })

  it('returns false when the user appears as MAINTAINER (a Maintainer is not an admin), who can still maintain', async () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.MAINTAINER)])))
    expect(await firstValueFrom(service.isAdminOfNamespace$(NS_ID))).toBe(false)
    expect(await firstValueFrom(service.canMaintainNamespace$(NS_ID))).toBe(true)
  })

  it('has no role when the user is absent from the roster', async () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(
      asLookup(of([{ id: 'other', externalId: 'other', email: 'o@example.com', role: MemberItemRoleEnum.ADMIN }]))
    )
    expect(await firstValueFrom(service.isAdminOfNamespace$(NS_ID))).toBe(false)
    expect(await firstValueFrom(service.canMaintainNamespace$(NS_ID))).toBe(false)
  })

  it('returns false when the getMembersNamespaceMembership call fails (default-safe on 403)', async () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(asLookup(throwError(() => new Error('403'))))
    expect(await firstValueFrom(service.isAdminOfNamespace$(NS_ID))).toBe(false)
    expect(await firstValueFrom(service.canMaintainNamespace$(NS_ID))).toBe(false)
  })

  // Replaces the former "checks the role again when the user is refreshed": a refresh re-fetched every roster, and a
  // failing re-fetch dropped an Admin to the Member menu.
  it('keeps the role and does not fetch the roster again when the current user changes later', () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.ADMIN)])))
    const seen: unknown[] = []
    service.role$(NS_ID).subscribe((role) => seen.push(role))
    TestBed.tick()

    membership.getMembersNamespaceMembership.mockReturnValue(asLookup(throwError(() => new Error('503'))))
    userState.currentUser.set({ ...makeUser(false), email: 'renamed@example.com' })
    TestBed.tick()

    expect(seen).toEqual([MemberItemRoleEnum.ADMIN])
    expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(1)
  })

  it('caches the lookup per namespaceId so concurrent subscribers share one HTTP call', async () => {
    userState.currentUser.set(makeUser(false))
    membership.getMembersNamespaceMembership.mockReturnValue(
      asLookup(of([{ id: USER_ID, externalId: 'me', email: 'me@example.com', role: MemberItemRoleEnum.ADMIN }]))
    )
    await Promise.all([
      firstValueFrom(service.isAdminOfNamespace$(NS_ID)),
      firstValueFrom(service.isAdminOfNamespace$(NS_ID)),
      firstValueFrom(service.isAdminOfNamespace$(NS_ID)),
    ])
    expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(1)
  })

  it('answers false for an empty namespaceId without any HTTP call', async () => {
    userState.currentUser.set(makeUser(false))
    expect(await firstValueFrom(service.isAdminOfNamespace$(''))).toBe(false)
    expect(await firstValueFrom(service.canMaintainNamespace$(''))).toBe(false)
    expect(membership.getMembersNamespaceMembership).not.toHaveBeenCalled()
  })

  describe('role$ when the user is not loaded yet', () => {
    let loadMe: jest.Mock

    beforeEach(() => {
      loadMe = jest.fn()
      userState.loadMe = loadMe
    })

    it('asks for the user once, and emits the role when loadMe resolves', () => {
      loadMe.mockImplementation(() => {
        userState.currentUser.set(makeUser(false))
        return of(makeUser(false))
      })
      membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.ADMIN)])))
      const seen: unknown[] = []

      service.role$(NS_ID).subscribe((role) => seen.push(role))
      service.role$(NS_ID).subscribe()
      TestBed.tick()

      expect(loadMe).toHaveBeenCalledTimes(1)
      expect(seen).toEqual([MemberItemRoleEnum.ADMIN])
    })

    it('stays silent when loadMe fails, so a guard falls back to no role', () => {
      loadMe.mockReturnValue(throwError(() => new Error('503')))
      const seen: unknown[] = []

      service.role$(NS_ID).subscribe((role) => seen.push(role))
      TestBed.tick()

      expect(loadMe).toHaveBeenCalledTimes(1)
      expect(seen).toEqual([])
    })

    it('does not ask when the user is already there', () => {
      userState.currentUser.set(makeUser(true))

      service.role$(NS_ID).subscribe()

      expect(loadMe).not.toHaveBeenCalled()
    })

    it('does not ask for an empty namespaceId', () => {
      service.role$('').subscribe()

      expect(loadMe).not.toHaveBeenCalled()
    })
  })

  describe('role$', () => {
    it.each([[MemberItemRoleEnum.ADMIN], [MemberItemRoleEnum.MAINTAINER], [MemberItemRoleEnum.MEMBER]])(
      'exposes the %s relation of the roster',
      async (role) => {
        userState.currentUser.set(makeUser(false))
        membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(role)])))

        expect(await firstValueFrom(service.role$(NS_ID))).toBe(role)
      }
    )

    it('emits a role string the client does not know as it is: the consumers rank it as a Member', async () => {
      userState.currentUser.set(makeUser(false))
      membership.getMembersNamespaceMembership.mockReturnValue(
        asLookup(of([{ ...roster(MemberItemRoleEnum.MEMBER), role: 'OWNER' }] as never))
      )

      expect(await firstValueFrom(service.role$(NS_ID))).toBe('OWNER')
    })

    it('is ADMIN for a super-admin without any HTTP call', async () => {
      userState.currentUser.set(makeUser(true))

      expect(await firstValueFrom(service.role$(NS_ID))).toBe(MemberItemRoleEnum.ADMIN)
      expect(membership.getMembersNamespaceMembership).not.toHaveBeenCalled()
    })

    it('is null without HTTP for an empty namespaceId', async () => {
      userState.currentUser.set(makeUser(false))

      expect(await firstValueFrom(service.role$(''))).toBeNull()
      expect(membership.getMembersNamespaceMembership).not.toHaveBeenCalled()
    })

    it('emits nothing until the user is known', () => {
      const seen: unknown[] = []
      service.role$(NS_ID).subscribe((role) => seen.push(role))
      TestBed.tick()
      expect(seen).toEqual([])

      userState.currentUser.set(makeUser(true))
      TestBed.tick()
      expect(seen).toEqual([MemberItemRoleEnum.ADMIN])
    })

    it('replays a warm lookup synchronously without a second call', async () => {
      userState.currentUser.set(makeUser(false))
      membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.MAINTAINER)])))
      await firstValueFrom(service.role$(NS_ID))

      let replayed: unknown = 'none'
      service.role$(NS_ID).subscribe((role) => (replayed = role))

      expect(replayed).toBe(MemberItemRoleEnum.MAINTAINER)
      expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(1)
    })

    it('does not keep an error for the session: the next request asks again', async () => {
      userState.currentUser.set(makeUser(false))
      membership.getMembersNamespaceMembership.mockReturnValueOnce(asLookup(throwError(() => new Error('503'))))
      expect(await firstValueFrom(service.role$(NS_ID))).toBeNull()

      membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.ADMIN)])))
      expect(await firstValueFrom(service.role$(NS_ID))).toBe(MemberItemRoleEnum.ADMIN)
      expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(2)
    })

    it('keeps a good answer cached across consumers', async () => {
      userState.currentUser.set(makeUser(false))
      membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.ADMIN)])))
      await firstValueFrom(service.role$(NS_ID))
      await firstValueFrom(service.role$(NS_ID))

      expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(1)
    })

    it('asks again after invalidate (the roster was saved)', async () => {
      userState.currentUser.set(makeUser(false))
      membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.ADMIN)])))
      expect(await firstValueFrom(service.role$(NS_ID))).toBe(MemberItemRoleEnum.ADMIN)

      service.invalidate(NS_ID)
      membership.getMembersNamespaceMembership.mockReturnValue(asLookup(of([roster(MemberItemRoleEnum.MEMBER)])))

      expect(await firstValueFrom(service.role$(NS_ID))).toBe(MemberItemRoleEnum.MEMBER)
      expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(2)
    })
  })
})

describe('awaitNamespaceRole', () => {
  afterEach(() => jest.useRealTimers())

  it('gives the first role', async () => {
    await expect(awaitNamespaceRole(of(MemberItemRoleEnum.MAINTAINER))).resolves.toBe(MemberItemRoleEnum.MAINTAINER)
  })

  it('falls closed to null on an error', async () => {
    await expect(awaitNamespaceRole(throwError(() => new Error('boom')))).resolves.toBeNull()
  })

  it('falls closed to null on a timeout', async () => {
    jest.useFakeTimers()
    const result = awaitNamespaceRole(new Observable<never>())
    await jest.advanceTimersByTimeAsync(ROLE_LOOKUP_TIMEOUT_MS)

    await expect(result).resolves.toBeNull()
  })
})
