import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute } from '@angular/router'
import {
  MemberItem,
  MemberItemRoleEnum,
  NamespaceMembershipControllerService,
  User,
  UserControllerService,
} from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { UserStateService } from '../../services/user-state.service'
import { NamespaceMembersComponent } from './namespace-members.component'

describe('NamespaceMembersComponent', () => {
  const NS_ID = 'ns-1'
  const ME = 'me'

  const member = (id: string, role: MemberItemRoleEnum): MemberItem => ({
    id,
    externalId: id,
    email: `${id}@example.com`,
    role,
    guest: false,
  })

  const roster = (myRole: MemberItemRoleEnum): MemberItem[] => [
    member(ME, myRole),
    member('boss', MemberItemRoleEnum.ADMIN),
    member('maint', MemberItemRoleEnum.MAINTAINER),
    member('pleb', MemberItemRoleEnum.MEMBER),
  ]

  interface Caller {
    isSuperAdmin: boolean
    role?: MemberItemRoleEnum
  }

  let membership: { getMembersNamespaceMembership: jest.Mock; updateMembersNamespaceMembership: jest.Mock }

  async function render(
    caller: Caller = {
      isSuperAdmin: false,
      role: MemberItemRoleEnum.MEMBER,
    }
  ): Promise<ComponentFixture<NamespaceMembersComponent>> {
    const currentUser = signal<User | null>({ id: ME, externalId: ME, isAdmin: caller.isSuperAdmin } as User)
    membership.getMembersNamespaceMembership.mockReturnValue(of(roster(caller.role ?? MemberItemRoleEnum.MEMBER)))
    TestBed.configureTestingModule({
      imports: [NamespaceMembersComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { snapshot: { params: { namespaceId: NS_ID } } } },
        { provide: NamespaceMembershipControllerService, useValue: membership },
        { provide: UserControllerService, useValue: { listAllUser: jest.fn().mockReturnValue(of([])) } },
        { provide: UserStateService, useValue: { currentUser, loadMe: jest.fn(() => of(currentUser())) } },
      ],
    })
    const fixture = TestBed.createComponent(NamespaceMembersComponent)
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
    return fixture
  }

  const el = (fixture: ComponentFixture<NamespaceMembersComponent>): HTMLElement => fixture.nativeElement
  const selects = (fixture: ComponentFixture<NamespaceMembersComponent>): HTMLSelectElement[] =>
    Array.from(el(fixture).querySelectorAll('select'))
  const saveButton = (fixture: ComponentFixture<NamespaceMembersComponent>): HTMLButtonElement | undefined =>
    Array.from(el(fixture).querySelectorAll('button')).find((button) => button.textContent?.includes('Save changes'))

  function pick(fixture: ComponentFixture<NamespaceMembersComponent>, userId: string, role: string): void {
    const select = selects(fixture).find((item) => item.getAttribute('aria-label') === `Role of ${userId}@example.com`)!
    select.value = role
    select.dispatchEvent(new Event('change'))
    fixture.detectChanges()
  }

  beforeEach(() => {
    membership = {
      getMembersNamespaceMembership: jest.fn(),
      updateMembersNamespaceMembership: jest.fn().mockReturnValue(of([])),
    }
  })

  describe.each<[string, Caller]>([
    ['Admin', { isSuperAdmin: false, role: MemberItemRoleEnum.ADMIN }],
    ['Super Admin', { isSuperAdmin: true }],
  ])('as %s', (_label, caller) => {
    it('offers Member, Maintainer and Admin on each member, with the current role selected', async () => {
      const fixture = await render(caller)

      expect(selects(fixture)).toHaveLength(4)
      const options = Array.from(selects(fixture)[0]!.options).map((option) => option.textContent?.trim())
      expect(options).toEqual(['Member', 'Maintainer', 'Admin'])
      const selected = selects(fixture).map((select) => select.value)
      expect(selected).toEqual(expect.arrayContaining(['ADMIN', 'MAINTAINER', 'MEMBER']))
      expect(saveButton(fixture)).toBeDefined()
    })

    it('sends MAINTAINER, not MEMBER, when a member is made Maintainer', async () => {
      const fixture = await render(caller)
      pick(fixture, 'pleb', 'MAINTAINER')

      saveButton(fixture)!.click()

      expect(membership.updateMembersNamespaceMembership).toHaveBeenCalledWith(NS_ID, [
        { userId: 'pleb', role: 'MAINTAINER' },
      ])
    })

    it('blocks saving when every admin is demoted to Maintainer', async () => {
      const fixture = await render(caller)
      pick(fixture, 'boss', 'MAINTAINER')
      if (caller.role === MemberItemRoleEnum.ADMIN) pick(fixture, ME, 'MAINTAINER')

      expect(saveButton(fixture)!.disabled).toBe(true)
      expect(el(fixture).textContent).toContain('At least one ADMIN must remain')
    })
  })
})
