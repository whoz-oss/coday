import { TestBed } from '@angular/core/testing'
import {
  CaseMembershipControllerService,
  MemberItem,
  MemberItemRoleEnum,
  NamespaceMembershipControllerService,
} from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { CaseMemberStateService } from './case-member-state.service'

describe('CaseMemberStateService', () => {
  const guest: MemberItem = {
    id: 'g-1',
    externalId: 'jane@acme.com',
    email: 'jane@acme.com',
    role: MemberItemRoleEnum.MEMBER,
    guest: true,
  }
  let membership: { inviteGuestCaseMembership: jest.Mock }

  beforeEach(() => {
    membership = { inviteGuestCaseMembership: jest.fn().mockReturnValue(of([guest])) }
    TestBed.configureTestingModule({
      providers: [
        { provide: CaseMembershipControllerService, useValue: membership },
        { provide: NamespaceMembershipControllerService, useValue: {} },
      ],
    })
  })

  it('invites a guest with the acknowledgement of the namespace risk, and returns the refreshed members', (done) => {
    TestBed.inject(CaseMemberStateService)
      .inviteGuest('case-1', 'jane@acme.com')
      .subscribe((members) => {
        expect(members).toEqual([guest])
        done()
      })

    expect(membership.inviteGuestCaseMembership).toHaveBeenCalledWith('case-1', {
      externalId: 'jane@acme.com',
      acknowledgedNamespaceRisk: true,
    })
  })
})
