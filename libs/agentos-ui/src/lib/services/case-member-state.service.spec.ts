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
  let membership: { inviteGuestCaseMembership: jest.Mock; searchGuestCandidatesCaseMembership: jest.Mock }

  beforeEach(() => {
    membership = {
      inviteGuestCaseMembership: jest.fn().mockReturnValue(of([guest])),
      searchGuestCandidatesCaseMembership: jest.fn(),
    }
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

  it('searches the guest candidates of a case with the typed query', (done) => {
    const candidate = { id: 'u-1', externalId: 'jane@acme.com', email: 'jane@acme.com' }
    membership.searchGuestCandidatesCaseMembership.mockReturnValue(of([candidate]))

    TestBed.inject(CaseMemberStateService)
      .searchGuestCandidates('case-1', 'jan')
      .subscribe((candidates) => {
        expect(candidates).toEqual([candidate])
        done()
      })

    expect(membership.searchGuestCandidatesCaseMembership).toHaveBeenCalledWith('case-1', 'jan')
  })
})
