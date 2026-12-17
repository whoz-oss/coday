import { TestBed } from '@angular/core/testing'
import {
  MemberItemRoleEnum,
  NamespaceMembershipControllerService,
  UserControllerService,
  UserMembershipRoleRoleEnum,
} from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { NamespaceMemberStateService } from './namespace-member-state.service'
import { NamespaceRoleStateService } from './namespace-role-state.service'

describe('NamespaceMemberStateService.updateMembers', () => {
  const NS_ID = 'ns-1'
  let membership: { updateMembersNamespaceMembership: jest.Mock }
  let roleState: { invalidate: jest.Mock }
  let service: NamespaceMemberStateService

  beforeEach(() => {
    membership = { updateMembersNamespaceMembership: jest.fn() }
    roleState = { invalidate: jest.fn() }
    TestBed.configureTestingModule({
      providers: [
        { provide: NamespaceMembershipControllerService, useValue: membership },
        { provide: UserControllerService, useValue: {} },
        { provide: NamespaceRoleStateService, useValue: roleState },
      ],
    })
    service = TestBed.inject(NamespaceMemberStateService)
  })

  it('sends the roles, MAINTAINER included, and omits the role of a revoked user', () => {
    membership.updateMembersNamespaceMembership.mockReturnValue(of([]))

    service
      .updateMembers(NS_ID, [{ userId: 'u1', role: UserMembershipRoleRoleEnum.MAINTAINER }, { userId: 'u2' }])
      .subscribe()

    expect(membership.updateMembersNamespaceMembership).toHaveBeenCalledWith(NS_ID, [
      { userId: 'u1', role: MemberItemRoleEnum.MAINTAINER },
      { userId: 'u2' },
    ])
  })

  it('drops the cached role of the namespace once the save succeeds', () => {
    membership.updateMembersNamespaceMembership.mockReturnValue(of([]))

    service.updateMembers(NS_ID, []).subscribe()

    expect(roleState.invalidate).toHaveBeenCalledTimes(1)
    expect(roleState.invalidate).toHaveBeenCalledWith(NS_ID)
  })

  it('drops the cached role of the namespace when the save fails: the server may have committed', () => {
    membership.updateMembersNamespaceMembership.mockReturnValue(throwError(() => new Error('timeout')))

    service.updateMembers(NS_ID, []).subscribe({ error: () => undefined })

    expect(roleState.invalidate).toHaveBeenCalledTimes(1)
    expect(roleState.invalidate).toHaveBeenCalledWith(NS_ID)
  })

  it('drops the cached role of the namespace when the caller unsubscribes before the answer', () => {
    membership.updateMembersNamespaceMembership.mockReturnValue(new Subject<never>())

    const subscription = service.updateMembers(NS_ID, []).subscribe()
    expect(roleState.invalidate).not.toHaveBeenCalled()
    subscription.unsubscribe()

    expect(roleState.invalidate).toHaveBeenCalledTimes(1)
    expect(roleState.invalidate).toHaveBeenCalledWith(NS_ID)
  })

  it('does not drop the cached role before the request ends', () => {
    membership.updateMembersNamespaceMembership.mockReturnValue(new Subject<never>())

    service.updateMembers(NS_ID, []).subscribe()

    expect(roleState.invalidate).not.toHaveBeenCalled()
  })
})
